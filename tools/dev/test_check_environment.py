"""Offline regression tests: project manifests, mocked version commands and reports."""
from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import check_environment as dev


class EnvironmentTests(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.write_pom("backend", "java.version", "[3.9,)")
        self.write_pom("attestation-service", "maven.compiler.release", "[3.9,4)")
        self.write("backend/.mvn/wrapper/maven-wrapper.properties",
                   "distributionUrl=https://example.invalid/apache-maven-3.9.12-bin.zip\n")
        wrapper = self.write("backend/mvnw", "# never execute\n")
        wrapper.chmod(0o755)
        self.write("backend/mvnw.cmd", "rem never execute\n")
        self.write("attestation-service/maven.sh", "# never execute\n")
        self.write_package()

    def write(self, name: str, content: str) -> Path:
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        return path

    def write_pom(self, module: str, release_property: str, mvn: str) -> None:
        self.write(f"{module}/pom.xml", f"""<project xmlns="http://maven.apache.org/POM/4.0.0">
            <properties><{release_property}>21</{release_property}></properties>
            <build><plugins><plugin><configuration><rules>
                <requireJavaVersion><version>[21,22)</version></requireJavaVersion>
                <requireMavenVersion><version>{mvn}</version></requireMavenVersion>
            </rules></configuration></plugin></plugins></build>
            </project>""")

    def write_package(self, node: str = ">=24.0.0 <25", npm: str = ">=11.0.0 <12",
                      pin: str = "npm@11.17.0") -> None:
        self.write("frontend/package.json", json.dumps({
            "engines": {"node": node, "npm": npm}, "packageManager": pin,
        }))

    def test_contract_uses_both_maven_modules(self) -> None:
        policy = dev.read_policy(self.root)
        self.assertEqual(21, policy.java_major)
        self.assertEqual("3.9.12", policy.wrapper)
        self.assertTrue(all(rule.accepts("3.9.12") for rule in policy.maven))
        self.assertFalse(all(rule.accepts("4.0.0") for rule in policy.maven))
        self.assertFalse(all(rule.accepts("3.8.9") for rule in policy.maven))

    def test_frontend_contract_follows_manifest(self) -> None:
        self.write_package(">=25.1.0 <26", ">=12.0.0 <13", "npm@12.1.2")
        policy = dev.read_policy(self.root)
        self.assertFalse(policy.node.accepts("24.99.0"))
        self.assertFalse(policy.node.accepts("25.0.9"))
        self.assertTrue(policy.node.accepts("25.1.0"))
        self.assertFalse(policy.node.accepts("26.0.0"))
        self.assertEqual("12.1.2", policy.npm_pin)

    def test_unknown_contract_fails_closed(self) -> None:
        self.write_package("^24.0.0")
        rows = dev.collect(self.root)
        self.assertEqual("FAIL", dev.summary(rows))
        self.assertIn("Unsupported frontend", rows[0].detail)

    def test_duplicate_frontend_keys_rejected_before_probes(self) -> None:
        for content in (
            '{"engines": {}, "engines": {}}',
            '{"engines": {"node": ">=24 <25", "node": ">=25 <26"}}',
        ):
            with self.subTest(content=content), patch.object(dev, "probe") as probe:
                self.write("frontend/package.json", content)
                rows = dev.collect(self.root)
                self.assertEqual("FAIL", dev.summary(rows))
                self.assertIn("Duplicate JSON key", rows[0].detail)
                probe.assert_not_called()

    def test_invalid_frontend_fields_rejected(self) -> None:
        for content in (
            "[]",
            '{"engines": null}',
            '{"engines": {"node": 24, "npm": ">=11 <12"}}',
            '{"engines": {"node": ">=24 <25", "npm": ">=11 <12"}, "packageManager": 11}',
        ):
            with self.subTest(content=content):
                self.write("frontend/package.json", content)
                self.assertEqual("FAIL", dev.summary(dev.collect(self.root)))

    def test_uncontrolled_manifest_error_redacted(self) -> None:
        with patch.object(dev, "read_policy", side_effect=ValueError("private content")):
            rows = dev.collect(self.root)
        self.assertEqual("FAIL", dev.summary(rows))
        self.assertNotIn("private content", rows[0].detail)

    def test_empty_report_is_not_success(self) -> None:
        self.assertEqual("FAIL", dev.summary([]))

    def test_compiler_contract_mismatch(self) -> None:
        path = self.root / "attestation-service/pom.xml"
        content = path.read_text(encoding="utf-8").replace(">21<", ">22<")
        path.write_text(content, encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "compiler contracts differ"):
            dev.read_policy(self.root)

    def test_npm_pin_outside_range(self) -> None:
        self.write_package(pin="npm@12.1.0")
        with self.assertRaisesRegex(ValueError, "outside engines.npm"):
            dev.read_policy(self.root)

    def test_wrapper_pin_outside_range(self) -> None:
        self.write("backend/.mvn/wrapper/maven-wrapper.properties",
                   "distributionUrl=https://example.invalid/apache-maven-4.0.0-bin.zip\n")
        with self.assertRaisesRegex(ValueError, "Wrapper pin conflicts"):
            dev.read_policy(self.root)

    def test_wrapper_missing(self) -> None:
        policy = dev.read_policy(self.root)
        (self.root / "backend/mvnw.cmd").unlink()
        self.assertEqual("FAIL", dev.wrapper_check(self.root, policy, True).status)

    def test_version_bounds_and_prerelease(self) -> None:
        node = dev.read_policy(self.root).node
        for version in ("23.9.0", "24.0.0-rc.1", "25.0.0"):
            with self.subTest(version=version):
                row = dev.assess("Node", dev.Probe(version, ""), node.text, (node,),
                                 stable=True)
                self.assertEqual("FAIL", row.status)
        self.assertEqual("PASS", dev.assess("Node", dev.Probe("24.9.0", ""), node.text,
                                            (node,), stable=True).status)

    def test_compatible_npm_pin_mismatch_is_warning(self) -> None:
        policy = dev.read_policy(self.root)
        row = dev.assess("npm", dev.Probe("11.21.3", ""), policy.npm.text,
                         (policy.npm,), pin=policy.npm_pin, stable=True)
        self.assertEqual("WARN", row.status)

    def test_compose_major_versions(self) -> None:
        for version, status in (
            ("2.39.0-desktop.1", "PASS"), ("5.6.0", "WARN"),
            ("1.29.2", "FAIL"), ("6.0.0", "FAIL"),
        ):
            with self.subTest(version=version):
                self.assertEqual(status, dev.assess_compose(dev.Probe(version, "")).status)

    def test_optional_maven_absence(self) -> None:
        value = dev.Probe(None, "command not found")
        self.assertEqual("INFO", dev.assess("Maven", value, "optional", optional=True).status)
        self.assertEqual("FAIL", dev.assess("Maven", value, "required").status)

    def test_probe_timeout_and_missing(self) -> None:
        command = ["tool", "--version"]
        for error, detail in (
            (FileNotFoundError(), "command not found"),
            (subprocess.TimeoutExpired(command, 10), "version command timed out"),
            (PermissionError(), "version command could not start"),
        ):
            with self.subTest(detail=detail), patch.object(dev.subprocess, "run",
                                                          side_effect=error):
                self.assertEqual(dev.Probe(None, detail),
                                 dev.probe(self.root, command, r"(\d+)"))

    def test_probe_is_noninteractive(self) -> None:
        command = ["tool", "--version"]
        result = subprocess.CompletedProcess(command, 0, "1.2.3", "")
        with patch.object(dev.subprocess, "run", return_value=result) as run:
            self.assertEqual("1.2.3", dev.probe(self.root, command, dev.VERSION_TOKEN).version)
        self.assertEqual(command, run.call_args.args[0])
        self.assertEqual(self.root, run.call_args.kwargs["cwd"])
        self.assertEqual(subprocess.DEVNULL, run.call_args.kwargs["stdin"])
        self.assertEqual(10, run.call_args.kwargs["timeout"])

    def test_probe_ansi_and_redacts_failure(self) -> None:
        command = ["mvn", "--version"]
        result = subprocess.CompletedProcess(command, 0, "\x1b[32mApache Maven 3.9.12\x1b[0m", "")
        with patch.object(dev.subprocess, "run", return_value=result):
            found = dev.probe(self.root, command, r"Apache Maven " + dev.VERSION_TOKEN)
            self.assertEqual("3.9.12", found.version)
        failed = subprocess.CompletedProcess(command, 1, "", "private credential example")
        with patch.object(dev.subprocess, "run", return_value=failed):
            self.assertEqual(dev.Probe(None, "version command exit 1"),
                             dev.probe(self.root, command, r"(\d+)"))
        malformed = subprocess.CompletedProcess(command, 0, "private credential example", "")
        with patch.object(dev.subprocess, "run", return_value=malformed):
            self.assertEqual(dev.Probe(None, "version output not recognized"),
                             dev.probe(self.root, command, r"(\d+)"))

    def fixture_probe(self, root: Path, command: list[str], pattern: str) -> dev.Probe:
        name = Path(command[0]).stem
        versions: dict[str, str | None] = {
            "java": "21.0.11", "javac": "21.0.11", "mvn": None, "node": "24.9.0",
            "npm": "11.17.0", "docker": "28.1.0", "git": "2.50.0", "bash": "3.2.57",
        }
        self.assertIn(name, versions)
        version = versions[name]
        self.assertEqual(self.root, root)
        self.assertTrue(pattern)
        if name == "docker" and command[1:] == ["compose", "version", "--short"]:
            version = "2.39.0"
        else:
            self.assertIn(command[1:], (["--version"], ["-version"]))
        return dev.Probe(version, "" if version else "command not found")

    def test_report_checks_all_tools_without_wrapper_or_daemon(self) -> None:
        with patch.dict(os.environ, {"JAVA_HOME": ""}), patch.object(
            dev, "probe", side_effect=self.fixture_probe,
        ) as probe:
            before = {p: p.read_bytes() for p in self.root.rglob("*") if p.is_file()}
            rows = dev.collect(self.root)
            calls = [call.args[1] for call in probe.call_args_list]
            after = {p: p.read_bytes() for p in self.root.rglob("*") if p.is_file()}
        self.assertEqual(before, after)
        self.assertEqual("WARN" if os.name == "nt" else "PASS", dev.summary(rows))
        self.assertTrue(any(command[-3:] == ["compose", "version", "--short"]
                            for command in calls))
        self.assertFalse(any("mvnw" in command[0] for command in calls))
        self.assertEqual("INFO", next(row.status for row in rows if row.tool == "Docker daemon"))

    def test_realistic_version_output_formats(self) -> None:
        def launch(command: list[str], **_kwargs: object) -> subprocess.CompletedProcess[str]:
            name = Path(command[0]).stem
            outputs = {
                "javac": "javac 21.0.11\n",
                "mvn": "\x1b[0mApache Maven 3.9.12 (revision)\nJava version: 21.0.11\n",
                "node": "v24.24.0\n",
                "npm": "11.17.0\n",
                "docker": "Docker version 29.0.0, build abc123\n",
                "git": "git version 2.52.0.windows.1\n",
                "bash": "GNU bash, version 3.2.57(1)-release (arm64-apple-darwin)\n",
            }
            if name == "java":
                return subprocess.CompletedProcess(
                    command, 0, "", 'openjdk version "21.0.13.1" 2026-11-17\n',
                )
            if command[-3:] == ["compose", "version", "--short"]:
                return subprocess.CompletedProcess(command, 0, "2.39.0-desktop.1\n", "")
            self.assertIn(name, outputs)
            return subprocess.CompletedProcess(command, 0, outputs[name], "")

        with patch.dict(os.environ, {"JAVA_HOME": ""}), patch.object(
            dev.subprocess, "run", side_effect=launch,
        ):
            rows = dev.collect(self.root)
        self.assertEqual("WARN" if os.name == "nt" else "PASS", dev.summary(rows))
        versions = {row.tool: row.actual for row in rows}
        self.assertEqual("21.0.13.1", versions["java (PATH)"])
        self.assertEqual("2.52.0.windows.1", versions["Git"])
        self.assertEqual("2.39.0-desktop.1", versions["Docker Compose"])

    def test_java_home_checked_separately_from_path(self) -> None:
        home = self.root / "jdk"

        def mismatch(root: Path, command: list[str], pattern: str) -> dev.Probe:
            if command[0].startswith(str(home)):
                return dev.Probe("17.0.1", "")
            return self.fixture_probe(root, command, pattern)

        with patch.dict(os.environ, {"JAVA_HOME": str(home)}), patch.object(
            dev, "probe", side_effect=mismatch,
        ):
            rows = dev.collect(self.root)
        status = {row.tool: row.status for row in rows}
        self.assertEqual("PASS", status["java (PATH)"])
        self.assertEqual("FAIL", status["java (JAVA_HOME)"])
        self.assertEqual("FAIL", status["javac (JAVA_HOME)"])

    def test_missing_docker_does_not_hide_other_tools(self) -> None:
        def missing(root: Path, command: list[str], pattern: str) -> dev.Probe:
            if command[0] == "docker":
                return dev.Probe(None, "command not found")
            return self.fixture_probe(root, command, pattern)

        with patch.dict(os.environ, {"JAVA_HOME": ""}), patch.object(
            dev, "probe", side_effect=missing,
        ):
            rows = dev.collect(self.root)
        status = {row.tool: row.status for row in rows}
        self.assertEqual("FAIL", status["Docker CLI"])
        self.assertEqual("FAIL", status["Docker Compose"])
        self.assertEqual("PASS", status["Git"])

    def test_json_and_exit_codes(self) -> None:
        for status, strict, expected in (
            ("PASS", False, 0), ("INFO", False, 0), ("WARN", False, 0),
            ("WARN", True, 1), ("FAIL", False, 1),
        ):
            args = ["check-environment.py", "--json"] + (["--strict"] if strict else [])
            output = io.StringIO()
            with patch.object(dev, "collect", return_value=[dev.Row("tool", status, "-", "-")]):
                with patch.object(sys, "argv", args), redirect_stdout(output):
                    self.assertEqual(expected, dev.main())
            report = json.loads(output.getvalue())
            self.assertEqual("PASS" if status == "INFO" else status, report["status"])


if __name__ == "__main__":
    unittest.main()
