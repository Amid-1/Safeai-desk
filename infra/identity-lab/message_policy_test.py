"""Offline R3b Keycloak policy tests. No network, Docker or real credentials."""
import base64
import copy
import hashlib
from pathlib import Path
import tempfile
import time
from typing import Callable
import unittest
from unittest.mock import patch
from uuid import uuid4

import message_policy as p


def uid() -> str:
    return str(uuid4())


def mapper(kind: str, **config: str) -> p.Fields:
    return {"protocol": "openid-connect", "protocolMapper": "oidc-" + kind + "-mapper",
            "config": config}


class Fixture:
    """Keycloak Admin API shapes for the exact local lab profile."""

    def __init__(self) -> None:
        self.realm: p.Fields = dict(p.REALM_SETTINGS, id=uid(), notBefore=0, attributes={})
        self.client_id = uid()
        self.client: p.Fields = dict(
            p.CLIENT_SETTINGS, id=self.client_id, notBefore=0, defaultClientScopes=sorted(p.SCOPES),
            attributes={"pkce.code.challenge.method": "S256", "id.token.signed.response.alg": "RS256"},
        )
        self.scope: dict[str, list[p.Fields]] = {s: [mapper("full-name")] for s in p.SCOPES}
        self.scope["acr"] = [mapper("acr", **{"id.token.claim": "true"})]
        self.scope["basic"] = [mapper("sub"), mapper("usersessionmodel-note", **{
            "id.token.claim": "true", "claim.name": "auth_time", "user.session.note": "AUTH_TIME"})]
        self.flow: list[p.Fields] = []
        self.table: dict[str, object] = {
            "": self.realm, "/clients?clientId=" + p.REALM: [self.client], p.FLOW: self.flow,
            "/client-scopes": [{"name": name, "protocolMappers": m} for name, m in self.scope.items()],
        }
        self.public = b"\x30\x82" + bytes(292)
        self.key: p.Fields = {
            "algorithm": "RS256", "kid": "k1", "status": "ACTIVE", "type": "RSA", "use": "SIG",
            "validTo": int(time.time() * 1000) + 60_000, "publicKey": base64.b64encode(self.public).decode(),
        }
        self.keys = [self.key]
        self.table["/keys"] = {"active": {"RS256": "k1"}, "keys": self.keys}
        for index in range(6):
            self.add(index)
        self.actors = (uid(), uid())
        self.users: dict[str, p.Fields] = {}
        self.credentials: dict[str, list[p.Fields]] = {}
        for subject, name in zip(self.actors, ("lab-owner", "lab-approver")):
            path = "/users/" + subject
            self.users[name] = dict(id=subject, enabled=True, username=name, requiredActions=[], notBefore=0)
            self.credentials[name] = [dict(id=uid(), type=k, createdDate=11) for k in ("password", "webauthn")]
            self.table[path] = self.users[name]
            self.table["/users?exact=true&username=" + name] = [self.users[name]]
            self.table[path + "/credentials"] = self.credentials[name]
        self.posts = 0

    def add(self, index: int) -> None:
        level, provider, requirement, priority = p.EXECUTIONS[index]
        item: p.Fields = dict(id=uid(), level=level, priority=priority, requirement=requirement)
        if level == 0:
            item.update(flowId=uid(), displayName=provider, authenticationFlow=True)
        else:
            item["providerId"] = provider
        if provider == p.LOA:
            number = "1" if index == 1 else "2"
            self.configure(item, {"alias": "lab-loa" + number,
                                  "config": {"loa-condition-level": number, "loa-max-age": "0"}})
        self.flow.append(item)

    def configure(self, row: p.Fields, config: p.Fields) -> None:
        assert "authenticationConfig" not in row
        key = uid()
        row["authenticationConfig"] = key
        self.table["/authentication/config/" + key] = {"id": key, **copy.deepcopy(config)}

    def __call__(self, path: str, data: p.Fields | None = None) -> object:
        if data is None:
            return copy.deepcopy(self.table[path])
        self.posts += 1
        if path == "/authentication/executions":
            assert data["parentFlow"] == self.flow[3]["flowId"] and data["requirement"] == "REQUIRED"
            assert data["authenticator"] == p.MARKER
            self.add(6)
        elif path == "/clients/" + self.client_id + "/protocol-mappers/models":
            self.client["protocolMappers"] = [copy.deepcopy(data)]
        else:
            row, = [e for e in self.flow if path == "/authentication/executions/" + p.identifier(e["id"]) + "/config"]
            self.configure(row, data)
        return None


