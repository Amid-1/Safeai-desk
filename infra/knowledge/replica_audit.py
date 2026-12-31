# SafeAI-Desk/infra/knowledge/replica_audit.py
"""Сверка только для чтения. Снятие карантина требует отдельной подписи и подключения DBA."""
import argparse
import json
import re
import sys
import time
from pathlib import Path
from collections.abc import Iterable

# Anchor the namespace import independently of recovery.py and the working directory.
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

import recovery
from independent import approval_bytes
from independent import read, require, sha, verify, query
from infra.scripts.knowledge_restore_check import compare, load_receipts, unique

STATUS = """
SELECT json_build_array(
 (SELECT system_identifier::text FROM pg_control_system()),current_database(),
 inet_server_addr()::text,inet_server_port(),pg_is_in_recovery(),
 CASE WHEN pg_is_in_recovery() THEN pg_last_wal_replay_lsn() ELSE pg_current_wal_flush_lsn() END,
 (SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()),
 CASE WHEN pg_is_in_recovery() THEN
    NOT pg_is_wal_replay_paused() AND EXISTS(SELECT FROM pg_stat_wal_receiver WHERE status='streaming')
 ELSE true END,
 (SELECT version FROM public.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1),
 NOT EXISTS(SELECT FROM knowledge_guard.fence WHERE active IS NOT NULL)
 AND NOT EXISTS(SELECT FROM knowledge_guard.signing_attempt a LEFT JOIN knowledge_guard.signing_result r
     USING(operation_id) WHERE r.operation_id IS NULL),
 (SELECT count(*) FROM knowledge_guard.signing_attempt),
 (SELECT count(*) FROM knowledge_guard.signing_result));
"""
LEDGER = """
SELECT json_build_array(a.operation_id,a.request_id,a.nonce,a.issued,a.deadline,a.message,
      encode(a.approval,'hex'),encode(r.signature,'hex'))
FROM knowledge_guard.signing_attempt a JOIN knowledge_guard.signing_result r USING(operation_id)
ORDER BY a.operation_id;
"""


