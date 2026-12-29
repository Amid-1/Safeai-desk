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
        sql("BEGIN;\n" + (ROOT.parents[1] / 'backend/src/main/resources/db/migration/V115__knowledge_permit.sql').read_text() + "\nCOMMIT;", "safeai_migrator")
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
        pin = hashlib.sha256(body.read_bytes()).hexdigest()
        run(*cli, 'sign', priv, '0'*64, body, sig, deny="approval mismatch")
        run(*cli, 'sign', priv, pin, body, sig)
        run(*cli, 'register', pub, body, sig, role=VERIFIER)
        # Observe both lock orders with another PostgreSQL session, no sleep-based races.
        def competing(statement, other, contender):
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
                    sql("SET statement_timeout='200ms';" + (reserve if other == "postgres" else hold),
                        contender, "statement timeout")
                finally:
                    tx.communicate("ROLLBACK;\n", timeout=5)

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
        sql(f"ALTER DATABASE postgres SET safeai.knowledge_restore='{challenge}';")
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
            recovery.main()
        if sql(recovery.LATCH):
            raise RuntimeError("release failed")
        print("Restore barrier, RAG and simulated replica checks PASS")
        print("Isolated V115 SQL, signature, replay, lease and hold checks PASS")
    finally:
        run("pg_ctl", "-D", path, "stop", "-m", "fast")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        main(Path(directory))
