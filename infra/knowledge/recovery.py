# SafeAI-Desk/infra/knowledge/recovery.py
"""Offline restore barrier. Never starts the API. Only a separate DBA can reset the latch."""
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

from permit import verify
# Resolve the same repository module in direct CLI invocation and IDE analysis.
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from infra.scripts.knowledge_restore_check import (
    SQL as SQL, compare as compare, identifier as identifier,
    load_receipts as load_receipts, unique as unique,
)

# IDE: RAG is a query fragment, not a standalone SQL statement.
# Resolve complete queries using the V116 recovery model (tools/ide/knowledge-v116.md).
# Strict quarantine. Do not silently treat retained chat answers as erased.
RAG = """
       AND NOT EXISTS (
          SELECT FROM public.knowledge_answer_passports ap
          LEFT JOIN public.knowledge_retrieval_runs rr ON rr.id=ap.retrieval_run_id
          WHERE ap.knowledge_base_id=o.knowledge_base_id AND
             (rr.id IS NULL OR rr.knowledge_base_id IS DISTINCT FROM ap.knowledge_base_id
              OR ap.organization_id IS DISTINCT FROM o.organization_id))
       AND NOT EXISTS (SELECT FROM public.knowledge_index_generations g
           WHERE (g.document_id=o.document_id OR (o.kind='BASE' AND g.knowledge_base_id=o.knowledge_base_id))
             AND (g.state IS DISTINCT FROM 'COLLECTED' OR g.collected_at IS NULL))
       AND NOT EXISTS (SELECT FROM public.knowledge_storage_upload_intents i
           WHERE (i.document_id=o.document_id OR (o.kind='BASE' AND i.knowledge_base_id=o.knowledge_base_id))
             AND i.state NOT IN ('LINKED','CLEANED'))
       AND NOT EXISTS (
          SELECT FROM public.knowledge_retrieval_runs rr
          LEFT JOIN public.knowledge_answer_passports ap ON ap.retrieval_run_id=rr.id
          LEFT JOIN public.chat_messages m ON m.id=ap.assistant_message_id
          LEFT JOIN public.knowledge_rag_context_receipts_v64 ctx ON ctx.retrieval_run_id=rr.id
          WHERE rr.knowledge_base_id=o.knowledge_base_id AND (
             rr.organization_id<>o.organization_id OR rr.query_text IS DISTINCT FROM '[REDACTED:SHA256_ONLY]'
             OR (ctx.retrieval_run_id IS NOT NULL AND
                (ctx.organization_id<>rr.organization_id OR ctx.knowledge_base_id<>rr.knowledge_base_id))
             OR (ap.id IS NOT NULL AND (
                 ap.organization_id<>rr.organization_id OR ap.knowledge_base_id<>rr.knowledge_base_id
                 OR ap.citation_count<>(SELECT count(*) FROM public.knowledge_answer_citations ac
                                         WHERE ac.answer_passport_id=ap.id)
                 OR (m.id IS NOT NULL AND (m.organization_id<>rr.organization_id OR m.session_id<>ap.chat_id
                       OR m.content IS DISTINCT FROM '[СОДЕРЖИМОЕ УДАЛЕНО]'))))))
       AND NOT EXISTS (
          SELECT FROM public.knowledge_answer_citations ac
          LEFT JOIN public.knowledge_chunk_identities_v80 ci ON ci.id=ac.chunk_id
          LEFT JOIN public.knowledge_answer_passports ap ON ap.id=ac.answer_passport_id
          WHERE ac.knowledge_base_id=o.knowledge_base_id AND
             (ci.id IS NULL OR ap.id IS NULL OR ci.organization_id<>o.organization_id
              OR ac.organization_id<>o.organization_id OR ci.knowledge_base_id<>o.knowledge_base_id
              OR ap.retrieval_run_id<>ac.retrieval_run_id))
       AND NOT EXISTS (
          SELECT FROM public.knowledge_rag_execution_permits_v85 p
          LEFT JOIN public.knowledge_rag_execution_attempt_leases_v85 a ON a.permit_id=p.id
          WHERE p.knowledge_base_id=o.knowledge_base_id
            AND (p.state='ACTIVE' OR a.state IN ('ACTIVE','AMBIGUOUS')))
"""
if SQL.count("o.state='DELETED'") != 1:
    raise RuntimeError("unexpected recovery contract")