CATALOG = Path(__file__).with_name("catalog_v116.sql").read_text(encoding="utf-8").strip()
CATALOG_PIN = "b454953ce099ebac7282a10e8ff206d19afcae78e4646f8a1fadbc58340478c7"
GUARD_PIN = "153468a11fa7f15b4fd13b7f451412ec0678412b8b67dca982e8362850b52cea"
GUARD = """
SELECT encode(sha256(convert_to(prosrc,'UTF8')),'hex') FROM pg_proc
WHERE pronamespace='knowledge_guard'::regnamespace AND proname='assert_catalog_v116'
 AND proowner='safeai_migrator'::regrole AND NOT prosecdef AND pronargs=0
 AND proconfig=ARRAY['search_path=pg_catalog, pg_temp']
"""
TRUST = """
SELECT json_build_array(revision,deployment,key_name,key_version,issuer,approver,enabled)
FROM knowledge_guard.trust_v116 ORDER BY revision
"""
INTEGRITY = """
SELECT NOT EXISTS (
 SELECT FROM knowledge_guard.claim_v116 c
 FULL JOIN (SELECT operation_id,request_id,nonce,'SIGNED' AS domain FROM knowledge_guard.signing_attempt
            UNION ALL SELECT op,request,nonce,'LAB' FROM knowledge_guard.permit) x
 USING(operation_id,request_id,nonce,domain)
 WHERE c.operation_id IS NULL OR x.operation_id IS NULL)
 AND NOT EXISTS (SELECT FROM knowledge_guard.signing_attempt a
 LEFT JOIN knowledge_guard.trust_v116 t ON t.revision=a.trust_revision
 WHERE t.revision IS NULL OR NOT t.enabled OR
 (a.deployment_id,a.signing_key_id,a.signing_key_version,split_part(a.message,'|',5),split_part(a.message,'|',26))
 IS DISTINCT FROM (t.deployment,t.key_name,t.key_version,t.issuer,t.approver)
 OR a.payload_digest<>sha256(convert_to(a.message,'UTF8')) OR a.approval_digest<>sha256(a.approval))
 AND NOT EXISTS (SELECT FROM knowledge_guard.signing_attempt a FULL JOIN knowledge_guard.signing_result r
 USING(operation_id) WHERE a.operation_id IS NULL OR r.operation_id IS NULL)
 AND NOT EXISTS (SELECT FROM knowledge_guard.fence WHERE active IS NOT NULL)
 AND NOT EXISTS (SELECT FROM knowledge_guard.permit WHERE completed IS NULL OR lease IS NULL)
"""
# V117 включает одноразовое потребление и режим cutover в независимую контрольную точку.
CATALOG_V117 = Path(__file__).with_name("catalog_v117.sql").read_text(encoding="utf-8").strip()
CATALOG_PIN_V117 = "f897e24c7b0165630b5a51f977474189eed6f21427171978493661a9670b533a"
GUARD_PIN_V117 = "45e4aa0b18cd4d2f09ce5bc0c381fc7052a553fe04778e8270b0013c28db6e79"
EXECUTION_V117 = """
SELECT json_build_array('mode',deployment,activation_id,extract(epoch FROM activated_at))
 FROM knowledge_guard.mode_v117
UNION ALL
SELECT json_build_array('execution',op,tenant,lease,extract(epoch FROM reserved_at),
 reserved_tx::text,checked_tx::text,extract(epoch FROM completed_at)) FROM knowledge_guard.execution_v117
"""
INTEGRITY_V117 = INTEGRITY + """
 AND NOT EXISTS (SELECT FROM knowledge_guard.fence WHERE signed_active IS NOT NULL)
 AND NOT EXISTS (SELECT FROM knowledge_guard.execution_v117 e
    JOIN knowledge_guard.signing_attempt a ON a.operation_id=e.op
    WHERE e.completed_at IS NULL OR e.tenant<>a.tenant_id
       OR NOT EXISTS (SELECT FROM knowledge_guard.mode_v117 m WHERE m.deployment=a.deployment_id)
       OR NOT EXISTS (SELECT FROM public.knowledge_erasure_commit_outbox_v89 r
           WHERE r.operation_id=e.op AND r.organization_id=e.tenant
            AND r.knowledge_base_id::text=split_part(a.message,'|',8)
            AND coalesce(r.document_id::text,'BASE')=split_part(a.message,'|',9)
            AND r.requested_by_user_id::text=split_part(a.message,'|',10)
            AND r.expected_version::text=split_part(a.message,'|',11)))
"""
# V118: разрешаем сверку Knowledge только при пустом, полностью выключенном R6.
ACCOUNT_TABLES = tuple("account_guard."+name for name in (
    "activation","identity_map","plan","consent","receipt","logout_job","logout_ack"))
ACCOUNT_EMPTY = " AND ".join("NOT EXISTS (SELECT FROM "+table+")" for table in ACCOUNT_TABLES)
ACCOUNT_EMPTY += """
 AND account_guard.catalog_ok()
 AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname IN
 ('safeai_account_api','safeai_account_worker','safeai_account_dispatch','safeai_account_verifier')
 AND (rolcanlogin OR rolsuper OR rolinherit OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication))
 AND NOT has_schema_privilege('safeai_app','account_guard','USAGE')
 AND EXISTS (SELECT FROM public.flyway_schema_history WHERE version='118' AND success
 AND installed_by='safeai_migrator' AND script='V118__account_lifecycle.sql' AND checksum=-1410523924)
"""


def catalog_contract(plan):
    if plan["schema"] == 119:
        history = """ AND EXISTS(SELECT FROM public.flyway_schema_history WHERE version='119'
            AND installed_by='safeai_migrator' AND success AND checksum=-1059990020 AND script='V119__account_integration.sql')
            AND NOT has_schema_privilege('safeai_app','account_flow','USAGE')"""
        return CATALOG_V117, CATALOG_PIN_V117, GUARD_PIN_V117, INTEGRITY_V117 + " AND " + ACCOUNT_EMPTY + history
    if plan["schema"] == 118:
        return CATALOG_V117, CATALOG_PIN_V117, GUARD_PIN_V117, INTEGRITY_V117 + " AND " + ACCOUNT_EMPTY
    if plan["schema"] == 117:
        return CATALOG_V117, CATALOG_PIN_V117, GUARD_PIN_V117, INTEGRITY_V117
    require(plan["schema"] == 116, "unknown schema")
    return CATALOG, CATALOG_PIN, GUARD_PIN, INTEGRITY

