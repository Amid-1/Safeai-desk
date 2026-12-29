"""Offline byte/structure regressions; real PostgreSQL acceptance is separate."""
import hashlib
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS = ROOT / 'backend/src/main/resources/db/migration'
V112 = MIGRATIONS / 'V112__message_erasure_journal.sql'
V113 = MIGRATIONS / 'V113__message_erasure_signed_admission.sql'
ACL = ROOT / 'backend/src/main/resources/db/acl/runtime-v90.sql'
REVIEWED = ACL.with_name('reviewed-migrations.sha256')

# Incomplete SQL search anchors are plain text, not executable statements.
ALTER_TABLE = ' '.join(('ALTER', 'TABLE'))
ALTER_ADMISSION_PUBLIC = f'{ALTER_TABLE} public.message_admission_r3b'
ALTER_ADMISSION_TEMP = f'{ALTER_TABLE} pg_temp.message_admission_r3b'


def block(source: str, tag: str) -> str:
    start = f'DO ${tag}$'
    end = f'${tag}$;'
    if source.count(start) != 1 or source.count(end) != 1:
        raise AssertionError(f'Unexpected block {tag}')
    return source[source.index(start):source.index(end) + len(end)]


def compact(sql: str) -> str:
    return ' '.join(re.sub(r'(?m)^\s*--[^\n]*$', '', sql).split())


