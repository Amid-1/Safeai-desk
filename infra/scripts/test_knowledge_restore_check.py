# SafeAI-Desk/infra/scripts/test_knowledge_restore_check.py
import hashlib
import json
import unittest
from uuid import UUID

from knowledge_restore_check import compare, load_receipts


class RestoreCheckTest(unittest.TestCase):
    def setUp(self):
        op, org, base, doc, actor, parent = [str(UUID(int=n)) for n in range(1, 7)]
        self.doc = dict(schemaVersion=1, operationId=op, organizationId=org, knowledgeBaseId=base,
                        documentId=doc, eventType="DOCUMENT_ERASURE_COMMITTED")
        self.base = dict(schemaVersion=1, operationId=parent, organizationId=org, knowledgeBaseId=base,
                         requestedByUserId=actor, expectedVersion=7, eventType="KNOWLEDGE_BASE_ERASURE_COMMITTED")
        self.rows = [["DOCUMENT", op, org, base, doc, actor, 0, True],
                     ["BASE", parent, org, base, None, actor, 7, True]]

    @staticmethod
    def load(*events):
        raw = b"\n".join(json.dumps(event).encode() for event in events)
        return load_receipts(raw, hashlib.sha256(raw).hexdigest())

    def test_exact_unordered(self):
        compare(self.load(self.doc, self.base), map(json.dumps, reversed(self.rows)))

    def test_old_dump_or_duplicate(self):
        for rows in [[], self.rows[:1], self.rows * 2]:
            with self.assertRaises(ValueError):
                compare(self.load(self.doc, self.base), map(json.dumps, rows))

    def test_tenant_target_version_or_restore_failure(self):
        for index, col in [(0, 2), (0, 3), (0, 4), (1, 5), (1, 6), (0, 7), (1, 7)]:
            rows = [r.copy() for r in self.rows]
            rows[index][col] = False if col == 7 else 42
            with self.assertRaises(ValueError):
                compare(self.load(self.doc, self.base), map(json.dumps, rows))

    def test_untrusted_or_uncommitted_evidence(self):
        with self.assertRaises(ValueError):
            load_receipts(b"{}", "0" * 64)
        with self.assertRaises(ValueError):
            self.load()
        with self.assertRaises(ValueError):
            self.load(self.doc, self.doc)
        with self.assertRaises(KeyError):
            self.load(dict(self.doc, eventType="DOCUMENT_ERASURE_INTENT"))
        with self.assertRaises(ValueError):
            self.load(dict(self.base, expectedVersion=True))