DATA = recovery.CHECK[recovery.CHECK.index("WITH ops AS"):].split(";")[0]


def digest_lines(lines: Iterable[str]) -> str:
    return sha("".join(line+"\n" for line in sorted(lines)).encode())


def rows(service, statement):
    require(re.fullmatch(r"[a-zA-Z0-9_-]{1,63}", service), "service")
    return query({"service": service}, statement, {}, readonly=True).decode().splitlines()


def lsn(raw):
    require(re.fullmatch(r"[0-9A-F]{1,8}/[0-9A-F]{1,8}", raw), "LSN")
    high, low = raw.split("/")
    return (int(high, 16) << 32) + int(low, 16)


def check_history(lines, trust):
    for line in lines:
        op, request, nonce, issued, expiry, text, approval, signature = json.loads(line)
        parts = text.split("|")
        require(len(parts) == 26 and parts[0] == "SAFEAI-KNOWLEDGE-PERMIT-2"
                and parts[5] == op and parts[11] == request and parts[12] == nonce
                and parts[13:15] == [str(issued), str(expiry)] and 0 < expiry-issued <= 300
                and parts[9] != parts[15], "signing history binding")
        policies = [p for p in trust if parts[1:5] ==
                    [p["deployment"], p["key"], str(p["version"]), p["issuer"]]
                    and parts[24:] == [str(p["revision"]), p["approver"]]]
        require(len(policies) == 1, "untrusted issuer")
        policy, = policies
        require(policy["issuer"] != policy["approver"], "independent keys")
        message = text.encode("ascii")
        verify(policy["approver"], approval_bytes(message), bytes.fromhex(approval))
        verify(policy["issuer"], message, bytes.fromhex(signature))


SnapshotState = tuple[tuple[str, int], str, str]


def snapshot(plan, receipts, trust) -> SnapshotState:
    primary: SnapshotState | None = None
    seen: set[tuple[str, int]] = set()
    required = lsn(plan["minimum_lsn"])
    catalog, catalog_pin, guard_pin, integrity = catalog_contract(plan)
    for index, service in enumerate(plan["databases"]):
        def status() -> tuple[tuple[str, int], int, int]:
            result, = rows(service, STATUS)
            cluster, db, addr, port, standby, pos, tls, live, version, settled, attempts, signed = json.loads(result)
            require(cluster == plan["cluster"] and db == plan["database"] and addr and port
                    and standby is (index != 0) and tls is True and live is True and version == str(plan["schema"])
                    and settled is True and attempts == signed and lsn(pos) >= required, "database state")
            if (not isinstance(addr, str) or not addr or type(port) is not int
                    or not 0 < port < 65536 or type(signed) is not int or signed < 0):
                raise ValueError("database endpoint or signing count")
            return (addr, port), lsn(pos), signed
        endpoint, position, count = status()
        require(endpoint not in seen, "duplicate database endpoint")
        seen.add(endpoint)
        if index == 0:
            required = position
        require(rows(service, recovery.LATCH) == [plan["challenge"]], "restore generation")
        require(rows(service, catalog) == [catalog_pin] and rows(service, GUARD) == [guard_pin]
                and rows(service, integrity) == ["t"], "catalog or identity drift")
        database_trust = rows(service, TRUST)
        expected = [[p["revision"], p["deployment"], p["key"], p["version"], p["issuer"],
                     p["approver"], p["enabled"]] for p in trust]
        require([json.loads(line) for line in database_trust] == expected, "trust drift")
        data = rows(service, recovery.CHECK)
        compare(receipts, data)
        state = (endpoint, digest_lines(data), digest_lines(database_trust))
        if plan["schema"] in (117, 118, 119):
            execution = digest_lines(rows(service, EXECUTION_V117))
            require(execution == plan["execution_sha256"], "independent execution checkpoint")
        if index == 0:
            primary = state
        else:
            if primary is None:
                raise ValueError("missing primary evidence")
            require(state[1:] == primary[1:], "replica evidence drift")
        ledger = rows(service, LEDGER)
        require(len(ledger) == count and sha("".join(line+"\n" for line in ledger).encode())
                == plan["ledger_sha256"], "independent signing checkpoint")
        if index == 0:
            check_history(ledger, trust)
        identity, _, latest = status()
        require(identity == endpoint and latest == count, "changed database")


    if primary is None:
        raise ValueError("missing primary evidence")
    return primary