class SignedMessageSchemaTests(unittest.TestCase):
    def setUp(self):
        self.migration = V113.read_text(encoding='utf-8')
        self.acl = ACL.read_text(encoding='utf-8')

    def test_published_v112_exact_bytes_and_v113_transaction(self):
        self.assertEqual('e1f5ca4c1d6645c6666cfa14b178b6e4ccc5a0706a0837bda34c75e822df89cd',
                         hashlib.sha256(V112.read_bytes()).hexdigest())
        conf = Path(str(V113) + '.conf')
        self.assertEqual('executeInTransaction=true\n', conf.read_text(encoding='utf-8'))
        reviewed = REVIEWED.read_text(encoding='utf-8').splitlines()
        for path in (V112, V113, conf):
            exact = hashlib.sha256(path.read_bytes()).hexdigest() + '  ' + path.name
            self.assertEqual(1, reviewed.count(exact))

    def test_premigration_lock_and_nonempty_rejection_precede_alter(self):
        s = self.migration
        self.assertLess(s.index('LOCK TABLE public.message_admission_r3b'),
                        s.index('V113 refuses existing unsigned'))
        self.assertLess(s.index('V113 refuses existing unsigned'),
                        s.index(ALTER_ADMISSION_PUBLIC))
        self.assertIn('checksum=-944589346', block(s, 'preflight113'))
        self.assertIn('roleid=current_user::regrole OR member=current_user::regrole',
                      block(s, 'preflight113'))
        for term in ('rolsuper', 'rolbypassrls', 'rolcreaterole', 'rolcreatedb', 'rolreplication', 'rolinherit'):
            self.assertIn(term, block(s, 'preflight113'))

    def test_runtime_shape_and_acl_use_exact_same_reference(self):
        for tag in ('v113_acl', 'shape113'):
            self.assertEqual(block(self.migration, tag), block(self.acl, tag))
        s = self.migration
        actual = s[s.index(ALTER_ADMISSION_PUBLIC):s.index('CREATE FUNCTION public.reject_message_insert_r3b')]
        ref = block(s, 'shape113')
        reference = ref[ref.index(ALTER_ADMISSION_TEMP):ref.index('WITH relations AS')]
        self.assertEqual(compact(actual.replace('public.', 'pg_temp.')), compact(reference))
        self.assertIn('EXCEPT ALL', ref)
        self.assertNotIn('LIKE public.', ref)

    def test_fresh_snapshot_and_sealed_runtime_lock(self):
        preflight = block(self.migration, 'preflight113')
        runtime = block(self.acl, 'v113_acl')
        for guard in (preflight, runtime):
            self.assertIn("current_setting('transaction_isolation') <> 'read committed'", guard)
        self.assertLess(runtime.index('IN SHARE MODE'), runtime.index('V113 sealed tables must remain empty'))
        self.assertLess(self.migration.index('IN ACCESS EXCLUSIVE MODE'),
                        self.migration.index("DO $empty113$"))

    def test_external_fk_and_forced_rls_are_rejected(self):
        for tag in ('v112_acl', 'v113_acl'):
            guard = block(self.migration, tag)
            self.assertIn('NOT relforcerowsecurity', guard)
            self.assertIn("confrelid=t AND contype='f'", guard)
            self.assertIn("conrelid NOT IN ('public.message_admission_r3b'::regclass,", guard)
        shape = block(self.migration, 'shape113')
        self.assertIn("'external_fk'", shape)
        self.assertIn('source.oid=c.conrelid AND source.side=r.side', shape)

    def test_ide_suppression_is_local_and_no_fabricated_defaults(self):
        self.assertEqual(4, self.migration.count('-- noinspection SqlAddNotNullColumn'))
        self.assertEqual(2, self.acl.count('-- noinspection SqlAddNotNullColumn'))
        for source in (self.migration, self.acl):
            marked = re.findall(r'(?m)^\s*-- noinspection SqlAddNotNullColumn\n\s*ALTER TABLE (\S+)', source)
            self.assertEqual(source.count('-- noinspection SqlAddNotNullColumn'), len(marked))
            self.assertTrue(all(name in ('public.message_admission_r3b', 'public.message_journal_r3b',
                                         'pg_temp.message_admission_r3b', 'pg_temp.message_journal_r3b')
                                for name in marked))
            for statement in re.findall(r'ALTER TABLE (?:public|pg_temp)\.message_\w+_r3b\s+ADD COLUMN[^;]+;', source):
                self.assertNotRegex(statement, r'(?i)\bDEFAULT\b')
                for column in re.findall(r'ADD COLUMN[^,;]+', statement):
                    self.assertIn(' NOT NULL', column)

    def test_signed_columns_and_journal_foreign_key(self):
        s = self.migration
        for column in ('deployment_id uuid', 'request_id uuid', 'case_id uuid', 'reviewer_id uuid',
                       'approver_id uuid', 'intake_digest bytea', 'manifest_digest bytea',
                       'evidence_digest bytea', 'trust_revision bigint', 'trust_digest bytea',
                       'signing_key_id text', 'permit_signature bytea', 'permit_digest bytea',
                       'identity_nonce uuid', 'manifest_nonce uuid', 'decision_nonce uuid', 'permit_nonce uuid'):
            self.assertIn('ADD COLUMN ' + column + ' NOT NULL', s)
        self.assertIn('CONSTRAINT journal_signed_admission_r3b FOREIGN KEY', s)
        self.assertEqual(6, s.count('(operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)'))
        self.assertIn('trust_revision>0', s)
        self.assertIn('octet_length(permit_signature)', s)
        self.assertIn('=ARRAY[32,32,32,32,32,64]', s)

    def test_sealed_insert_guards_and_no_v67_change(self):
        s = self.migration
        function = re.search(r'CREATE FUNCTION public.reject_message_insert_r3b\(\).*?AS \$\$(.*?)\$\$;',
                             s, re.S)
        self.assertIsNotNone(function)
        body = function[1]
        self.assertNotIn('RETURN', body)
        self.assertIn("MESSAGE_R3B_SEALED", body)
        self.assertIn(hashlib.sha256(body.encode()).hexdigest(), block(self.acl, 'v113_acl'))
        for table in ('admission', 'journal'):
            self.assertIn(f'CREATE TRIGGER sealed_message_{table}_r3b BEFORE INSERT ON public.message_{table}_r3b', s)
        self.assertNotIn('CREATE OR REPLACE FUNCTION public.guard_completed_chat_message_update_v67', s)
        self.assertNotIn('SECURITY DEFINER', s)
        self.assertIn("V113 sealed tables must remain empty", block(self.acl, 'v113_acl'))
        self.assertIn("'reject_message_insert_r3b'", block(self.acl, 'routines'))


if __name__ == '__main__':
    unittest.main()
