# SafeAI-Desk/infra/knowledge/test_independent.py
import base64
import json
from pathlib import Path
import subprocess
import tempfile
import time
import unittest
from typing import Any
from unittest.mock import patch
from uuid import uuid4

import independent as signer
import replica_audit as audit


class Signing(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.cfg: dict[str, Any] = dict(key="knowledge", deployment="eu", version=2, revision=1, journal=tmp.name)
        for name in ("issuer", "approver"):
            key = self.root / name
            subprocess.run(["openssl", "genpkey", "-algorithm", "ED25519", "-out", key], check=True)
            data = subprocess.check_output(["openssl", "pkey", "-in", key, "-pubout", "-outform", "DER"])
            self.cfg[name] = base64.b64encode(data).decode()
        ids = [str(uuid4()) for _ in range(8)]
        now = int(time.time())
        self.body = "|".join(["SAFEAI-KNOWLEDGE-LAB-1", *ids[:5], "1", *ids[5:7],
                              str(now), str(now+200), ids[7], "1","2","3","4","5","a"*64,"6","b"*64]).encode()
        self.msg = signer.canonical(self.cfg, self.body)
        self.approval = self.sign("approver", signer.approval_bytes(self.msg))
        self.output = self.root / "receipt"

    def sign(self, name, data):
        path = self.root / "input"
        path.write_bytes(data)
        return subprocess.check_output(["openssl", "pkeyutl", "-sign", "-rawin", "-inkey",
                                        self.root / name, "-in", path])

    def issue(self):
        signer.issue(self.cfg, self.body, self.approval, self.output)

    def test_configuration_pin_and_separate_keys(self):
        path = self.root / "sign.json"
        cfg = self.cfg | dict(service="guard", host="kms.example", port=8200,
                              token="/run/token", ca="/etc/knowledge/ca.pem")
        path.write_text(json.dumps(cfg))
        pin = signer.sha(path.read_bytes())
        self.assertEqual(signer.settings(path, pin), cfg)
        path.write_text(json.dumps(cfg | {"revision": 2}))
        with self.assertRaisesRegex(ValueError, "untrusted configuration"):
            signer.settings(path, pin)
        path.write_text(json.dumps(cfg | {"issuer": cfg["approver"]}))
        with self.assertRaisesRegex(ValueError, "distinct keys"):
            signer.settings(path, signer.sha(path.read_bytes()))

    def test_revision_invalidates_approval(self):
        self.cfg["revision"] += 1
        with self.assertRaises(subprocess.CalledProcessError):
            self.issue()

    def test_signed_once(self):
        with patch.object(signer, "plan", return_value=self.body), patch.object(signer, "record") as db, \
                patch.object(signer, "transit", return_value=self.sign("issuer", self.msg)) as kms:
            self.issue()
            with self.assertRaises(FileExistsError):
                self.issue()
            self.assertEqual(kms.call_count, 1)
            self.assertEqual(db.call_count, 2)
            self.assertEqual(json.loads(self.output.read_text())["permit"], self.msg.decode())

    def test_history_reverification(self):
        parts = self.msg.decode().split("|")
        row = [parts[5], parts[11], parts[12], int(parts[13]), int(parts[14]),
               self.msg.decode(), self.approval.hex(), self.sign("issuer", self.msg).hex()]
        audit.check_history([json.dumps(row)], [self.cfg])
        with self.assertRaises(ValueError):
            audit.check_history([json.dumps(row)], [])
        row[-1] = "00"*64
        with self.assertRaises(subprocess.CalledProcessError):
            audit.check_history([json.dumps(row)], [self.cfg])

    def test_wrong_deployment(self):
        self.cfg["deployment"] = "other"
        with self.assertRaises(subprocess.CalledProcessError):
            self.issue()

    def test_lab_signature_rejected(self):
        with patch.object(signer, "plan", return_value=self.body), patch.object(signer, "record"), \
                patch.object(signer, "transit", return_value=self.sign("issuer", self.body)):
            with self.assertRaises(subprocess.CalledProcessError):
                self.issue()
        self.assertFalse(self.output.exists())

    def test_timeout_consumes_attempt(self):
        with patch.object(signer, "plan", return_value=self.body), patch.object(signer, "record"), \
                patch.object(signer, "transit", side_effect=TimeoutError) as kms:
            with self.assertRaises(TimeoutError):
                self.issue()
            with self.assertRaises(FileExistsError):
                self.issue()
            self.assertEqual(kms.call_count, 1)
            self.assertFalse(self.output.exists())

    def test_live_drift(self):
        with patch.object(signer, "plan", side_effect=[self.body,self.body,b"changed"]), \
                patch.object(signer, "record") as db, \
                patch.object(signer, "transit", return_value=self.sign("issuer", self.msg)):
            with self.assertRaisesRegex(ValueError, "after signing"):
                self.issue()
            self.assertEqual(db.call_count, 1)
            self.assertFalse(self.output.exists())

    def test_unconfirmed_commit(self):
        with patch.object(signer, "plan", return_value=self.body), \
                patch.object(signer, "record", side_effect=[None, TimeoutError]), \
                patch.object(signer, "transit", return_value=self.sign("issuer", self.msg)):
            with self.assertRaises(TimeoutError):
                self.issue()
            self.assertFalse(self.output.exists())


class Replica(unittest.TestCase):
    @staticmethod
    def scan(pages: list[Any], upload: bool = False) -> None:
        with patch.object(audit.recovery, "aws", side_effect=pages):
            audit.scan({"bucket":"copy"}, "target", upload, time.time()+30)

    def test_second_page(self):
        page = dict(Name="copy", Prefix="target", IsTruncated=True, NextKeyMarker="target-more",
                    NextVersionIdMarker="second")
        last = dict(Name="copy", Prefix="target", IsTruncated=False)
        self.scan([page, last])
        for group in ("Versions","DeleteMarkers"):
            with self.assertRaisesRegex(ValueError, "object remains"):
                self.scan([page, last | {group:[{"Key":"target"}]}])
        with self.assertRaisesRegex(ValueError, "pagination"):
            self.scan([page, page])

    def test_multipart(self):
        with self.assertRaisesRegex(ValueError, "object remains"):
            self.scan([dict(Bucket="copy", Prefix="target", IsTruncated=False, Uploads=[{"Key":"target"}])], True)

    def test_unavailable(self):
        with self.assertRaises(TimeoutError):
            self.scan([TimeoutError])

    def test_replay_boundary(self):
        self.assertLess(audit.lsn("1/FFFFFFFF"), audit.lsn("2/0"))
        with self.assertRaises(ValueError):
            audit.lsn("1/FFFFFFFF0")


class TransitHTTPS(unittest.TestCase):
    def test_https_contract(self):
        import http.server
        import ssl
        import socket
        import threading
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            token, ca, key = root / "token", root / "ca", root / "key"
            token.write_text("test-only")
            token.chmod(0o600)
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                            "-keyout", key, "-out", ca, "-subj", "/CN=localhost",
                            "-addext", "subjectAltName=IP:127.0.0.1"], check=True, capture_output=True)
            sent = []
            sig = base64.b64encode(bytes(64)).decode()
            replies = [(200, "vault:v2:" + sig), (200, "vault:v3:" + sig), (307, "vault:v2:" + sig)]

            class Handler(http.server.BaseHTTPRequestHandler):
                def log_message(self, *args):
                    pass

                # HTTPServer requires this exact standard-library method name.
                # noinspection PyPep8Naming
                def do_POST(self):
                    sent.append((self.path, self.headers["X-Vault-Token"],
                                 json.loads(self.rfile.read(int(self.headers["Content-Length"])))))
                    status, value = replies.pop(0)
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(json.dumps({"data": {"signature": value}}).encode())

            def request_handler(connection: socket.socket, client_address: tuple[str, int],
                                http_server: http.server.HTTPServer) -> http.server.BaseHTTPRequestHandler:
                return Handler(connection, client_address, http_server)

            with http.server.HTTPServer(("127.0.0.1", 0), request_handler) as server:
                context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                context.load_cert_chain(ca, key)
                server.socket = context.wrap_socket(server.socket, server_side=True)
                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                try:
                    cfg = dict(token=token, ca=ca, version=2, key="knowledge", host="127.0.0.1",
                               port=server.server_port)
                    self.assertEqual(signer.transit(cfg, b"abc"), bytes(64))
                    for _ in range(2):
                        with self.assertRaises(ValueError):
                            signer.transit(cfg, b"abc")
                    self.assertEqual(sent, [("/v1/transit/sign/knowledge", "test-only",
                                             {"input": "YWJj", "key_version": 2})] * 3)
                finally:
                    server.shutdown()
                    thread.join(timeout=3)
