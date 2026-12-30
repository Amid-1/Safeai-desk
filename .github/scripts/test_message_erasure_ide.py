"""Offline R3b IDE-model regressions; no database, Docker or secrets."""
from pathlib import Path
import re
import runpy
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
CHECK = ROOT / "tools/ide/check-message-erasure-r3b.py"
MODEL = ROOT / "tools/ide/message-erasure-r3b.sql"
gate = runpy.run_path(str(CHECK))
V112 = ROOT / gate["V112"]
V113 = ROOT / gate["V113"]
ACL = ROOT / gate["ACL"]


class MessageErasureIdeTests(unittest.TestCase):
    def setUp(self):
        self.v112 = V112.read_text(encoding="utf-8")
        self.v113 = V113.read_text(encoding="utf-8")
        self.acl = ACL.read_text(encoding="utf-8")
        self.model = MODEL.read_text(encoding="utf-8")

    def test_exact_model_matches_both_migrations_and_runtime_reference(self):
        gate["verify"](ROOT)
        self.assertEqual(self.model, gate["render"](self.v112, self.v113, self.acl))
        self.assertEqual(2, self.model.count("CREATE TABLE pg_temp."))
        self.assertNotIn("CREATE TABLE public.", self.model)
        self.assertNotIn("REFERENCES public.", self.model)
        self.assertNotIn("CREATE TYPE", self.model)
        self.assertNotIn("ALTER TABLE", self.model)
        self.assertEqual(2, self.model.count("REFERENCES pg_temp.message_admission_r3b"))
        self.assertIn("request_id uuid NOT NULL UNIQUE", self.model)
        self.assertIn("permit_digest bytea NOT NULL UNIQUE", self.model)

    def test_v112_type_or_default_drift_rejected(self):
        for old, new in (("chat_version bigint", "chat_version integer"),
                         ("DEFAULT false", "DEFAULT true"),
                         ("recorded_at timestamptz NOT NULL", "recorded_at timestamptz")):
            with self.subTest(field=old):
                self.assertIn(old, self.v112)
                with self.assertRaisesRegex(ValueError, "migration and PostgreSQL reference differ"):
                    gate["render"](self.v112.replace(old, new, 1), self.v113, self.acl)

    def test_v113_changed_signed_constraint_rejected(self):
        for old, new in (("ADD COLUMN permit_digest bytea NOT NULL UNIQUE",
                          "ADD COLUMN permit_digest bytea NOT NULL"),
                         ("AND trust_revision>0", "AND trust_revision>=0"),
                         ("ON UPDATE RESTRICT ON DELETE RESTRICT",
                          "ON UPDATE CASCADE ON DELETE RESTRICT")):
            with self.subTest(field=old):
                self.assertIn(old, self.v113)
                with self.assertRaises(ValueError):
                    gate["render"](self.v112, self.v113.replace(old, new, 1), self.acl)

    def test_runtime_reference_drift_rejected(self):
        old = "ADD COLUMN request_id uuid NOT NULL UNIQUE"
        self.assertIn(old, self.acl)
        with self.assertRaisesRegex(ValueError, "runtime ACL shape113 differ"):
            gate["render"](self.v112, self.v113, self.acl.replace(old, old.replace(" UNIQUE", ""), 1))

    def test_missing_duplicate_or_unsupported_definition_rejected(self):
        # These are text anchors and intentionally invalid mutations, not SQL to execute.
        alter_table = " ".join(("ALTER", "TABLE"))
        admission = f"{alter_table} public.message_admission_r3b"
        duplicate = "\n".join(("", admission, "    ADD COLUMN fake uuid;", ""))
        for changed in (
            self.v113.replace(admission, f"{alter_table} public.other", 1),
            self.v113 + duplicate,
            self.v113.replace("ADD COLUMN deployment_id uuid NOT NULL",
                              "DROP COLUMN deployment_id", 1),
        ):
            with self.assertRaises(ValueError):
                gate["render"](self.v112, changed, self.acl)

    def test_model_mutations_rejected_without_writing(self):
        unexpected = " ".join(("CREATE", "TABLE", "public.unexpected", "(id int);"))
        for candidate in (
            self.model.replace("permit_signature bytea NOT NULL", "permit_signature bytea", 1),
            self.model.replace("request_id uuid NOT NULL UNIQUE", "request_id uuid NOT NULL", 1),
            self.model.replace("DEFAULT false", "DEFAULT true", 1),
            self.model.replace("REFERENCES pg_temp.", "REFERENCES public.", 1),
            "\n".join((self.model, unexpected, "")),
        ):
            with self.subTest(candidate_length=len(candidate)), tempfile.TemporaryDirectory() as name:
                root = Path(name)
                for source in (V112, V113, ACL, MODEL):
                    target = root / source.relative_to(ROOT)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(source.read_bytes())
                model = root / MODEL.relative_to(ROOT)
                model.write_text(candidate, encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "IDE overlay differs"):
                    gate["verify"](root)
                self.assertEqual(candidate, model.read_text(encoding="utf-8"))

    def test_cli_is_read_only_and_print_is_deterministic(self):
        before = MODEL.read_bytes()
        for args in ([], ["--print"]):
            result = subprocess.run([sys.executable, "-B", str(CHECK), *args],
                                    cwd=ROOT, capture_output=True, text=True, timeout=10)
            self.assertEqual(0, result.returncode, result.stderr)
            if args:
                self.assertEqual(self.model, result.stdout)
            else:
                self.assertIn("PASS: R3b IDE overlay", result.stdout)
            self.assertEqual(before, MODEL.read_bytes())