def scan(location, key, uploads, expires):
    action = "list-multipart-uploads" if uploads else "list-object-versions"
    groups = ("Uploads",) if uploads else ("Versions", "DeleteMarkers")
    marker = "NextUploadIdMarker" if uploads else "NextVersionIdMarker"
    opt = "--upload-id-marker" if uploads else "--version-id-marker"
    cursor = []
    visited = set()
    for _ in range(10000):
        require(time.time() < expires, "audit deadline")
        page = recovery.aws(location, action, "--prefix=" + key, *cursor)
        require(page.get("Bucket" if uploads else "Name") == location["bucket"]
                and page.get("Prefix") == key and not page.get("CommonPrefixes")
                and type(page.get("IsTruncated")) is bool, "inventory identity")
        for group in groups:
            entries = page.get(group, [])
            require(isinstance(entries, list), "inventory format")
            for row in entries:
                name = row["Key"]
                require(isinstance(name, str) and name.startswith(key) and name != key, "object remains")
        if not page["IsTruncated"]:
            require(not page.get("NextKeyMarker") and not page.get(marker), "inconsistent page")
            return
        pair = page["NextKeyMarker"], page.get(marker, "")
        require(all(isinstance(v, str) for v in pair) and pair[0].startswith(key)
                and pair not in visited, "invalid pagination")
        visited.add(pair)
        cursor = ["--key-marker=" + pair[0]]
        if pair[1]:
            cursor.append(opt + "=" + pair[1])
    raise ValueError("page limit")


def audit(plan, receipts, topology, trust):
    require((plan["domain"], plan["schema"]) in (("SAFEAI-KNOWLEDGE-RESTORE-2", 116),
            ("SAFEAI-KNOWLEDGE-RESTORE-3", 117), ("SAFEAI-KNOWLEDGE-RESTORE-4", 118), ("SAFEAI-KNOWLEDGE-RESTORE-5", 119))
            and type(plan["expires"]) is int and len(plan["databases"]) >= 2, "restore contract")
    keys = recovery.validate(dict(plan, domain="SAFEAI-RESTORE-1"), receipts)
    require(set(topology) == {"cluster", "database", "databases", "replicas"}
            and all(plan[k] == v for k, v in topology.items()), "unapproved topology")
    for _ in range(2):
        snapshot(plan, receipts, trust)
        for location in plan["replicas"]:
            versioning = recovery.aws(location, "get-bucket-versioning")
            require(versioning.get("Status") == "Enabled", "versioning")
            for key in sorted(keys):
                scan(location, key, False, plan["expires"])
                scan(location, key, True, plan["expires"])
    state = snapshot(plan, receipts, trust)
    require(time.time() < plan["expires"], "audit expired")
    return state