CHECK = SQL.replace("o.state='DELETED'", "o.state='DELETED'" + RAG, 1)
LATCH = """
SELECT split_part(cfg,'=',2) FROM pg_catalog.pg_db_role_setting s
JOIN pg_catalog.pg_database d ON d.oid=s.setdatabase, LATERAL unnest(s.setconfig) cfg
WHERE d.datname=current_database() AND s.setrole=0 AND split_part(cfg,'=',1)='safeai.knowledge_restore'
"""


def db(service, statement):
    if not re.fullmatch(r"[a-zA-Z0-9_-]{1,63}", service):
        raise ValueError("invalid service")
    return subprocess.run(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1"], input=statement,
                          env=dict(os.environ, PGSERVICE=service, PGCONNECT_TIMEOUT="8"),
                          text=True, capture_output=True, timeout=115, check=True).stdout.splitlines()


def aws(location, action, *options):
    result = subprocess.run(["aws", "--profile", location["profile"], "--no-cli-pager",
                             "--no-paginate", "--output", "json", "s3api", action,
                             "--bucket", location["bucket"], "--expected-bucket-owner", location["owner"],
                             *options], capture_output=True, timeout=40, check=True,
                            env=dict(os.environ, AWS_IGNORE_CONFIGURED_ENDPOINT_URLS="true"))
    return json.loads(result.stdout, object_pairs_hook=unique)


def check_objects(location, keys):
    if aws(location, "get-bucket-versioning").get("Status") != "Enabled":
        raise ValueError("versioning not active")
    for key in keys:
        for action, lists in (("list-object-versions", ("Versions", "DeleteMarkers")),
                              ("list-multipart-uploads", ("Uploads",))):
            page = aws(location, action, "--prefix", key)
            if (page.get("IsTruncated") is not False or page.get("Name", page.get("Bucket")) != location["bucket"]
                    or page.get("Prefix") != key):
                raise ValueError("missing or truncated inventory")
            for name in lists:
                if not isinstance(page.get(name, []), list) or any(row["Key"] == key for row in page.get(name, [])):
                    raise ValueError("object or upload remains")


def checked_keys(values: object) -> list[str]:
    if not isinstance(values, list) or not values:
        raise ValueError("missing independent key inventory")
    keys: list[str] = []
    for key in values:
        if not isinstance(key, str) or not key.strip() or len(key.encode()) > 1024:
            raise ValueError("invalid key inventory")
        keys.append(key)
    return keys


def validate(plan, receipts) -> set[str]:
    if plan["domain"] != "SAFEAI-RESTORE-1" or not 0 < plan["expires"] - time.time() <= 900:
        raise ValueError("stale recovery authorization")
    identifier(plan["challenge"])
    services = plan["databases"]
    locations = plan["replicas"]
    if not isinstance(services, list) or len(set(services)) != len(services) or not services:
        raise ValueError("database topology")
    if not isinstance(locations, list) or len(locations) < 2 or len({r["bucket"] for r in locations}) != len(locations):
        raise ValueError("primary and all separate replicas are required")
    for r in locations:
        if not (re.fullmatch("[0-9]{12}", r["owner"]) and re.fullmatch("[a-z0-9][a-z0-9.-]{2,62}", r["bucket"])
                and re.fullmatch("[a-zA-Z0-9_][a-zA-Z0-9_-]*", r["profile"])):
            raise ValueError("replica identity")
    docs = {op for op, row in receipts.items() if row[0] == "DOCUMENT"}
    if not isinstance(plan["keys"], dict) or set(plan["keys"]) != docs:
        raise ValueError("incomplete document coverage")
    keys: set[str] = set()
    for values in plan["keys"].values():
        for key in checked_keys(values):
            if key in keys:
                raise ValueError("invalid key inventory")
            keys.add(key)
    return keys


