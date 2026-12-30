# SafeAI-Desk/infra/knowledge/test_signed_cluster.py
"""Настоящая PostgreSQL 16, конкурентные транзакции и проверка подписей настоящим Java-классом."""
import subprocess
import time
from pathlib import Path
from uuid import uuid4

import independent

ROOT = Path(__file__).resolve().parent
M = ROOT.parents[1] / "backend/src/main/resources/db/migration"
WORKER = "safeai_knowledge_erasure_worker"
VERIFIER = "safeai_knowledge_verifier"
OWNER = "safeai_migrator"


def exercise(tmp, env, run, sql):
    sql((ROOT / "fixture_v117.sql").read_text())
    sql("UPDATE public.flyway_schema_history SET checksum=1874992688 WHERE version='116'")
    sql("BEGIN;" + (M / "V117__knowledge_signed_execution.sql").read_text() + "COMMIT;", OWNER)
    sql("INSERT INTO flyway_schema_history(version,success,installed_by,script) VALUES"
        "('117',true,'safeai_migrator','V117__knowledge_signed_execution.sql');")
    assert sql("SELECT * FROM knowledge_guard.mode_v117") == ""
    op, token, org, base, doc, actor, q = sql(
        "SELECT d.id,d.lease_token,d.organization_id,d.knowledge_base_id,d.document_id,"
        "d.requested_by_user_id,x.id FROM knowledge_document_deletions_v78 d,erasure_requests_v103 x").split("|")
    now = int(time.time())
    n = str(uuid4())
    args = f"'{op}','{q}','{n}',{now},{now+240}"
    plan = sql(f"SELECT knowledge_guard.plan({args});", VERIFIER)
    pins = {}
    for name in ("issuer", "approver"):
        run("openssl", "genpkey", "-algorithm", "Ed25519", "-out", tmp / name)
        pins[name] = run("openssl", "pkey", "-in", tmp / name, "-pubout").splitlines()[1]
    cfg = dict(deployment="isolated", key="knowledge", version=1, revision=1, **pins)
    trust = f"INSERT INTO knowledge_guard.trust_v116 VALUES(1,'isolated','knowledge',1,'{pins['issuer']}','{pins['approver']}',true);"
    sql(trust, OWNER)
    # Before activation, signed workers cannot reserve or claim. No automatic production cutover.
    reserve = f"SELECT knowledge_guard.reserve_v117('{op}','{token}',true);"
    recheck = reserve.replace("true", "false")
    finish = f"SELECT knowledge_guard.finish_v117('{op}','{token}');"
    eligible = f"SELECT knowledge_guard.ready_v117('{op}');"
    assert sql(eligible, WORKER) == "f"
    for role in ("safeai_app", VERIFIER):
        sql(reserve, role, "permission denied")
        sql(finish, role, "permission denied")
    sql("SELECT * FROM knowledge_guard.execution_v117;", WORKER, "permission denied")
    msg = independent.canonical(cfg, plan.encode())
    def sign(name, data):
        (tmp/"sign-input").write_bytes(data)
        run("openssl","pkeyutl","-sign","-rawin","-inkey",tmp/name,
            "-in",tmp/"sign-input","-out",tmp/"sign-output")
        return (tmp/"sign-output").read_bytes().hex()

    approval = sign("approver", independent.approval_bytes(msg))
    signature = sign("issuer", msg)
    record = (f"SELECT knowledge_guard.record_v116({args},'{msg.decode()}',decode('{approval}','hex'),")
    sql(record+"NULL);", VERIFIER)
    sql(record+f"decode('{signature}','hex'));", VERIFIER)
    assert sql(eligible, WORKER) == "f"
    sql(reserve, WORKER, "Signed mode")
    sql("INSERT INTO knowledge_guard.mode_v117(deployment,activation_id) VALUES('isolated',gen_random_uuid())", WORKER, "permission denied")
    sql("INSERT INTO knowledge_guard.mode_v117(deployment,activation_id) VALUES('isolated',gen_random_uuid())", OWNER)
    sql("UPDATE knowledge_guard.mode_v117 SET deployment='other'", OWNER, "history is immutable")
    assert sql(eligible, WORKER) == "t"

    # Preexisting legacy reservation and signed execution cannot share a tenant.
    sql(f"SELECT knowledge_guard.register({args},'{plan}',decode('{signature}','hex'));", VERIFIER, "LAB disabled")
    # Local destructive SQL fails even with a live worker lease until the signed check.
    local = (f"SELECT set_config('safeai.knowledge.erasure_operation','{op}',true);"
             f"SELECT set_config('safeai.knowledge.erasure_token','{token}',true);"
             f"DELETE FROM public.knowledge_documents WHERE id='{doc}';")
    sql("BEGIN;"+local+"COMMIT;", WORKER, "Signed transaction required")
    hold = f"INSERT INTO public.erasure_review_holds_v105 VALUES('{q}','{org}',null);"
    sql("BEGIN;"+hold+"ROLLBACK;")  # Before durable reservation, hold can be established.
    sql("BEGIN;"+reserve+recheck+"ROLLBACK;", WORKER, "uncommitted")
    assert sql(eligible, WORKER) == "t"
    sql("BEGIN;"+reserve+"ROLLBACK;", WORKER)
    assert sql(eligible, WORKER) == "t"

    # Observe lock conflict in another session before the transaction commits.
    with subprocess.Popen(["psql","-XqAtw","-v","ON_ERROR_STOP=1"], text=True,
                          env=dict(env,PGUSER=WORKER), stdin=subprocess.PIPE, stdout=subprocess.PIPE) as tx:
        try:
            tx.stdin.write("BEGIN;"+reserve+"SELECT 'locked';\n")
            tx.stdin.flush()
            envelope = tx.stdout.readline().strip()
            assert tx.stdout.readline().strip() == "locked"
            sql("SET lock_timeout='200ms';"+hold, deny="lock timeout")
            sql("SET lock_timeout='200ms';"+reserve, WORKER, "lock timeout")
            tx.stdin.write("COMMIT; SELECT 'committed';\n")
            tx.stdin.flush()
            assert tx.stdout.readline().strip() == "committed"
        finally:
            tx.stdin.close()
            tx.wait(timeout=10)
    assert envelope == msg.decode()+"|"+approval+"|"+signature
    assert sql(eligible, WORKER) == "f"
    sql(hold, deny="KNOWLEDGE_SIGNED_ERASURE_IN_FLIGHT_HOLD_NOT_APPLIED")
    sql(reserve, WORKER, "Pending signed execution")
    sql(f"SELECT knowledge_guard.reserve_v117('{op}','{uuid4()}',false)", WORKER, "no rows")
    sql(finish, WORKER, "Missing current transaction")
    sql("BEGIN;"+recheck+local+"ROLLBACK;", WORKER)
    assert sql(f"SELECT count(*) FROM public.knowledge_documents WHERE id='{doc}'") == "1"
    sql(local, WORKER, "Signed transaction required")

    # Actual production Java verifier rejects every modified field and both modified signatures.
    source = ROOT.parents[1]/"backend/src/main/java/ru/safeai/gateway/knowledge/service/KnowledgeSignedPermit.java"
    classes = tmp/"classes"
    classes.mkdir()
    run("javac","-d",classes,source,ROOT/"KnowledgeSignatureDrill.java")
    file = tmp/"envelope"
    command = ["java","-cp",classes,"ru.safeai.gateway.knowledge.service.KnowledgeSignatureDrill",
               file,op,org,base,doc,actor,"7","isolated","knowledge","1","1",pins["issuer"],pins["approver"],str(now)]
    file.write_text(envelope)
    run(*command)
    for i in range(28):
        fields = envelope.split("|")
        fields[i] += "1"
        file.write_text("|".join(fields))
        run(*command, deny="KNOWLEDGE_SIGNED_PERMIT_REJECTED")
    file.write_text(envelope)
    run(*command[:-1], str(now+240), deny="KNOWLEDGE_SIGNED_PERMIT_REJECTED")
    sql("BEGIN;"+trust.replace("VALUES(1,", "VALUES(2,").replace(",true);",",false);")+
        "SET SESSION AUTHORIZATION safeai_knowledge_erasure_worker;"+recheck, "postgres", "Signed mode")
    sql("BEGIN; ALTER DATABASE postgres SET safeai.knowledge_restore='pending';"
        "SET SESSION AUTHORIZATION safeai_knowledge_erasure_worker;"+recheck, deny="Invalid execution context")
    # The actual finishing path requires the exact Tx which checked the reservation.
    done = f"""UPDATE public.knowledge_document_deletions_v78 SET state='DELETED' WHERE id='{op}';
      INSERT INTO public.knowledge_erasure_commit_outbox_v89 VALUES('{op}','{org}','{base}','{doc}','{actor}',7);"""
    sql("BEGIN;"+done+"ROLLBACK;",WORKER,"Signed transaction required")
    sql("BEGIN;"+recheck+local+done+finish+"ROLLBACK;", WORKER)
    assert sql(f"SELECT signed_active FROM knowledge_guard.fence WHERE tenant='{org}'")==op
    sql("BEGIN;"+recheck+local+done+finish+"COMMIT;", WORKER)
    assert sql(f"SELECT count(*) FROM knowledge_guard.execution_v117 WHERE op='{op}' AND completed_at IS NOT NULL")=="1"
    assert sql(f"SELECT signed_active IS NULL FROM knowledge_guard.fence WHERE tenant='{org}'")=="t"
    sql(hold)
    assert sql(f"SELECT count(*) FROM public.erasure_review_holds_v105 WHERE organization_id='{org}'")=="1"
    sql(recheck, WORKER, "no rows")
    sql("BEGIN; ALTER TRIGGER guard_signed_fence_v117 ON knowledge_guard.fence RENAME TO altered;"
        "SELECT knowledge_guard.assert_catalog_v116();", OWNER, "catalog drift")
    import replica_audit
    assert sql("SET search_path=pg_catalog,pg_temp;"+replica_audit.CATALOG_V117) == replica_audit.CATALOG_PIN_V117
    assert sql(replica_audit.GUARD) == replica_audit.GUARD_PIN_V117
    assert sql(replica_audit.INTEGRITY_V117) == "t"
    before = replica_audit.digest_lines(sql(replica_audit.EXECUTION_V117).splitlines())
    dump = tmp/"v117.dump"
    run("pg_dump","-Fc","-f",dump)
    sql("CREATE DATABASE v117_restore")
    env["PGDATABASE"] = "v117_restore"
    try:
        run("pg_restore","-e","-d","v117_restore",dump)
        sql("SELECT knowledge_guard.assert_catalog_v116()", OWNER)
        assert sql("SET search_path=pg_catalog,pg_temp;"+replica_audit.CATALOG_V117) == replica_audit.CATALOG_PIN_V117
        assert sql(replica_audit.INTEGRITY_V117) == "t"
        assert replica_audit.digest_lines(sql(replica_audit.EXECUTION_V117).splitlines()) == before
    finally:
        env["PGDATABASE"] = "postgres"
    print("V117 signed execution history survived pg_dump/pg_restore", flush=True)
    print("V117 real PostgreSQL, commit/rollback, concurrent hold, Java dual signature and replay PASS", flush=True)