# The generated transaction contains composed SQL fragments, not standalone
# statements at each f-string boundary. Validate the composed SQL in the lab;
# configure the V116 recovery DDL and parameter pattern per tools/ide/knowledge-v116.md.
def release_sql(plan, state: SnapshotState):
    # Значения передаются через строгий список символов query(). Имена объектов фиксированы.
    (addr, port), data_hash, trust_hash = state
    catalog, catalog_pin, guard_pin, integrity = catalog_contract(plan)
    signed = plan["schema"] in (117, 118, 119)
    execution_tables = "knowledge_guard.mode_v117,knowledge_guard.execution_v117," if signed else ""
    if plan["schema"] in (118,119):
        execution_tables += ",".join(ACCOUNT_TABLES) + ","
    params = dict(challenge=plan["challenge"], cluster=plan["cluster"], database=plan["database"],
                  address=addr.encode().hex(), port=port, expires=plan["expires"], data=data_hash,
                  trust=trust_hash, ledger=plan["ledger_sha256"], catalog=catalog_pin, guard=guard_pin, schema=plan["schema"])
    if signed:
        params["execution"] = plan["execution_sha256"]
    sources = sorted(set(re.findall(r"public[.][a-z0-9_]+", DATA)))
    def fingerprint(statement):
        return ("(SELECT encode(sha256(convert_to(coalesce(string_agg(v::text||chr(10),'' "
                "ORDER BY v::text COLLATE \"C\"),''),'UTF8')),'hex') FROM (" +
                statement.strip().rstrip(";") + ") z(v))")
    execution_check = ("OR " + fingerprint(EXECUTION_V117) + " IS DISTINCT FROM :'execution'") if signed else ""
    sql = f"""
BEGIN;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='100s';
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL row_security=off;
SET LOCAL synchronous_commit=on;
SELECT pg_advisory_xact_lock(114,729);
LOCK TABLE knowledge_guard.trust_v116,knowledge_guard.claim_v116,knowledge_guard.signing_attempt,
 knowledge_guard.signing_result,knowledge_guard.fence,knowledge_guard.permit,{execution_tables}public.flyway_schema_history,
 {",".join(sources)} IN SHARE MODE;
DO $release$
BEGIN
 IF pg_is_in_recovery() OR current_database()<>:'database'
 OR inet_server_port()<>:'port'::int OR encode(convert_to(inet_server_addr()::text,'UTF8'),'hex')<>:'address'
 OR (SELECT system_identifier::text FROM pg_control_system())<>:'cluster'
 OR (SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()) IS NOT TRUE
 OR EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database() AND backend_type='client backend'
           AND pid<>pg_backend_pid())
 OR (SELECT version FROM public.flyway_schema_history WHERE version IS NOT NULL
     ORDER BY installed_rank DESC LIMIT 1) IS DISTINCT FROM :'schema'
 OR ({recovery.LATCH.strip().rstrip(';')}) IS DISTINCT FROM :'challenge'
 OR ({catalog}) IS DISTINCT FROM :'catalog' OR ({GUARD}) IS DISTINCT FROM :'guard'
 OR ({integrity}) IS NOT TRUE OR {fingerprint(DATA)} IS DISTINCT FROM :'data'
 OR {fingerprint(TRUST)} IS DISTINCT FROM :'trust'
 OR {fingerprint(LEDGER)} IS DISTINCT FROM :'ledger'
 {execution_check}
 THEN RAISE EXCEPTION 'Reconciliation changed'; END IF;
 PERFORM knowledge_guard.assert_catalog_v116();
 IF extract(epoch FROM clock_timestamp())>=:'expires'::bigint THEN RAISE EXCEPTION 'Expired'; END IF;
 EXECUTE format('ALTER DATABASE %I RESET safeai.knowledge_restore',current_database());
END $release$;
COMMIT;
SELECT 'RELEASED' WHERE NOT EXISTS ({recovery.LATCH.strip().rstrip(';')});
"""
    return sql, params


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("config", "manifest", "signature", "events"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--config-sha256", required=True)
    parser.add_argument("--release-proof", type=Path)
    args = parser.parse_args()
    config = read(args.config, 65536)
    require(sha(config) == args.config_sha256, "untrusted configuration")
    cfg = json.loads(config, object_pairs_hook=unique)
    raw = read(args.manifest, 32 << 20)
    verify(cfg["recovery_spki"], raw, read(args.signature, 64))
    plan = json.loads(raw, object_pairs_hook=unique)
    receipts = load_receipts(read(args.events, 128 << 20), plan["sha256"])
    require(cfg["trust"] and all(cfg["recovery_spki"] not in (p["issuer"], p["approver"])
                                  for p in cfg["trust"]), "separate recovery authority")
    if args.release_proof:
        pin = cfg["release_spki"]
        require(pin != cfg["recovery_spki"] and all(pin not in (p["issuer"],p["approver"])
                for p in cfg["trust"]), "separate release authority")
        verify(pin, f"SAFEAI-KNOWLEDGE-RELEASE-1|{sha(config)}|{sha(raw)}".encode(), read(args.release_proof,64))
    state = audit(plan, receipts, cfg["topology"], cfg["trust"])
    if args.release_proof:
        service = cfg["release_service"]
        require(re.fullmatch(r"[a-zA-Z0-9_-]{1,63}", service), "invalid DBA service")
        sql, params = release_sql(plan, state)
        result = query({"service":service}, sql, params)
        require(result.strip() == b"RELEASED", "unknown release outcome")
        print("Release confirmed. Traffic remains offline.")
        return
    print("READ-ONLY PASS", sha(raw), "HOLD retained")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        raise SystemExit("HOLD or unconfirmed release — " + type(exc).__name__) from None
