"""Offline smoke tests: public fixtures only, no private keys or network."""
import base64
import json
import unittest
from pathlib import Path
import lab

FIX = json.loads((Path(__file__).parent / 'fixtures.json').read_text())
FIX['cases'] = {name: '.'.join(parts) for name, parts in FIX['cases'].items()}

class LabTests(unittest.TestCase):
    def test_valid_id_token(self):
        self.assertEqual('lab-subject', lab.validate_id_token(FIX['cases']['valid'], FIX['jwks'], 'fixture-nonce', 10000, 10012))

    def test_invalid_id_tokens(self):
        for name, token in FIX['cases'].items():
            if name == 'valid':
                continue
            with self.subTest(name=name), self.assertRaises(ValueError):
                lab.validate_id_token(token, FIX['jwks'], 'fixture-nonce', 10000, 10012)

    def test_ambiguous_jwks(self):
        with self.assertRaises(ValueError):
            lab.validate_id_token(FIX['cases']['valid'], {'keys': FIX['jwks']['keys'] * 2}, 'fixture-nonce', 10000, 10012)

    def test_duplicate_json(self):
        with self.assertRaises(ValueError):
            lab.json_read('{"acr":"1","acr":"2"}')

    def test_ed25519_real_signature(self):
        data = FIX['ed25519']
        key, message, sig = (base64.b64decode(data[k]) for k in ('key', 'message', 'signature'))
        self.assertTrue(lab.verify_signature('Ed25519', [key], message, sig))
        self.assertFalse(lab.verify_signature('Ed25519', [key], message + b'changed', sig))

    def test_realm_boundary(self):
        realm = json.loads((Path(__file__).parent / 'realm.json').read_text())
        client, = realm['clients']
        self.assertEqual([lab.REDIRECT], client['redirectUris'])
        self.assertEqual('S256', client['attributes']['pkce.code.challenge.method'])
        self.assertFalse(client['directAccessGrantsEnabled'])
        self.assertFalse(client['implicitFlowEnabled'])
        self.assertFalse(client['serviceAccountsEnabled'])
        self.assertFalse(realm['registrationAllowed'])
        self.assertEqual('required', realm['webAuthnPolicyUserVerificationRequirement'])
        flows = {f['alias']: f for f in realm['authenticationFlows']}
        self.assertEqual('webauthn-authenticator', flows['lab-level-2']['authenticationExecutions'][1]['authenticator'])
        self.assertEqual('REQUIRED', flows['lab-level-2']['authenticationExecutions'][1]['requirement'])
        self.assertEqual('0', realm['authenticatorConfig'][1]['config']['loa-max-age'])

if __name__ == '__main__':
    unittest.main(verbosity=2)
