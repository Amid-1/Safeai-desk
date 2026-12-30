# SafeAI-Desk/infra/knowledge/test_cluster.py
"""Standalone disposable cluster, loopback and disposable SCRAM credentials. PostgreSQL 16 binaries required."""
import secrets
import socket
import hashlib
import time
import json
from uuid import uuid4
import recovery
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parent
WORKER = "safeai_knowledge_erasure_worker"
VERIFIER = "safeai_knowledge_verifier"


def main(tmp):
    env = {k: v for k, v in os.environ.items() if not k.startswith("PG")}
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = str(sock.getsockname()[1])
    password = secrets.token_hex(24)
    (tmp / 'pw').write_text(password)
    env.update(PGHOST="127.0.0.1", PGDATABASE="postgres", PGUSER="postgres", PGPORT=port, PGPASSWORD=password)
    def run(*cmd, role="postgres", data="", deny=None):
        result = subprocess.run(cmd, input=data, capture_output=True, timeout=60, text=True,
                                env=dict(env, PGUSER=role))
        if deny:
            if not result.returncode or deny not in result.stderr:
                raise RuntimeError("expected denial: " + deny + result.stderr[:300])
        elif result.returncode:
            raise RuntimeError(result.stderr[:600]+((tmp/'log').read_text()[-450:] if (tmp/'log').exists() else ''))
        return result.stdout.strip()

    def sql(statement, role="postgres", deny=None):
        return run("psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", role=role, data=statement, deny=deny)

    path = tmp / 'data'
    run("initdb", "-D", path, "-U", "postgres", "-A", "scram-sha-256", "--pwfile", tmp / "pw", "--locale=C", "-E", "UTF8")
    run("pg_ctl", "-D", path, "-l", tmp / 'log', "-o", f"-p {port} -h 127.0.0.1 -c unix_socket_directories=''", "start")
    try:
        sql((ROOT / "fixture.sql").read_text().replace(" LOGIN ", " LOGIN PASSWORD '" + password + "' "))
        # Та же ошибка, что у локальной V114 без подготовки DBA.
        sql("DROP SCHEMA knowledge_guard RESTRICT; DROP ROLE safeai_knowledge_verifier;"
            "ALTER TABLE flyway_schema_history ADD installed_rank serial;")
        prepare = (ROOT.parent / "postgres/prepare-knowledge-v115.sql").read_text()
        sql(prepare)
        sql(prepare)
        if sql("SELECT rolcanlogin OR rolinherit OR rolsuper FROM pg_roles WHERE rolname='safeai_knowledge_verifier';") != "f":
            raise RuntimeError("unsafe bootstrap")
        sql("ALTER ROLE safeai_knowledge_verifier LOGIN PASSWORD '" + password + "';")
        print("V114 local preparation twice, private schema and NOLOGIN PASS")
        sql("BEGIN;\n" + (ROOT.parents[1] / 'backend/src/main/resources/db/migration/V115__knowledge_permit.sql').read_text() + "\nCOMMIT;", "safeai_migrator")
        sql("INSERT INTO flyway_schema_history VALUES('115',true,'safeai_migrator',101987391,"
            "'V115__knowledge_permit.sql');")
        migration = ROOT.parents[1] / "backend/src/main/resources/db/migration/V116__knowledge_signing_journal.sql"
        sql("BEGIN;\n" + migration.read_text() + "\nCOMMIT;", "safeai_migrator")
        sql("INSERT INTO flyway_schema_history(version,success,installed_by,script) VALUES"
            "('116',true,'safeai_migrator','V116__knowledge_signing_journal.sql');")
        op, token, org, q = sql("SELECT d.id,d.lease_token,d.organization_id,x.id FROM "
                                 "knowledge_document_deletions_v78 d,erasure_requests_v103 x;").split('|')
        hold = f"INSERT INTO erasure_review_holds_v105 VALUES('{q}','{org}',null);"
        reserve = f"SELECT knowledge_guard.reserve('{op}','{token}',true);"
        finish = f"SELECT knowledge_guard.finish('{op}','{token}');"
        sql("SELECT * FROM knowledge_guard.permit;", WORKER, "permission denied")
        sql(reserve, "safeai_app", "permission denied")
        sql(reserve, VERIFIER, "permission denied")
        sql(hold)
        sql(f"SELECT knowledge_guard.plan('{op}','{q}',gen_random_uuid(),floor(extract(epoch FROM now()))::bigint,"
            "floor(extract(epoch FROM now()))::bigint+200);", VERIFIER, "knowledge hold")
        sql("UPDATE erasure_review_holds_v105 SET released_at=now();")
        priv, pub, body, sig = [tmp / name for name in ('priv','pub','body','sig')]
        run('openssl','genpkey','-algorithm','ED25519','-out',priv)
        run('openssl','pkey','-in',priv,'-pubout','-out',pub)
        cli = [sys.executable, "-B", ROOT / 'permit.py']
        run(*cli, 'plan', op, q, body, role=VERIFIER)
        import independent
        import permit
        values = permit.parse(body.read_bytes())
        key = run("openssl", "pkey", "-pubin", "-in", pub, "-outform", "PEM").splitlines()[1]
        cfg = dict(deployment="isolated", key="knowledge", version=1, issuer=key, revision=1)
        approver = tmp / "approver"
        run("openssl", "genpkey", "-algorithm", "ED25519", "-out", approver)
        cfg["approver"] = run("openssl", "pkey", "-in", approver, "-pubout").splitlines()[1]
        message = independent.canonical(cfg, body.read_bytes()).decode()
        trust = f"INSERT INTO knowledge_guard.trust_v116 VALUES(1,'isolated','knowledge',1,'{key}','{cfg['approver']}',true);"
        sql(trust, VERIFIER, "permission denied")
        sql(trust, "safeai_migrator")
        sql("CREATE DATABASE lab_copy TEMPLATE postgres;")
        def sign_input(data, private):
            (tmp / "v116-input").write_bytes(data)
            run("openssl", "pkeyutl", "-sign", "-rawin", "-inkey", private,
                "-in", tmp / "v116-input", "-out", tmp / "v116-output")
            return (tmp / "v116-output").read_bytes().hex()
        approval = sign_input(independent.approval_bytes(message.encode()), approver)
        signature = sign_input(message.encode(), priv)
        args = f"'{op}','{q}','{values['n']}',{values['i']},{values['e']},'{message}',decode('{approval}','hex')"
        start = f"SELECT knowledge_guard.record_v116({args},NULL);"
        end = f"SELECT knowledge_guard.record_v116({args},decode('{signature}','hex'));"
        # Observe both lock orders with another PostgreSQL session, no sleep-based races.
        def competing(statement, other, contender, second=None):
            with subprocess.Popen(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1"], text=True,
                                  env=dict(env, PGUSER=other), stdin=subprocess.PIPE, stdout=subprocess.PIPE) as tx:
                try:
                    tx.stdin.write("BEGIN; " + statement + " SELECT 'locked';\n")
                    tx.stdin.flush()
                    while True:
                        line = tx.stdout.readline()
                        if not line:
                            raise RuntimeError("reservation failed")
                        if line.strip() == "locked":
                            break
                    sql("SET statement_timeout='200ms';" + (second or (reserve if other == "postgres" else hold)),
                        contender, "statement timeout")
                finally:
                    tx.communicate("ROLLBACK;\n", timeout=5)

        lab = (f"SELECT knowledge_guard.register('{op}','{q}','{values['n']}',{values['i']},{values['e']},"
               f"'{body.read_text()}',decode('{signature}','hex'));")
        competing(start, VERIFIER, VERIFIER, lab)
        competing(lab, VERIFIER, VERIFIER, start)
        competing(start, VERIFIER, VERIFIER, start)
        for role in (WORKER, "safeai_app"):
            sql(start, role, "permission denied")
        sql("SELECT * FROM knowledge_guard.signing_attempt;", VERIFIER, "permission denied")
        sql(start.replace("PERMIT-2", "LAB-1"), VERIFIER, "Stale or conflicting plan")
        sql(start.replace(message, message[:-1]+"z"), VERIFIER, "Stale or conflicting plan")
        sql("BEGIN;"+start+end, VERIFIER, "Committed matching attempt required")
        sql("BEGIN;"+start+"ROLLBACK;", VERIFIER)
        sql("BEGIN;"+lab+"ROLLBACK;", VERIFIER)
        sql("BEGIN;"+start.replace(key, cfg["approver"]), VERIFIER, "Stale or conflicting plan")
        sql(start.replace("|1|"+cfg["approver"],"|2|"+cfg["approver"]), VERIFIER, "Stale or conflicting plan")
        sql("BEGIN; ALTER DATABASE postgres SET safeai.knowledge_restore='pending'; "
            "SET SESSION AUTHORIZATION safeai_knowledge_verifier;"+start, "postgres", "Invalid signing context")
        sql(end, VERIFIER, "Committed matching attempt required")
        # The LAB worker cannot consume a detached signing result.
        sql(start, VERIFIER)
        sql(start, VERIFIER, "duplicate key")
        sql(lab, VERIFIER, "duplicate key")
        sql(lab.replace(values["n"], str(uuid4())), VERIFIER, "duplicate key")
        sql(lab.replace("','" + values["n"] + "'", "','"+str(uuid4())+"'").replace(
            "|"+values["n"]+"|", "|"+str(uuid4())+"|"), VERIFIER, "stale binding")
        sql("BEGIN;"+trust.replace("VALUES(1,", "VALUES(2,")+ "SET SESSION AUTHORIZATION safeai_knowledge_verifier;"+end,
            "postgres", "Stale or conflicting plan")
        sql(end, VERIFIER)
        sql(end, VERIFIER, "duplicate key")
        import replica_audit
        replica_audit.check_history(sql(replica_audit.LEDGER).splitlines(), [cfg])
        from standby_drill import drill
        drill(tmp, run, sql, port, password)
        for table in ("signing_attempt", "signing_result", "claim_v116", "trust_v116"):
            sql("TRUNCATE knowledge_guard."+table+" CASCADE;", "safeai_migrator", "immutable")
            sql("DELETE FROM knowledge_guard."+table+";", "safeai_migrator", "immutable")
        sql("UPDATE knowledge_guard.trust_v116 SET enabled=false;", "safeai_migrator", "immutable")
        guard = "SELECT knowledge_guard.assert_catalog_v116();"
        for drift in (
            "ALTER TABLE knowledge_guard.signing_attempt DISABLE TRIGGER immutable_attempt",
            "ALTER TABLE knowledge_guard.signing_result DROP CONSTRAINT signing_result_signature_check",
            "GRANT SELECT(message) ON knowledge_guard.signing_attempt TO safeai_app",
            "GRANT EXECUTE ON FUNCTION knowledge_guard.reject_change_v116() TO PUBLIC",
            "CREATE FUNCTION knowledge_guard.extra() RETURNS int LANGUAGE sql AS 'SELECT 1'",
            "CREATE RULE ignore_update AS ON UPDATE TO knowledge_guard.signing_result DO INSTEAD NOTHING",
            "ALTER TABLE knowledge_guard.signing_result OWNER TO safeai_app",
            "CREATE OR REPLACE FUNCTION knowledge_guard.reject_change_v116() RETURNS trigger "
            "LANGUAGE plpgsql AS $$ BEGIN RETURN NEW; END $$",
        ):
            sql("BEGIN;"+drift+";"+guard, "postgres", "catalog drift")
        run("pg_dump","-Fc","-f",tmp / "probe.dump","postgres")
        sql("CREATE DATABASE restored_v116 TEMPLATE template0;")
        run("pg_restore","-e","-1","-d","restored_v116",tmp / "probe.dump")
        env["PGDATABASE"] = "restored_v116"
        sql(guard, "safeai_migrator")
        replica_audit.check_history(sql(replica_audit.LEDGER).splitlines(), [cfg])
        print("V116 domain races, catalog drift, pg_restore and signature recheck PASS")
        env["PGDATABASE"] = "lab_copy"
        pin = hashlib.sha256(body.read_bytes()).hexdigest()
        run(*cli, 'sign', priv, '0'*64, body, sig, deny="approval mismatch")
        run(*cli, 'sign', priv, pin, body, sig)
        run(*cli, 'register', pub, body, sig, role=VERIFIER)
        sql(start, VERIFIER, "Stale or conflicting plan")
        competing(hold,"postgres",WORKER)
        competing(reserve,WORKER,"postgres")
        sql("BEGIN;"+reserve+"ROLLBACK;", WORKER)
        sql("UPDATE users SET enabled=false;")
        sql(reserve, WORKER, "no rows")
        sql("UPDATE users SET enabled=true;")
        sql("UPDATE roles SET name='USER';")
        sql(reserve, WORKER, "no rows")
        sql("UPDATE roles SET name='ADMIN';")
        sql("UPDATE erasure_review_authorities_v105 SET enabled=false;")
        sql(reserve, WORKER, "no rows")
        sql("UPDATE erasure_review_authorities_v105 SET enabled=true;")
        response = sql(reserve, WORKER)
        if response != body.read_text()+'|'+sig.read_bytes().hex():
            raise RuntimeError("different permit")
        sql(reserve, WORKER, "permit already spent")
        sql(hold, deny="HOLD_NOT_APPLIED")
        sql(finish, WORKER, "missing commit evidence")
        sql(hold, deny="HOLD_NOT_APPLIED")
        sql("INSERT INTO knowledge_erasure_commit_outbox_v89 SELECT id,organization_id,knowledge_base_id,"
            "document_id,requested_by_user_id,expected_version FROM knowledge_document_deletions_v78;")
        sql(finish, WORKER)
        sql(hold)
        sql(finish, WORKER, "missing commit evidence")
        sql((ROOT / "recovery_fixture.sql").read_text())
        challenge = str(uuid4())
        sql(f"ALTER DATABASE lab_copy SET safeai.knowledge_restore='{challenge}';")
        if sql(recovery.LATCH) != challenge:
            raise RuntimeError("latch missing")
        def clean():
            row = json.loads(sql(recovery.CHECK))
            return row[-1] is True
        if not clean():
            raise RuntimeError("clean DB rejected")
        for table, columns in (
            ("knowledge_document_chunks", "document_id,knowledge_base_id"),
            ("knowledge_index_generations", "document_id,knowledge_base_id,'ACTIVE',NULL"),
            ("knowledge_retrieval_runs", "id,knowledge_base_id,organization_id,'sensitive'"),
            ("knowledge_answer_passports","id,id,id,id,knowledge_base_id,organization_id,0"),
            ("knowledge_answer_citations","id,id,id,knowledge_base_id,organization_id"),
            ("knowledge_rag_execution_permits_v85","id,knowledge_base_id,'ACTIVE'")):
            sql(f"INSERT INTO {table} SELECT {columns} FROM knowledge_document_deletions_v78;")
            if clean():
                raise RuntimeError("resurrected data accepted: "+table)
            sql(f"TRUNCATE {table};")
        row = json.loads(sql(recovery.CHECK))
        receipts = {op: row[:-1]}
        plan = dict(schema=115,domain="SAFEAI-RESTORE-1", challenge=challenge, expires=int(time.time())+120,
                    databases=["primary","standby"], keys={op:["a/object"]},
                    replicas=[dict(bucket=b, profile="lab", owner="123456789012") for b in ("source","copy")])

        def replica(location, action, *options):
            if action == "get-bucket-versioning":
                return {"Status":"Enabled"}
            page = dict(Name=location["bucket"], Prefix=options[-1], IsTruncated=False)
            if location["bucket"] == "copy":
                if fault == "offline":
                    raise ConnectionError()
                if fault == "short":
                    page["IsTruncated"] = True
                if fault:
                    page[fault] = [{"Key": options[-1]}]
            return page

        def database(service, statement):
            if service == "standby" and fault == "missing":
                return []
            return sql(statement).splitlines()

        recovery.db, recovery.aws = database, replica
        for fault in ("offline","short","Uploads","Versions","DeleteMarkers","missing"):
            try:
                recovery.reconcile(plan, receipts, True)
            except (ValueError, ConnectionError):
                if sql(recovery.LATCH) != challenge:
                    raise RuntimeError("latch lost")
            else:
                raise RuntimeError("accepted replica failure: " + fault)
        fault = None
        for change in (dict(keys={op:["another/key"]}), dict(schema=114), dict(challenge=str(uuid4()))):
            try:
                recovery.reconcile(plan | change, receipts, True)
            except ValueError:
                continue
            raise RuntimeError("accepted stale or wrong signed plan")
        sql("UPDATE knowledge_guard.fence SET active=(SELECT op FROM knowledge_guard.permit);")
        try:
            recovery.reconcile(plan, receipts, True)
        except ValueError:
            sql("UPDATE knowledge_guard.fence SET active=null;")
        else:
            raise RuntimeError("active reservation ignored")
        recovery.reconcile(plan, receipts, False)
        # Exercise the actual verifier and signed manifest through the CLI parser.
        from unittest.mock import patch
        events = tmp / "events"
        manifest = tmp / "manifest"
        proof = tmp / "proof"
        events.write_text(json.dumps(dict(schemaVersion=1, eventType="DOCUMENT_ERASURE_COMMITTED",
            operationId=op, organizationId=org, knowledgeBaseId=row[3], documentId=row[4])))
        plan["sha256"] = hashlib.sha256(events.read_bytes()).hexdigest()
        manifest.write_text(json.dumps(plan))
        run("openssl","pkeyutl","-sign","-rawin","-inkey",priv,"-in",manifest,"-out",proof)
        argv = ["recovery.py",str(manifest),str(proof),str(pub),str(events),"--release","--key-sha256"]
        with patch.object(sys, "argv", argv+["0"*64]):
            try:
                recovery.main()
            except ValueError:
                pass
            else:
                raise RuntimeError("untrusted release")
        with patch.object(sys, "argv", argv+[hashlib.sha256(pub.read_bytes()).hexdigest()]):
            try:
                recovery.main()
            except RuntimeError as err:
                if "V116 requires independent reconciliation" not in str(err):
                    raise
            else:
                raise RuntimeError("legacy release accepted V116")
        if sql(recovery.LATCH) != challenge:
            raise RuntimeError("V116 lost latch")
        # Временный кластер слушает только loopback. Проверяем отказ без TLS,
        # затем изолированно проверяем остальные условия в тестовой копии SQL.
        status = json.loads(sql(replica_audit.STATUS))
        plan.update(database=status[1], cluster=status[0], ledger_sha256=hashlib.sha256(b"").hexdigest())
        state = ((status[2],status[3]), replica_audit.digest_lines(sql(recovery.CHECK).splitlines()),
                 replica_audit.digest_lines(sql(replica_audit.TRUST).splitlines()))
        statement, parameters = replica_audit.release_sql(plan, state)
        sql(independent.bind(statement, parameters), deny="Reconciliation changed")
        transport = "(SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()) IS NOT TRUE"
        if statement.count(transport) != 1:
            raise RuntimeError("unexpected transport clause")
        local_only = statement.replace(transport, "inet_server_addr()<>'127.0.0.1'::inet")
        for field in ("challenge", "data", "ledger", "guard", "catalog", "trust"):
            sql(independent.bind(local_only, parameters | {field: "0"*64}), deny="Reconciliation changed")
        sql(independent.bind(local_only, parameters | {"expires":1}), deny="Expired")
        if sql(recovery.LATCH)!=challenge:
            raise RuntimeError("failed release cleared latch")
        if sql(independent.bind(local_only,parameters)) != "RELEASED":
            raise RuntimeError("no release confirmation")
        sql(independent.bind(local_only,parameters), deny="Reconciliation changed")
        print("V116 local restore checks, stale proofs and release replay PASS")
        print("Restore barrier, RAG and simulated replica checks PASS")
        print("Isolated V115/V116 SQL, signature, replay, lease and hold checks PASS")
    finally:
        run("pg_ctl", "-D", path, "stop", "-m", "fast")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        main(Path(directory))
