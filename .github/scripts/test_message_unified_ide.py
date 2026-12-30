"""Offline JDBC projection checks. No connection to either disposable database."""
from pathlib import Path
import re
import runpy
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
CHECK = ROOT / "tools/ide/check-message-unified-lab.py"
GATE = runpy.run_path(str(CHECK))
MODEL = ROOT / GATE["MODEL"]
LAB = ROOT / GATE["LAB"]
MIGRATIONS = ROOT / "backend/src/main/resources/db/migration"


class MessageUnifiedIdeTests(unittest.TestCase):
    def test_exact_model_and_read_only_cli(self):
        before = MODEL.read_bytes()
        GATE["verify"](ROOT)
        rendered = subprocess.run([sys.executable, "-B", str(CHECK), "--print"],
                                  check=True, capture_output=True, text=True, timeout=10)
        self.assertEqual(MODEL.read_text(encoding="utf-8"), rendered.stdout)
        self.assertEqual(before, MODEL.read_bytes())

    def test_only_interfaces_with_throwing_stubs(self):
        model = MODEL.read_text(encoding="utf-8")
        self.assertEqual(4, len(re.findall(r"(?m)^CREATE TABLE public\.", model)))
        self.assertEqual(2, model.count("REFERENCES public.message_admission_r3b"))
        self.assertIn("p_expected public.message_admission_r3b", model)
        self.assertIn("valid_until timestamptz", model)
        for word in ("pg_temp.", "SECURITY DEFINER", "GRANT ", "REVOKE ", "CREATE ROLE", "SET ROLE"):
            self.assertNotIn(word, model)
        functions = list(re.finditer(
            r"(?ms)^CREATE FUNCTION ([a-z_.]+)\((.*?)\)\nRETURNS (.*?)\s+LANGUAGE plpgsql AS \$\$\n"
            r"BEGIN\n(.*?)^END;\n\$\$;", model))
        self.assertEqual(4, len(functions))
        widths = {"step_up_lab.read_message_pair": 21, "public.observe_message_resource_lab": 22,
                  "public.observe_message_review_lab": 30, "public.message_candidate_lab": 0}
        self.assertEqual(set(widths), {match.group(1) for match in functions})
        for match in functions:
            name, params, result, body = match.group(1, 2, 3, 4)
            with self.subTest(name=name):
                args: list[str] = [param.split()[0] for param in params.split(",")]
                self.assertEqual(["PERFORM " + ", ".join(args) + ";", "RAISE EXCEPTION 'IDE model only';"],
                                 [line.strip() for line in body.splitlines()])
                if widths[name]:
                    self.assertTrue(result.startswith("TABLE(") and result.endswith(")"))
                    columns = [field.split()[0] for field in result[6:-1].split(",")]
                    self.assertEqual(widths[name], len(columns))
                    self.assertEqual(len(columns), len(set(columns)))
                else:
                    self.assertEqual("boolean", result)

    def test_reader_projections_match_returned_columns(self):
        main = ROOT / "backend/src/main/java/ru/safeai/gateway/erasure"
        model = MODEL.read_text(encoding="utf-8")
        for reader, function in (("MessageReviewReader", "public.observe_message_review_lab"),
                                 ("MessageExecutionResourceReader", "public.observe_message_resource_lab")):
            with self.subTest(reader=reader):
                java = (main / f"{reader}.java").read_text(encoding="utf-8")
                escaped = re.escape(function)
                select, = re.finditer(rf"SELECT\s+([a-z_,\s]+?)\s+FROM {escaped}\(", java)
                returns, = re.finditer(rf"{escaped}\([^)]*\)\s+RETURNS TABLE\(([^)]+)\)", model)
                fields = select.group(1)
                result = returns.group(1)
                self.assertEqual([field.split()[0] for field in result.split(",")],
                                 [field.strip() for field in fields.split(",")])
        identity = (main / "MessageIdentityAuthority.java").read_text(encoding="utf-8")
        self.assertIn("step_up_lab.read_message_pair(?,?) WHERE valid_until>=?", identity)
        self.assertIn("valid_until timestamptz", model)

    def test_worker_join_and_lock_columns_match_migrations(self):
        model = MODEL.read_text(encoding="utf-8")
        base = (MIGRATIONS / "V1__init_schema.sql").read_text(encoding="utf-8")
        tenant = (MIGRATIONS / "V3__denormalize_chat_organization.sql").read_text(encoding="utf-8")
        holds = (MIGRATIONS / "V86__chat_archive_restore_erasure.sql").read_text(encoding="utf-8")
        messages, = re.findall(r"(?ms)^create table chat_messages \(\n(.*?)^\);", base)
        for field in ("id uuid", "session_id uuid", "content text"):
            self.assertRegex(messages, rf"(?m)^\s+{field}\b")
        self.assertRegex(tenant, r"(?m)^alter table chat_messages\s+add column organization_id uuid;")
        self.assertRegex(holds, r"(?m)^CREATE TABLE public\.chat_retention_holds_v86\s+\(\s+id\s+uuid\b")
        self.assertRegex(model, r"public\.chat_messages \(\s+id uuid,\s+session_id uuid,"
                                r"\s+content text,\s+organization_id uuid\s+\);")
        self.assertRegex(model, r"public\.chat_retention_holds_v86 \(\s+id uuid\s+\);")

    def test_changed_argument_or_return_column_and_ambiguous_source(self):
        model = MODEL.read_text(encoding="utf-8")
        for name, old, new in (
                ("step_up_lab.read_message_pair", "valid_until timestamptz", "valid_until bigint"),
                ("public.observe_message_resource_lab", "p_scope text", "p_scope uuid"),
                ("public.observe_message_review_lab", "approver_id uuid", "approver_id text"),
                ("public.message_candidate_lab", "p_apply boolean", "p_apply text")):
            source = (LAB / GATE["ROUTINES"][name]).read_text(encoding="utf-8")
            stub = GATE["stub"]
            with self.subTest(name=name):
                self.assertIn(stub(source, name), model)
                self.assertNotIn(stub(source.replace(old, new), name), model)
                for invalid in ("", source + "\n" + source, source.replace(old, "malformed")):
                    with self.assertRaises(ValueError):
                        stub(invalid, name)


if __name__ == "__main__":
    unittest.main()
