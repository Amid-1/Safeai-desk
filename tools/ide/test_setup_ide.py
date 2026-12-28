"""Offline regression tests for the IDE helper; no migrations or project imports."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import setup_ide as ide


def test_standard_library() -> None:
    ide.check_standard_library()


class IdeSetupTests(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.model = (ide.ROOT / ide.MODEL).read_text(encoding="utf-8")

    def write(self, relative: str | Path, content: str) -> Path:
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        return path

    def git(self, *args: str) -> bytes:
        return subprocess.check_output(["git", "-C", str(self.root), *args], stderr=subprocess.PIPE)

    def test_exact_history_and_whitespace(self) -> None:
        dump = "-- pg_dump header\n" + self.model.replace("    ", "  ")
        ide.verify_history_dump(self.model, dump)
        self.assertIn("success boolean NOT NULL", ide.history_definition(self.model))

    def test_changed_history_rejected(self) -> None:
        with self.assertRaisesRegex(ValueError, "differs"):
            altered = self.model.replace("checksum integer", "checksum bigint")
            ide.verify_history_dump(self.model, altered)

    def test_missing_and_duplicate_definitions_rejected(self) -> None:
        for bad in ("", self.model + "\n" + self.model, self.model.replace(
                "CREATE SCHEMA attestation_history;", "")):
            with self.subTest(bad=bad[:30]), self.assertRaises(ValueError):
                ide.verify_history_dump(self.model, bad)

    def fixture_sources(self) -> None:
        self.write("attestation-service/pom.xml", "<project/>")
        self.write(
            ide.MIGRATIONS / "V8__committed_mfa_event_reader.sql",
            "-- fixture; never executed\n",
        )
        self.write(ide.MODEL, self.model)
        for script in ide.SCRIPTS:
            self.write(script, 'raise RuntimeError("Must not execute project code")\n')

    def test_compile_only_does_not_execute_or_write(self) -> None:
        self.fixture_sources()
        before = {
            p.relative_to(self.root): p.read_bytes()
            for p in self.root.rglob("*") if p.is_file()
        }
        self.assertEqual(self.model, ide.check_sources(self.root))
        after = {
            p.relative_to(self.root): p.read_bytes()
            for p in self.root.rglob("*") if p.is_file()
        }
        self.assertEqual(before, after)

    def test_invalid_python_rejected(self) -> None:
        self.fixture_sources()
        self.write(ide.SCRIPTS[0], "def broken(\n")
        with self.assertRaises(SyntaxError):
            ide.check_sources(self.root)

    def test_missing_v8_rejected(self) -> None:
        self.fixture_sources()
        (self.root / ide.MIGRATIONS / "V8__committed_mfa_event_reader.sql").unlink()
        with self.assertRaisesRegex(ValueError, "V8"):
            ide.check_sources(self.root)

    def test_java_21_and_javac_21_required(self) -> None:
        suffix = ".exe" if os.name == "nt" else ""
        for name in ("java", "javac"):
            self.write("bin/" + name + suffix, "")
        good = subprocess.CompletedProcess([], 0, "", 'openjdk version "21.0.11"\n')
        compiler = subprocess.CompletedProcess([], 0, "javac 21.0.11\n", "")
        old_compiler = subprocess.CompletedProcess([], 0, "javac 17.0.1\n", "")
        with patch.dict(os.environ, {"JAVA_HOME": str(self.root)}):
            with patch.object(ide.subprocess, "run", side_effect=[good, compiler]):
                ide.check_java()
            with patch.object(ide.subprocess, "run", side_effect=[good, old_compiler]):
                with self.assertRaises(ValueError):
                    ide.check_java()
            (self.root / "bin" / ("javac" + suffix)).unlink()
            with patch.object(ide.subprocess, "run", return_value=good):
                with self.assertRaisesRegex(ValueError, "javac missing"):
                    ide.check_java()

    def test_path_lookup_passes_text_command(self) -> None:
        tool = "java.exe" if os.name == "nt" else "java"
        path = self.write("bin/" + tool, "")
        with patch.object(ide.shutil, "which", return_value=str(path)) as which:
            self.assertEqual(str(path), ide.resolve_java_tool("java", None))
            which.assert_called_once_with(tool)

    def test_path_lookup_rejects_nontext_or_missing(self) -> None:
        for location in (None, b"java", Path("java"), str(self.root / "missing")):
            with self.subTest(location=location):
                with patch.object(ide.shutil, "which", return_value=location):
                    with self.assertRaisesRegex(ValueError, "java missing"):
                        ide.resolve_java_tool("java", None)

    def test_invalid_java_home_does_not_fall_back_to_path(self) -> None:
        with patch.object(ide.shutil, "which") as which:
            with self.assertRaisesRegex(ValueError, "java missing"):
                ide.resolve_java_tool("java", str(self.root))
            which.assert_not_called()

    def test_create_ignored_environment_without_pip(self) -> None:
        self.git("init", "-q")
        self.write(".gitignore", ".venv/\n")
        interpreter = ide.create_venv(self.root)
        self.assertTrue(interpreter.is_file())
        subprocess.run([str(interpreter), "-B", "-c",
                        "import sys; assert sys.prefix != sys.base_prefix"],
                       check=True, timeout=15)
        self.assertIn(b"?? .gitignore", self.git("status", "--short", "--untracked-files=all"))
        self.assertNotIn(b".venv", self.git("status", "--short", "--untracked-files=all"))
        old_config = (self.root / ".venv/pyvenv.cfg").read_bytes()
        with self.assertRaisesRegex(ValueError, "already exists"):
            ide.create_venv(self.root)
        self.assertEqual(old_config, (self.root / ".venv/pyvenv.cfg").read_bytes())

    def test_venv_unignored_rejected(self) -> None:
        self.git("init", "-q")
        # Make test independent of user/global Git ignore rules.
        self.write(".gitignore", "!.venv/\n")
        with self.assertRaisesRegex(ValueError, "not ignored"):
            ide.create_venv(self.root)
        self.assertFalse((self.root / ".venv").exists())

    def test_venv_symlink_rejected(self) -> None:
        link = self.root / ".venv"
        try:
            link.symlink_to(self.root / "missing", target_is_directory=True)
        except OSError:
            self.skipTest("symlinks unavailable")
        with self.assertRaisesRegex(ValueError, "already exists"):
            ide.create_venv(self.root)
        self.assertTrue(link.is_symlink())


if __name__ == "__main__":
    unittest.main()