class PolicyTests(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.base = Path(directory.name)
        self.pins = self.base / "pins.json"
        state = patch.object(p, "STATE", self.base)
        state.start()
        self.addCleanup(state.stop)
        self.app = Fixture()

    def test_strict_json_integers_and_canonical_uuid_strings(self) -> None:
        class DerivedInt(int):
            pass

        self.assertEqual(0, p.integer(0))
        for invalid in (False, True, DerivedInt(1), 1.0, "1", None):
            with self.subTest(value=invalid), self.assertRaises(ValueError):
                p.integer(invalid)
        canonical = "a0000000-0000-4000-8000-000000000001"
        self.assertEqual(canonical, p.identifier(canonical))
        for invalid_id in (uuid4(), canonical.upper(), canonical.replace("-", ""),
                           "00000000-0000-0000-0000-000000000000", None):
            with self.subTest(value=invalid_id), self.assertRaises(ValueError):
                p.identifier(invalid_id)

    def test_local_enrollment_and_exact_participant_lookup(self) -> None:
        app = self.app
        with patch.object(p.Admin, "__call__", app), patch.object(p, "PINS", self.pins):
            p.prepare_local()
            self.assertEqual(p.participants(), app.actors)
            self.assertEqual(p.observe(*p.participants()), p.verify(app, self.pins, *app.actors))
            approver = app.users["lab-approver"]
            for invalid in (None, [], [approver, approver], [dict(approver, id=app.actors[0])],
                            [dict(approver, username="other")], [dict(approver, id="bad")]):
                app.table["/users?exact=true&username=lab-approver"] = invalid
                with self.assertRaises(ValueError):
                    p.participants()

    def test_malformed_admin_responses_are_rejected_before_writes(self) -> None:
        for path, invalid in (("", None), (p.FLOW, [None]), ("/client-scopes", None),
                              ("/keys", {"active": None}), ("/clients?clientId=" + p.REALM, [0])):
            app = Fixture()
            app.table[path] = invalid
            with self.subTest(path=path), self.assertRaises(ValueError):
                p.prepare(app, self.pins)
            self.assertEqual(0, app.posts)
            self.assertFalse(self.pins.exists())

    def test_invalid_login_body_rejected(self) -> None:
        with patch.object(p, "local_password", return_value="fixture"), patch.object(p.Admin, "request") as send:
            invalid: tuple[object, ...] = (None, [], {"expires_in": True, "access_token": "a" * 32},
                                           {"expires_in": 60, "access_token": None})
            for body in invalid:
                send.return_value = body
                with self.assertRaises(ValueError):
                    p.Admin()("")
                self.assertEqual(1, send.call_count)
                send.reset_mock()

    def test_explicit_enrollment_is_reentrant_and_cannot_repin(self) -> None:
        app = self.app
        with self.assertRaises((ValueError, KeyError)):
            p.measure(app)
        self.assertEqual(0, app.posts)
        p.prepare(app, self.pins)
        self.assertEqual(5, app.posts)
        pinned = self.pins.read_bytes()
        p.prepare(app, self.pins)
        self.assertEqual(5, app.posts)
        profile, key = p.verify(app, self.pins, *app.actors)
        self.assertEqual(hashlib.sha256(app.public).hexdigest(), key)
        self.assertEqual(64, len(profile))
        app.key["publicKey"] = base64.b64encode(app.public + b"\xff").decode()
        with self.assertRaises(ValueError):
            p.prepare(app, self.pins)
        self.assertEqual(pinned, self.pins.read_bytes())

    def test_refuses_static_or_extra_claims_before_changes(self) -> None:
        self.app.scope["profile"].append(mapper("hardcoded-claim", **{"claim.name": "amr"}))
        with self.assertRaises(ValueError):
            p.prepare(self.app, self.pins)
        self.assertEqual(0, self.app.posts)
        self.assertFalse(self.pins.exists())

    def test_live_drift_denied(self) -> None:
        p.prepare(self.app, self.pins)

        def config(a: Fixture, i: int) -> p.Fields:
            key = p.identifier(a.flow[i]["authenticationConfig"])
            return p.fields(p.fields(a.table["/authentication/config/" + key])["config"])

        changes: tuple[Callable[[Fixture], object], ...] = (
            lambda a: a.realm.update(webAuthnPolicyUserVerificationRequirement="preferred"),
            lambda a: a.client.update(authenticationFlowBindingOverrides={"browser": "alternative"}),
            lambda a: p.fields(a.client["attributes"]).update({"pkce.code.challenge.method": "plain"}),
            lambda a: p.rows(a.client["protocolMappers"])[0].update(protocolMapper="oidc-hardcoded-claim-mapper"),
            lambda a: a.flow[2].update(requirement="ALTERNATIVE"),
            lambda a: a.flow[5].update(providerId="auth-otp-form"),
            lambda a: a.flow[6].update(priority=15),
            lambda a: a.flow.append(a.flow[2]),
            lambda a: config(a, 4).update({"loa-max-age": "600"}),
            lambda a: config(a, 5).update({"default.reference.value": "mfa"}),
            lambda a: a.keys.append(a.key),
            lambda a: a.key.update(status="PASSIVE"),
            lambda a: a.users["lab-owner"].update(enabled=False),
            lambda a: a.users["lab-approver"].update(requiredActions=["UPDATE_PASSWORD"]),
            lambda a: a.credentials["lab-approver"].pop(),
        )
        for index, change in enumerate(changes):
            app = copy.deepcopy(self.app)
            change(app)
            with self.subTest(index=index), self.assertRaises((KeyError, ValueError)):
                p.verify(app, self.pins, *app.actors)

    def test_enrollment_change_alters_digest_and_subject_swap_is_denied(self) -> None:
        app = self.app
        p.prepare(app, self.pins)
        old = p.verify(app, self.pins, *app.actors)
        app.credentials["lab-owner"][0]["id"] = uid()
        self.assertNotEqual(old, p.verify(app, self.pins, *app.actors))
        with self.assertRaises(ValueError):
            p.verify(app, self.pins, *reversed(app.actors))

    def test_deny_symlink_and_insecure_mode(self) -> None:
        p.prepare(self.app, self.pins)
        wrong = self.base / "link"
        wrong.symlink_to(self.pins)
        with self.assertRaises(OSError):
            p.verify(self.app, wrong)
        self.pins.chmod(0o644)
        with self.assertRaises(ValueError):
            p.verify(self.app, self.pins)

    def test_no_deployed_admin_without_local_compose_pin(self) -> None:
        config = self.base / "compose.env"
        image = "quay.io/keycloak/keycloak@sha256:" + "a" * 64
        config.write_text(f"LAB_KEYCLOAK_IMAGE={image}\nLAB_ADMIN_PASSWORD=" + "X" * 43 +
                          "\nLAB_OPENBAO_IMAGE=fixture\n", encoding="ascii")
        config.chmod(0o600)
        with patch.object(p.subprocess, "check_output", return_value="tcp://remote"), \
                patch.object(p.http.client.HTTPConnection, "request") as post:
            with self.assertRaises(ValueError):
                p.Admin()("")
            post.assert_not_called()


if __name__ == "__main__":
    unittest.main()
