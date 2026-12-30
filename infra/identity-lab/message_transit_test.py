# SafeAI-Desk/infra/identity-lab/message_transit_test.py
"""Offline R3b Transit controls. Synthetic OpenBao responses and private temporary pins."""
import base64
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import uuid

import message_transit as mt


class Terminal(io.StringIO):
    def isatty(self) -> bool:
        return True


class PromptTests(unittest.TestCase):
    def test_operator_prompt_names_local_record_without_disclosing_input(self):
        terminal = Terminal()
        invalid = str(uuid.uuid4()) + '!'
        with tempfile.TemporaryDirectory() as work, patch.object(mt.sys, 'stdin', terminal), \
                patch.object(mt.sys, 'stderr', terminal), \
                patch.object(mt, '_local'), patch.object(mt, '_cluster', return_value=str(uuid.uuid4())), \
                patch.object(mt, 'PINS', Path(work) / 'pins.json'), patch.object(mt, '_api') as request, \
                patch.object(mt, 'getpass', return_value=invalid) as prompt:
            with self.assertRaises(ValueError):
                mt.prepare()
            request.assert_not_called()
            prompt.assert_called_once()
            self.assertIn('openbao-root', prompt.call_args.args[0])
            self.assertIn('127.0.0.1:18200', prompt.call_args.args[0])
        self.assertIn('OPENBAO_INPUT', terminal.getvalue())
        self.assertNotIn(invalid, terminal.getvalue())


class TransitTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        base = Path(directory.name)
        self.operator = str(uuid.uuid4())
        self.cluster = str(uuid.uuid4())
        self.keys = {}
        self.rules = {}
        self.credentials = {}
        self.revoked = []
        self.bad_field = {}
        self.failure: tuple[str, object] | None = None
        for name, value in (('_local', lambda: None), ('_api', self.api), ('PINS', base / 'pins.json'),
                            ('_operator', lambda: self.operator)):
            stub = patch.object(mt, name, value)
            stub.start()
            self.addCleanup(stub.stop)
        mt.prepare()

    def api(self, path, token=None, body=None, expected=(200,)):
        if self.failure is not None and path == self.failure[0]:
            self.assertNotIn(404, expected)
            return self.failure[1]
        if path == 'sys/health':
            self.assertIsNone(token)
            return dict(initialized=True, sealed=False, standby=False, cluster_id=self.cluster)
        if token != self.operator:
            self.assertEqual(self.credentials[token]['policies'], [mt.READER])
            self.assertIsNone(body)
        if path == 'sys/mounts':
            return {'data': {'transit/': {'type': 'transit'}}}
        if path.startswith('transit/keys/'):
            name = path.split('/')[-1]
            if body is not None:
                self.assertNotIn(name, self.keys)
                raw = bytes([1 + len(self.keys)]) * 32
                self.keys[name] = dict(body, name=name, deletion_allowed=False, latest_version=1,
                                       keys={'1': {'public_key': base64.b64encode(raw).decode()}})
                return None
            if name in self.keys:
                return {'data': self.keys[name]}
            self.assertIn(404, expected)
            return None
        if path.startswith('sys/policies/acl/'):
            name = path.split('/')[-1]
            if body is not None:
                self.assertNotIn(name, self.rules)
                self.rules[name] = body['policy']
                return None
            if name in self.rules:
                return {'data': {'name': name, 'policy': self.rules[name]}}
            self.assertIn(404, expected)
            return None
        if body is None:
            raise AssertionError('Expected token operation with a body')
        if path == 'auth/token/create':
            self.assertTrue(body['no_default_policy'])
            self.assertEqual('5m', body['explicit_max_ttl'])
            self.assertFalse(body['renewable'])
            policy, = body['policies']
            self.assertEqual(0 if policy == mt.READER else 1, body['num_uses'])
            created = str(uuid.uuid4())
            self.credentials[created] = dict(body, ttl=299)
            return {'auth': dict(client_token=created, policies=[policy], renewable=False, lease_duration=300)}
        if path == 'auth/token/lookup':
            details = self.credentials[body['token']]
            return {'data': {**details, **(self.bad_field if details['num_uses'] else {})}}
        if path == 'auth/token/revoke':
            self.revoked.append(body['token'])
            return None
        self.fail('unexpected API call')

    def test_scoped_tokens_and_cleanup(self):
        before = mt.PINS.read_bytes()
        mt.prepare()
        self.assertEqual(before, mt.PINS.read_bytes())
        with mt.access() as (mfa_pin, first, permit_pin, second):
            self.assertNotEqual(first, second)
            self.assertNotEqual(mfa_pin, permit_pin)
            self.assertNotIn(self.operator, (first, second))
            for tok, name in zip((first, second), mt.KEYS):
                policy, = self.credentials[tok]['policies']
                rules = self.rules[policy]
                self.assertEqual(1, rules.count('path "'))
                self.assertIn(f'path "transit/sign/{name}"', rules)
                self.assertIn('required_parameters = ["input", "key_version"]', rules)
                self.assertIn('"key_version" = ["1"]', rules)
            mt.check_current()
            with self.assertRaises(ValueError), mt.access():
                self.fail('concurrent access')
        self.assertCountEqual(self.revoked, self.credentials)
        self.assertEqual({'keys', 'cluster'}, set(json.loads(mt.PINS.read_bytes())))
        self.assertNotIn('transit/sign', self.rules[mt.READER])
        with self.assertRaises(ValueError):
            mt.check_current()

    def test_access_denies_drift_and_cleans_up(self):
        for field, value in (('latest_version', True), ('latest_version', 2), ('deletion_allowed', True),
                             ('exportable', True), ('allow_plaintext_backup', True), ('derived', True),
                             ('auto_rotate_period', 30), ('imported', True)):
            with self.subTest(field=field), patch.dict(self.keys[mt.KEYS[0]], {field: value}):
                with self.assertRaises(ValueError), mt.access():
                    self.fail('unexpected key')
        with self.assertRaises(ValueError), mt.access():
            self.rules[mt.POLICIES[mt.KEYS[0]]] += ' '
            mt.check_current()
        self.assertCountEqual(self.revoked, self.credentials)
        with self.assertRaises(ValueError):
            mt.prepare()

    def test_bad_lookup_revokes_even_partial_issue(self):
        for field, value in (('num_uses', 0), ('num_uses', True), ('ttl', 301), ('type', 'batch'),
                             ('policies', ['root']), ('renewable', True), ('identity_policies', ['extra'])):
            self.bad_field = {field: value}
            with self.subTest(field=field), self.assertRaises(ValueError), mt.access():
                self.fail('unsafe token')
            self.assertCountEqual(self.revoked, self.credentials)

    def test_live_diagnostics_redact_provider_errors_and_preserve_cleanup(self):
        terminal = Terminal()
        with patch.object(mt.sys, 'stderr', terminal):
            with patch.object(mt, '_snapshot', side_effect=ValueError(self.operator)), \
                    self.assertRaises(ValueError), mt.access():
                self.fail('unexpected access')
            self.assertIn('OPENBAO_PINS', terminal.getvalue())
            self.bad_field = {'num_uses': 2}
            with self.assertRaises(ValueError), mt.access():
                self.fail('unexpected access')
        self.assertIn('OPENBAO_MFA', terminal.getvalue())
        self.assertEqual(2, len(self.revoked))
        self.assertCountEqual(self.revoked, self.credentials)
        for value in (self.operator, *self.credentials):
            self.assertNotIn(value, terminal.getvalue())

    def test_lookup_ttl_requires_plain_integer_in_range(self):
        class DerivedInt(int):
            pass

        for value in (1, 300):
            self.bad_field = {'ttl': value}
            with self.subTest(ttl=value), mt.access():
                mt.check_current()
        for invalid in (True, DerivedInt(1), '1', 1.0, None, 0, -1, 301):
            self.bad_field = {'ttl': invalid}
            with self.subTest(ttl=invalid), self.assertRaises(ValueError), mt.access():
                self.fail('unsafe token TTL')
        self.assertCountEqual(self.revoked, self.credentials)

    def test_preflight_validates_public_state_before_prompt(self):
        original = mt.PINS.read_bytes()
        pins = json.loads(original)
        first = pins['keys'][mt.KEYS[0]]
        with patch.object(mt, '_operator') as prompt:
            mt.preflight()
            self.cluster = str(uuid.uuid4())
            with self.assertRaises(ValueError):
                mt.preflight()
            self.cluster = pins['cluster']
            for invalid in (None, {**pins, 'extra': 1}, {**pins, 'keys': None},
                            {**pins, 'keys': {key: first for key in mt.KEYS}},
                            {**pins, 'keys': {**pins['keys'], mt.KEYS[0]: 1}}):
                mt.PINS.write_text(json.dumps(invalid), encoding='ascii')
                with self.assertRaises(ValueError):
                    mt.preflight()
            prompt.assert_not_called()
        self.assertFalse(self.credentials)

    def test_missing_or_malformed_mandatory_response_never_provisions(self):
        for endpoint, reply in (('sys/health', None), ('transit/keys/' + mt.KEYS[0], None),
                                ('sys/policies/acl/' + mt.READER, {'data': []}),
                                ('auth/token/create', {'auth': None}), ('auth/token/lookup', {'data': None})):
            self.failure = (endpoint, reply)
            with self.subTest(endpoint=endpoint):
                with self.assertRaises(ValueError), mt.access():
                    self.fail('accepted incomplete response')
            self.assertCountEqual(self.revoked, self.credentials)
        self.assertEqual(1, len(self.revoked))

    def test_replaced_cluster_or_pin_file(self):
        self.cluster = str(uuid.uuid4())
        with self.assertRaises(ValueError), mt.access():
            self.fail('wrong cluster')
        mt.PINS.chmod(0o644)
        with self.assertRaises(ValueError):
            mt.prepare()
        other = mt.PINS.with_suffix('.other')
        mt.PINS.rename(other)
        other.chmod(0o600)
        mt.PINS.symlink_to(other)
        with self.assertRaises(OSError):
            mt.prepare()
        self.assertFalse(self.credentials)


if __name__ == '__main__':
    unittest.main()
