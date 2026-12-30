# SafeAI-Desk/infra/scripts/knowledge_restore_check.py
"""Read-only comparison against an independently pinned JSONL export of committed WORM events."""
import argparse
import hashlib
import hmac
import json
import subprocess
from pathlib import Path
from uuid import UUID
from collections.abc import Iterable, Mapping

ReceiptBinding = list[str | int | None]

SQL = """
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL search_path=pg_catalog;
SET LOCAL statement_timeout='90s';
SET LOCAL lock_timeout='3s';
SET LOCAL row_security=off;
WITH ops AS (
    SELECT 'DOCUMENT' AS kind,id,organization_id,knowledge_base_id,document_id,
           requested_by_user_id,expected_version,state
    FROM public.knowledge_document_deletions_v78
    UNION ALL
    SELECT 'BASE',id,organization_id,knowledge_base_id,NULL,requested_by_user_id,expected_version,state
    FROM public.knowledge_base_deletions_v82
)
SELECT json_build_array(o.kind,o.id,o.organization_id,o.knowledge_base_id,o.document_id,
       o.requested_by_user_id,o.expected_version,
       o.state='DELETED' AND r.state='DELIVERED' AND r.delivered_at IS NOT NULL
       AND NOT EXISTS (SELECT FROM public.knowledge_bases WHERE o.kind='BASE' AND id=o.knowledge_base_id)
       AND NOT EXISTS (SELECT FROM public.knowledge_documents
                       WHERE id=o.document_id OR (o.kind='BASE' AND knowledge_base_id=o.knowledge_base_id))
       AND NOT EXISTS (SELECT FROM public.knowledge_document_versions
                       WHERE document_id=o.document_id OR (o.kind='BASE' AND knowledge_base_id=o.knowledge_base_id))
       AND NOT EXISTS (SELECT FROM public.knowledge_document_chunks
                       WHERE document_id=o.document_id OR (o.kind='BASE' AND knowledge_base_id=o.knowledge_base_id))
       AND NOT EXISTS (SELECT FROM public.knowledge_ingestion_jobs
                       WHERE document_id=o.document_id OR (o.kind='BASE' AND knowledge_base_id=o.knowledge_base_id))
       AND NOT EXISTS (SELECT FROM public.knowledge_document_erasure_objects_v81 WHERE operation_id=o.id)
       AND NOT EXISTS (SELECT FROM public.knowledge_retrieval_hits h
                       JOIN public.knowledge_chunk_identities_v80 c ON c.id=h.chunk_id
                       WHERE (c.document_id=o.document_id OR (o.kind='BASE' AND c.knowledge_base_id=o.knowledge_base_id))
                         AND h.document_name_snapshot IS DISTINCT FROM 'Удалённый документ'))
FROM ops o FULL JOIN public.knowledge_erasure_commit_outbox_v89 r
ON r.kind=o.kind AND r.operation_id=o.id AND r.organization_id=o.organization_id
AND r.knowledge_base_id=o.knowledge_base_id AND r.document_id IS NOT DISTINCT FROM o.document_id
AND r.requested_by_user_id=o.requested_by_user_id AND r.expected_version=o.expected_version;
ROLLBACK;
"""


def unique(items):
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("duplicate JSON field")
    return result


def identifier(value: object) -> str:
    if not isinstance(value, str) or not UUID(value).int or str(UUID(value)) != value:
        raise ValueError("invalid identifier")
    return value


def load_receipts(raw: bytes, pin: str) -> dict[str, ReceiptBinding]:
    if not hmac.compare_digest(hashlib.sha256(raw).hexdigest(), pin):
        raise ValueError("export digest mismatch")
    receipts: dict[str, ReceiptBinding] = {}
    for line in raw.decode("utf-8").splitlines():
        obj = json.loads(line, object_pairs_hook=unique)
        if type(obj["schemaVersion"]) is not int or obj["schemaVersion"] != 1:
            raise ValueError("unsupported schema")
        kind = {"DOCUMENT_ERASURE_COMMITTED": "DOCUMENT",
                "KNOWLEDGE_BASE_ERASURE_COMMITTED": "BASE"}[obj["eventType"]]
        op = identifier(obj["operationId"])
        if op in receipts:
            raise ValueError("duplicate operation")
        binding: ReceiptBinding = [kind, op, identifier(obj["organizationId"]), identifier(obj["knowledgeBaseId"])]
        fields = {"schemaVersion", "eventType", "operationId", "organizationId", "knowledgeBaseId"}
        if kind == "DOCUMENT":
            fields.add("documentId")
            binding.append(identifier(obj["documentId"]))
        else:
            fields.update(("requestedByUserId", "expectedVersion"))
            version = obj["expectedVersion"]
            if type(version) is not int or version < 0:
                raise ValueError("invalid version")
            binding.extend([None, identifier(obj["requestedByUserId"]), version])
        if set(obj) != fields:
            raise ValueError("unexpected receipt structure")
        receipts[op] = binding
    if not receipts:
        raise ValueError("empty evidence")
    return receipts


def compare(receipts: Mapping[str, ReceiptBinding], rows: Iterable[str]) -> None:
    outstanding = dict(receipts)
    for line in rows:
        row = json.loads(line)
        if not isinstance(row, list) or len(row) != 8 or row[-1] is not True:
            raise ValueError("unresolved operation, orphan receipt or restored content")
        binding = outstanding.pop(row[1], None)
        if not binding or row[:len(binding)] != binding:
            raise ValueError("operation binding mismatch")
    if outstanding:
        raise ValueError("missing operation in restored database")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path)
    parser.add_argument("--sha256", required=True)
    args = parser.parse_args()
    try:
        receipts = load_receipts(args.export.read_bytes(), args.sha256)
        result = subprocess.run(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1"], input=SQL,
                                text=True, capture_output=True, check=True, timeout=110)
        compare(receipts, result.stdout.splitlines())
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError) as error:
        raise SystemExit("HOLD — restore evidence rejected (" + type(error).__name__ + ")") from None
    print(f"Knowledge DB reconciliation PASS ({len(receipts)}). Storage verification still required.")


if __name__ == "__main__":
    main()
