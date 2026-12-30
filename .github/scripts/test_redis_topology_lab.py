"""Offline checks for the disposable Redis TLS lab and its evidence gate."""
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]


def load(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise ImportError("Cannot load Redis lab module")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


lab = load("redis_lab", ROOT / "infra/redis-tls-lab/run.py")
reports = load("redis_reports", ROOT / ".github/scripts/check-redis-topology-reports.py")


class LabTests(unittest.TestCase):
    def test_all_ports_are_tls_only(self):
        for port in lab.DATA + lab.CLUSTER + lab.SENTINELS + (lab.WRONG,):
            with self.subTest(port=port):
                config = lab.config(port, "a" * 64, "b" * 64).splitlines()
                self.assertIn("port 0", config)
                self.assertIn(f"tls-port {port}", config)
                self.assertIn("tls-auth-clients yes", config)
                self.assertIn("tls-replication yes", config)
                self.assertIn("protected-mode yes", config)
                self.assertIn("requirepass " + ("b" if port in lab.SENTINELS else "a") * 64, config)
                self.assertNotIn("bind 0.0.0.0", config)
                if port in lab.SENTINELS:
                    self.assertIn(f"sentinel auth-pass {lab.MASTER} " + "a" * 64, config)
                if port in lab.CLUSTER:
                    self.assertIn("tls-cluster yes", config)
                    self.assertIn(f"cluster-announce-tls-port {port}", config)

    def test_reject_foreign_port_or_reused_credentials(self):
        for port, a, b in ((6379, "a" * 64, "b" * 64), (lab.DATA[0], "a" * 64, "a" * 64)):
            with self.subTest(port=port), self.assertRaises(lab.LabError):
                lab.config(port, a, b)

    def test_pki_real_certificate_checks_and_separation(self):
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            server, client = lab.material(root)
            self.assertFalse((root / "pki").exists())
            self.assertFalse((server / "ca.key").exists())
            self.assertFalse((client / "server.key").exists())
            self.assertFalse((client / "rogue.crt").exists())
            self.assertNotEqual((client / "data-auth").read_bytes(),
                                (client / "sentinel-auth").read_bytes())
            self.assertEqual(len(list(server.glob("*.conf"))), 13)
            for leaf, ip, expected in (("server", "127.0.0.1", True),
                                       ("wrong", "127.0.0.2", True),
                                       ("wrong", "127.0.0.1", False)):
                check = subprocess.run(
                    ["openssl", "verify", "-CAfile", str(server / "ca.crt"),
                     "-purpose", "sslserver", "-verify_ip", ip, str(server / f"{leaf}.crt")],
                    capture_output=True, timeout=10,
                )
                self.assertEqual(expected, check.returncode == 0)
            for ca, correct in (("ca.crt", True), ("rogue.crt", False)):
                result = subprocess.run(
                    ["openssl", "verify", "-CAfile", str(server / ca), "-purpose", "sslclient",
                     str(client / "client.crt")],
                    capture_output=True, timeout=10,
                )
                self.assertEqual(correct, result.returncode == 0)

    def test_negative_probes_distinguish_transport_and_auth_or_runner_errors(self):
        for code, stdout, stderr, passed in (
            (1, "", "SSL_connect failed: certificate verify failed", True),
            (1, "", "Server closed the connection", True),
            (1, "NOAUTH Authentication required", "", False),
            (0, "NOAUTH Authentication required", "", False),
            (1, "", "Error response from daemon: SSL error", False),
            (1, "", "Connection refused", False),
            (1, "", "arbitrary failure", False),
            (0, "", "SSL error", False),
        ):
            with self.subTest(stderr=stderr):
                self.assertEqual(passed, lab.rejected_transport(
                    subprocess.CompletedProcess([], code, stdout, stderr)))

    def test_isolation_arguments_and_inspection(self):
        container = "a" * 64
        host = {"NetworkMode": "none", "PortBindings": {}, "Privileged": False,
                "ReadonlyRootfs": True}
        docker = lab.Docker(ROOT)
        with patch.object(lab, "run_quiet", side_effect=[container, json.dumps([{"HostConfig": host}])]) as run:
            self.assertEqual(container, docker.create("image", "none", [], [], ["/bin/sh"], memory="768m"))
        args = run.call_args_list[0].args[0]
        self.assertIn("--read-only", args)
        self.assertEqual("none", args[args.index("--network") + 1])
        self.assertEqual("ALL", args[args.index("--cap-drop") + 1])
        for forbidden in ("-p", "--publish", "--privileged"):
            self.assertNotIn(forbidden, args)
        host["PortBindings"] = {"6379/tcp": [{"HostPort": "6379"}]}
        with patch.object(lab, "run_quiet", side_effect=[container, json.dumps([{"HostConfig": host}])]):
            with self.assertRaises(lab.LabError):
                docker.create("image", "none", [], [], ["/bin/sh"], memory="768m")

    def test_pinned_images_and_isolated_workflow(self):
        lock = lab.images(ROOT)
        self.assertEqual({"redis", "jdk"}, set(lock))
        workflow = (ROOT / ".github/workflows/redis-topology-ci.yml").read_text(encoding="utf-8")
        for forbidden in ("secrets.", "vars.", "environment: redis-topology-test", "continue-on-error:"):
            self.assertNotIn(forbidden, workflow)
        for required in ("pull_request:", "persist-credentials: false", "if-no-files-found: error",
                         "summary.json", "infra/redis-tls-lab/run.py"):
            self.assertIn(required, workflow)
        helper = Path(ROOT, lab.HELPER)
        java = helper.read_text(encoding="utf-8")
        self.assertIn("verifyPeer(SslVerifyMode.FULL)", java)
        self.assertIn(".withVerifyPeer(SslVerifyMode.FULL)", java)
        self.assertNotIn("disablePeerVerification", java)
        sentinel_path = Path(helper.parent, "RedisSentinelFailoverIT.java")
        sentinel = sentinel_path.read_text(encoding="utf-8")
        self.assertNotIn("new Socket(", sentinel)
        self.assertIn("connectSentinel()", sentinel)

    def test_static_cli_preserves_tls_and_unauthenticated_plaintext_probe(self):
        container = "a" * 64
        completed = subprocess.CompletedProcess([], 0, "PONG\n", "")
        with patch.object(lab.subprocess, "run", return_value=completed) as run:
            self.assertIs(completed, lab.Docker.cli(container, lab.SENTINELS[0], "PING"))
            args = run.call_args.args[0]
            self.assertEqual([
                "docker", "exec", container, "sh", "-euc", lab.AUTH,
                "sh", "/lab-server/sentinel-auth", "-h", "127.0.0.1", "-p",
                str(lab.SENTINELS[0]), "--raw", "--tls", "--cacert", "/lab-server/ca.crt",
                "--cert", "/lab-server/client.crt", "--key", "/lab-server/client.key", "PING",
            ], args)
            self.assertEqual(8, run.call_args.kwargs["timeout"])
            lab.Docker(ROOT).cli(container, lab.DATA[0], "PING", tls=False, authenticated=False)
            args = run.call_args.args[0]
            self.assertEqual([
                "docker", "exec", container, "sh", "-euc",
                'unset REDISCLI_AUTH; shift; exec redis-cli "$@"', "sh",
                "/lab-server/data-auth", "-h", "127.0.0.1", "-p", str(lab.DATA[0]), "--raw", "PING",
            ], args)

    def test_main_accepts_resolved_report_and_optional_private_logs(self):
        with tempfile.TemporaryDirectory() as name:
            root = Path(name).resolve()
            repository = root / "repository"
            repository.mkdir()
            report = root / "report"
            for logs in (None, root / "private-logs"):
                args = ["run.py", "--report-dir", str(report)]
                if logs is not None:
                    args += ["--local-logs", str(logs)]
                with self.subTest(logs=logs), patch.object(lab, "ROOT", repository), patch.dict(
                    lab.os.environ, {"GITHUB_ACTIONS": ""},
                ), patch.object(sys, "argv", args), patch.object(
                    lab.signal, "signal",
                ), patch.object(lab, "launch", return_value=0) as launch:
                    self.assertEqual(0, lab.main())
                    launch.assert_called_once_with(report, logs)

    def test_main_rejects_existing_logs_or_paths_inside_report_or_repository(self):
        with tempfile.TemporaryDirectory() as name:
            root = Path(name).resolve()
            repository = root / "repository"
            repository.mkdir()
            report = root / "report"
            existing = root / "existing"
            existing.mkdir()
            for destination, logs in ((report, existing), (report, report / "raw"),
                                      (report, repository / "raw"), (repository / "report", None)):
                args = ["run.py", "--report-dir", str(destination)]
                if logs is not None:
                    args += ["--local-logs", str(logs)]
                with self.subTest(destination=destination, logs=logs), patch.object(
                    lab, "ROOT", repository,
                ), patch.dict(lab.os.environ, {"GITHUB_ACTIONS": ""}), patch.object(
                    sys, "argv", args,
                ), patch.object(lab.signal, "signal"), patch.object(
                    lab, "launch",
                ) as launch, patch.object(sys, "stderr", io.StringIO()) as stderr:
                    self.assertEqual(1, lab.main())
                    launch.assert_not_called()
                    self.assertIn("FAIL: Redis TLS lab:", stderr.getvalue())

    def test_preflight_failure_still_writes_failed_evidence(self):
        with tempfile.TemporaryDirectory() as name:
            target = Path(name) / "report"
            with patch.object(lab, "execute_lab", side_effect=lab.LabError("fixture")):
                with self.assertRaises(lab.LabError):
                    lab.launch(target, None)
            self.assertEqual("FAIL", json.loads((target / "summary.json").read_text())["status"])


class ReportTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def fixture(self):
        expected: dict[str, set[str]] = reports.EXPECTED
        for cls, methods in expected.items():
            suite = ElementTree.Element("testsuite", name=cls, tests=str(len(methods)),
                                        failures="0", errors="0", skipped="0")
            for name in sorted(methods):
                if not isinstance(name, str):
                    raise TypeError("Expected a string test method name")
                ElementTree.SubElement(suite, "testcase", classname=cls, name=name)
            ElementTree.ElementTree(suite).write(self.root / f"TEST-{cls}.xml")

    def test_three_methods_accepted(self):
        self.fixture()
        self.assertEqual(3, len(reports.verify_reports(self.root)))

    def test_missing_suite_rejected(self):
        self.fixture()
        next(self.root.glob("TEST-*.xml")).unlink()
        with self.assertRaises(ValueError):
            reports.verify_reports(self.root)

    def test_bad_case_rejected_even_with_zero_suite_counters(self):
        for tag in reports.BAD:
            self.fixture()
            file = next(self.root.glob("TEST-*.xml"))
            tree = ElementTree.parse(file)
            case = tree.getroot().find("testcase")
            self.assertIsNotNone(case)
            ElementTree.SubElement(case, tag)
            tree.write(file)
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                reports.verify_reports(self.root)

    def test_duplicate_or_wrong_case_rejected(self):
        self.fixture()
        file = next(self.root.glob("TEST-*.xml"))
        tree = ElementTree.parse(file)
        suite = tree.getroot()
        case = suite.find("testcase")
        self.assertIsNotNone(case)
        suite.append(case)
        tree.write(file)
        with self.assertRaises(ValueError):
            reports.verify_reports(self.root)


if __name__ == "__main__":
    unittest.main()