def compare_database(service, plan, receipts):
    compare(receipts, db(service, CHECK))
    installed = db(service, "SELECT to_regnamespace('knowledge_guard') IS NOT NULL;")
    if installed == ["f"] and plan["schema"] in (113, 114):
        return
    if installed != ["t"] or plan["schema"] != 115:
        raise ValueError("unexpected guard generation")
    rows = db(service, """
        SELECT json_build_array(op,split_part(payload,'|',20),
            completed IS NOT NULL AND lease IS NOT NULL AND NOT EXISTS
              (SELECT FROM knowledge_guard.fence WHERE active IS NOT NULL))
        FROM knowledge_guard.permit;
    """)
    remaining = set(receipts)
    for row in rows:
        operation, digest, settled = json.loads(row)
        if settled is not True or operation not in remaining:
            raise ValueError("unresolved reservation")
        remaining.remove(operation)
        if operation in plan["keys"]:
            material = "".join(hashlib.sha256(key.encode()).hexdigest()
                               for key in sorted(checked_keys(plan["keys"][operation])))
            if hashlib.sha256(material.encode()).hexdigest() != digest:
                raise ValueError("signed inventory differs")
    if remaining:
        raise ValueError("missing permit history")


def reconcile(plan, receipts, release):
    keys = validate(plan, receipts)
    services = plan["databases"]
    challenge = plan["challenge"]
    if db(services[0], LATCH) != [challenge]:
        raise ValueError("wrong restore generation")
    for service in services:
        compare_database(service, plan, receipts)
    for replica in plan["replicas"]:
        check_objects(replica, keys)
    for service in services:
        compare_database(service, plan, receipts)
    if time.time() >= plan["expires"] or db(services[0], LATCH) != [challenge]:
        raise ValueError("stale restore generation")
    if release:
        # Only canonical UUID and integer are interpolated. No network I/O in this transaction.
        db(services[0], f"""
BEGIN;
SET LOCAL lock_timeout='3s';
SELECT pg_advisory_xact_lock(114,729);
DO $guard$
BEGIN
 IF EXISTS (SELECT FROM public.flyway_schema_history WHERE version='116')
    OR to_regclass('knowledge_guard.signing_attempt') IS NOT NULL
 THEN RAISE EXCEPTION 'V116 requires independent reconciliation'; END IF;
 IF ({LATCH}) IS DISTINCT FROM '{identifier(challenge)}'
    OR extract(epoch FROM clock_timestamp()) >= {int(plan['expires'])}
 THEN RAISE EXCEPTION 'restore generation changed'; END IF;
 EXECUTE format('ALTER DATABASE %I RESET safeai.knowledge_restore',current_database());
END $guard$;
COMMIT;
""")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("manifest", "signature", "public_key", "events"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--key-sha256", required=True)
    parser.add_argument("--release", action="store_true")
    args = parser.parse_args()
    raw = args.manifest.read_bytes()
    pub = args.public_key.read_bytes()
    if hashlib.sha256(pub).hexdigest() != args.key_sha256:
        raise ValueError("wrong recovery key")
    import tempfile
    with tempfile.TemporaryDirectory() as directory:
        key = Path(directory, 'pinned.pem')
        key.write_bytes(pub)
        verify(key, raw, args.signature.read_bytes())
    plan = json.loads(raw, object_pairs_hook=unique)
    if type(plan["expires"]) is not int:
        raise ValueError("invalid expiry")
    receipts = load_receipts(args.events.read_bytes(), plan["sha256"])
    reconcile(plan, receipts, args.release)
    print("Latch reset. Traffic remains offline." if args.release else "Checks passed. HOLD retained.")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        raise SystemExit("HOLD — verification failed or release unconfirmed (" + type(exc).__name__ + ")") from None
