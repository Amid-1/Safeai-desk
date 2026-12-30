"""Static projection of the lab's dynamic triggers for IDE resolution."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
DDL = ROOT / 'attestation-service/sql/message-permit-lab/0001__isolated_message_journal.sql'
MODEL = ROOT / 'tools/ide/message-permit-lab-triggers.sql'
HEADER = """-- Standalone PostgreSQL IDE model only. Never execute or deploy.
-- Tables mirror the lab. Routine signatures have throwing stubs, no privileges.
CREATE SCHEMA message_permit_lab;

"""


def definitions(source: str) -> str:
    schema = 'CREATE SCHEMA message_permit_lab AUTHORIZATION safeai_message_lab_owner;'
    if source.splitlines().count(schema) != 1:
        raise ValueError('Unexpected schema declaration')
    tables = re.findall(r'(?ms)^CREATE TABLE message_permit_lab\.[a-z_]+ \(\n.*?^\);$', source)
    routines = re.findall(
        r'(?m)^(CREATE FUNCTION message_permit_lab\.([a-z_]+)\([^\n]*\)\n'
        r'RETURNS (?:trigger|void|boolean)) LANGUAGE plpgsql ', source)
    if len(tables) != 5 or len(routines) != 9 or len({name for _, name in routines}) != 9:
        raise ValueError('Unexpected table or routine inventory')
    stubs = []
    for signature, _ in routines:
        # Keep named arguments for IDE completion. PERFORM discards its result.
        params = signature.partition('(')[2].partition(')')[0]
        names = []
        for param in params.split(',') if params else ():
            match = re.fullmatch(r'(p_[a-z_]+) (?:name|boolean|uuid(?:\[\])?|text|timestamptz)', param.strip())
            if match is None:
                raise ValueError('Unexpected lab argument declaration')
            names.append(match[1])
        discard = '    PERFORM ' + ', '.join(names) + ';\n' if names else ''
        stubs.append(signature + " LANGUAGE plpgsql AS $$\nBEGIN\n" + discard
                     + "    RAISE EXCEPTION 'IDE model only';\nEND;\n$$;")
    return HEADER + '\n\n'.join(tables + stubs) + '\n\n'


def projection(source: str) -> str:
    blocks = re.findall(r'(?ms)^DO \$triggers\$\n(.*?^END) \$triggers\$;', source)
    if len(blocks) != 1:
        raise ValueError('Expected one trigger loop')
    loop = re.fullmatch(
        r"DECLARE t text; BEGIN FOREACH t IN ARRAY ARRAY\[('[a-z_]+'(?:,'[a-z_]+')*)] LOOP "
        r"EXECUTE format\('(CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE "
        r"ON message_permit_lab\.%I FOR EACH STATEMENT EXECUTE FUNCTION "
        r"message_permit_lab\.reject_change\(\))',t\); "
        r"EXECUTE format\('(ALTER TABLE message_permit_lab\.%I ENABLE ALWAYS TRIGGER immutable)',t\); "
        r"END LOOP; END", ' '.join(blocks[0].split()))
    if loop is None:
        raise ValueError('Unexpected trigger template')
    tables = re.findall(r"'([a-z_]+)'", loop[1])
    declared = re.findall(r'(?m)^CREATE TABLE message_permit_lab\.([a-z_]+) \(', source)
    if tables != declared or len(set(tables)) != 5:
        raise ValueError('Unexpected lab tables')
    triggers = ''.join(stmt.replace('%I', table) + ';\n'
                       for table in tables for stmt in loop.group(2, 3))
    return definitions(source) + triggers


class MessagePermitLabIdeTests(unittest.TestCase):
    def test_exact_dynamic_triggers(self):
        self.assertEqual(projection(DDL.read_text(encoding='utf-8')), MODEL.read_text(encoding='utf-8'))

    def test_trigger_drift_rejected(self):
        source = DDL.read_text(encoding='utf-8')
        for old, new in (('ENABLE ALWAYS TRIGGER', 'ENABLE TRIGGER'),
                         ('FOR EACH STATEMENT', 'FOR EACH ROW'), ("'used_refs',", '')):
            with self.subTest(old=old), self.assertRaises(ValueError):
                projection(source.replace(old, new))

    def test_self_contained_model(self):
        model = MODEL.read_text(encoding='utf-8')
        self.assertEqual(1, model.count('CREATE SCHEMA message_permit_lab;'))
        self.assertEqual(5, model.count('CREATE TABLE message_permit_lab.'))
        self.assertEqual(9, model.count("RAISE EXCEPTION 'IDE model only'"))
        self.assertLess(model.index('FUNCTION message_permit_lab.reject_change()'),
                        model.index('CREATE TRIGGER immutable'))
        for term in ('SECURITY DEFINER', 'GRANT ', 'CREATE ROLE', 'SET ROLE', 'EXECUTE format'):
            self.assertNotIn(term, model)

    def test_column_and_routine_drift(self):
        source = DDL.read_text(encoding='utf-8')
        model = MODEL.read_text(encoding='utf-8')
        for old, new in (('refs uuid[]', 'refs text[]'), ('p_frame text', 'p_frame uuid')):
            with self.subTest(old=old):
                self.assertNotEqual(model, projection(source.replace(old, new, 1)))

    def test_stub_parameters_are_used_and_failure_is_unconditional(self):
        model = MODEL.read_text(encoding='utf-8')
        stubs = re.findall(r'(?ms)^CREATE FUNCTION message_permit_lab\.\w+\((.*?)\)\n'
                           r'RETURNS [a-z]+ LANGUAGE plpgsql AS \$\$\nBEGIN\n(.*?)^END;\n\$\$;', model)
        self.assertEqual(9, len(stubs))
        total = 0
        for params, body in stubs:
            names = re.findall(r'\bp_[a-z_]+\b', params)
            total += len(names)
            lines = ['PERFORM ' + ', '.join(names) + ';'] if names else []
            lines.append("RAISE EXCEPTION 'IDE model only';")
            self.assertEqual(lines, [line.strip() for line in body.splitlines()])
        self.assertEqual(25, total)