class MessageWorkerIdeTests(unittest.TestCase):
    """The worker SQL inherits Backend V113 and only needs the earlier lab objects."""

    LAB = ROOT / "backend/src/test/resources/erasure-pending"
    OVERLAY = ROOT / "tools/ide/message-worker-prerequisites.sql"
    TABLES = ("cases", "grants", "decisions", "revocations")

    def test_worker_overlay_has_only_exact_review_tables_and_throwing_stub(self):
        source = (self.LAB / "message-review-source.sql").read_text(encoding="utf-8")
        worker = (self.LAB / "message-worker.sql").read_text(encoding="utf-8")
        model = self.OVERLAY.read_text(encoding="utf-8")
        tables = re.findall(r"(?ms)^CREATE TABLE public\.message_review_[a-z_]+_lab \(\n[^;]+^\);$", source)
        self.assertEqual(len(self.TABLES), len(tables))
        for name, table in zip(self.TABLES, tables, strict=True):
            self.assertIn(f"public.message_review_{name}_lab (", table.splitlines()[0])
        signatures = re.findall(r"(?im)^[ \t]*CREATE (?:OR REPLACE )?FUNCTION "
                                r"public\.apply_message_r3b\([^\n]*", worker)
        stub = """CREATE FUNCTION public.apply_message_r3b(op uuid) RETURNS boolean
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM op;
    RAISE EXCEPTION 'IDE model only';
END;
$$;
"""
        self.assertEqual([stub.splitlines()[0]], signatures)
        # Compare the entire SQL payload, including constraints. No grants or executable worker.
        self.assertEqual("\n\n".join([*tables, stub]), re.sub(r"\A(?:--[^\n]*\n)+\n", "", model))

    def test_worker_join_and_apply_resolve_against_overlay(self):
        model = self.OVERLAY.read_text(encoding="utf-8")
        sql = (self.LAB / "message-unified-worker.sql").read_text(encoding="utf-8")
        self.assertEqual(set(self.TABLES), set(re.findall(r"public\.message_review_([a-z_]+)_lab\b", sql)))
        self.assertRegex(sql, r"public\.message_review_cases_lab c\s+JOIN "
                              r"public\.message_review_grants_lab g USING\(operation_id\)")
        self.assertIn("public.apply_message_r3b(actual.operation_id)", sql)
        for table, fields in (("cases", ("operation_id uuid", "permit_id uuid", "message_id uuid", "request_id uuid")),
                              ("grants", ("operation_id uuid", "approver_id uuid", "expires_at timestamptz")),
                              ("revocations", ("operation_id uuid",))):
            body = model.split(f"public.message_review_{table}_lab (\n", 1)[1].split("\n);", 1)[0]
            for field in fields:
                with self.subTest(table=table, field=field):
                    self.assertRegex(body, rf"(?:^|,)\s*{field}\b")


if __name__ == "__main__":
    unittest.main()
