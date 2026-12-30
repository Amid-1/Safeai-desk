# SafeAI-Desk/infra/knowledge/test_live_acceptance.py
import json
import unittest
from unittest.mock import patch
import live_acceptance as live


class LiveTest(unittest.TestCase):
    def test_binding(self):
        challenge = dict(created=100, nonce="a")
        cfg = dict(subject="operator", issuer="idp", acr="step-up", mfa_spki="pin")
        event = dict(subject="operator", issuer="idp", acr="step-up", mfa=True,
                     challenge=challenge, auth_time=101)
        with patch.object(live, "verify") as verify:
            live.check_mfa(json.dumps(event).encode(), b"s", cfg, challenge, 102)
            verify.assert_called_once()
            for change in (dict(mfa=False), dict(mfa=1), dict(auth_time=99), dict(auth_time=103),
                           dict(subject="other"), dict(challenge={}), dict(issuer="other"), dict(acr="")):
                with self.assertRaises(ValueError):
                    live.check_mfa(json.dumps(event | change).encode(), b"s", cfg, challenge, 102)

    def test_wrong_version_or_retention(self):
        loc = dict(bucket="journal", key="export", profile="audit", owner="owner", version="v1")
        with patch.object(live.subprocess, "run") as run:
            for version, mode, year in (("v2","COMPLIANCE",2099),("v1","GOVERNANCE",2099),
                                        ("v1","COMPLIANCE",2001)):
                run.return_value.stdout = json.dumps(dict(VersionId=version, ObjectLockMode=mode,
                    ObjectLockRetainUntilDate=f"{year}-01-01T00:00:00Z"))
                with self.assertRaises(ValueError):
                    live.journal(loc, "digest")
