# SafeAI-Desk/infra/account/test_reconcile.py
"""Одноразовые ключи. Реальная криптография без выдачи доступа к базе."""
import base64
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from uuid import uuid4

import reconcile


class RecoveryTest(unittest.TestCase):
    def test_quorum(self):
        plan = dict(domain='SAFEAI-R6-RESTORE-1', deployment=str(uuid4()), issuer='https://id.invalid/realms/r6',
                    version=1, target='123|456|789.0', ledger='a'*64, sessionsVerified=True,
                    replicasVerified=True, expires=300, objects={str(uuid4()):'b'*64})
        raw=json.dumps(plan).encode()
        with tempfile.TemporaryDirectory() as work:
            folder=Path(work)
            (folder/'body').write_bytes(raw)
            def run(*cmd):
                return subprocess.check_output(['openssl',*cmd],cwd=work)
            pins=[]
            signatures=[]
            for _ in range(2):
                run('genpkey','-algorithm','ED25519','-out','key')
                pins.append(base64.b64encode(run('pkey','-in','key','-pubout','-outform','DER')).decode())
                signatures.append(run('pkeyutl','-sign','-inkey','key','-rawin','-in','body'))
            self.assertEqual(plan,reconcile.validate(raw,signatures,pins,100))
            with self.assertRaises(ValueError):
                reconcile.validate(raw, signatures, pins, 300)
            with self.assertRaises(ValueError):
                reconcile.validate(raw, signatures[:1]*2, pins[:1]*2, 100)
            with self.assertRaises(subprocess.CalledProcessError):
                reconcile.validate(raw+b' ',signatures,pins,100)

class RemoteChecks(unittest.TestCase):
    def test_locked_version(self):
        import remote
        from unittest.mock import patch
        from types import SimpleNamespace
        def aws(command, **_):
            self.assertEqual('v8',command[command.index('--version-id')+1])
            if 'get-object' in command:
                Path(command[-1]).write_bytes(b'SAFEAI-R6-EVIDENCE-1|d|p|verified|b')
                return SimpleNamespace(stdout=json.dumps({'VersionId':version}))
            return SimpleNamespace(stdout=json.dumps({'Retention':dict(Mode=mode,RetainUntilDate=date)}))
        with patch.dict('os.environ', SAFEAI_R6_JOURNAL_BUCKET='audit', SAFEAI_R6_JOURNAL_ENDPOINT='https://store.invalid'), patch.object(remote.subprocess,'run',side_effect=aws):
            version,mode,date='v8','COMPLIANCE','2099-01-01T00:00:00Z'
            remote.storage('d','p','b','v8')
            for version,mode,date in [('v7','COMPLIANCE',date),('v8','GOVERNANCE',date),('v8','COMPLIANCE','2020-01-01T00:00:00Z')]:
                with self.assertRaises(ValueError):
                    remote.storage('d','p','b','v8')

    def test_reject_offline(self):
        import remote
        from unittest.mock import patch
        from uuid import uuid4
        client,subject=str(uuid4()),str(uuid4())
        with patch.dict('os.environ', SAFEAI_R6_CLIENT_UUIDS=client,R6_AUDIT_REALM_TOKEN='dummy'),patch.object(remote,'HTTPSConnection') as conn:
            response=conn.return_value.getresponse.return_value
            response.status=200
            for offline in ([],[{'id':'residual'}]):
                response.read.side_effect=[json.dumps(body).encode() for body in
                    ([dict(id=client)],dict(id=subject,enabled=False),[],offline)]
                if offline:
                    with self.assertRaises(ValueError):
                        remote.identity('https://realm.invalid/realms/r6',subject)
                else:
                    remote.identity('https://realm.invalid/realms/r6',subject)
