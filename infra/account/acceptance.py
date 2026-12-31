# SafeAI-Desk/infra/account/acceptance.py
"""Регрессия R6. Только кластер из verify-account-r6.sh."""
import os
import time
import threading
import concurrent.futures
import subprocess
from uuid import uuid4

if os.environ.get("PGDATABASE") != "safeai_r6_disposable" or not os.environ.get("R6_TMP","").startswith("/tmp/safeai-r6."):
    raise RuntimeError("Требуется одноразовый стенд")

PSQL = ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose"]


def statements(*parts: str) -> str:
    """Разделяем готовые команды стенда, включая границы транзакции."""
    return "\n".join(part.rstrip().rstrip(";") + ";" for part in parts)


def sql(statement, role="postgres", *, error=None, expected=None):
    batch = statements(f"SET SESSION AUTHORIZATION {role}", statement)
    result = subprocess.run(PSQL, text=True, input=batch, capture_output=True, timeout=60)
    if error:
        if result.returncode == 0 or error not in result.stderr:
            raise RuntimeError((error, result.stderr))
    elif result.returncode or (expected is not None and result.stdout.strip() != expected):
        raise RuntimeError((expected, result.stdout, result.stderr))
    return result.stdout.strip()


org, u, s, r, other, q, admin, user, base, second, chat = [f"'{uuid4()}'" for _ in range(11)]
sql(f"""
INSERT INTO organizations(id,enabled,auth_version) VALUES({org},true,1);
INSERT INTO users(id,organization_id,enabled,version,token_version,updated_at) SELECT id,{org},true,1,7,now() FROM (VALUES({u}::uuid),({s}),({r}),({other})) t(id);
INSERT INTO roles(id,name) VALUES({admin},'ADMIN'),({user},'USER');
INSERT INTO user_roles(user_id,role_id) VALUES({u},{admin}),({s},{admin}),({r},{user});
INSERT INTO account_guard.identity_map(tenant,actor,issuer,sub)
 SELECT {org},id,'https://id.invalid/realms/r6',gen_random_uuid() FROM users WHERE id IN({u},{s},{r});
INSERT INTO refresh_tokens(id,user_id,revoked_at,revocation_reason) VALUES(gen_random_uuid(),{u},null,null),(gen_random_uuid(),{s},null,null),
 (gen_random_uuid(),{u},now(),'LOGOUT');
INSERT INTO knowledge_bases(id,organization_id,lifecycle_state,version,created_by_user_id) VALUES({base},{org},'AVAILABLE',2,{u}),({second},{org},'AVAILABLE',1,{u});
INSERT INTO knowledge_base_memberships(organization_id,knowledge_base_id,user_id,access_level)
 VALUES({org},{base},{u},'OWNER'),({org},{base},{s},'VIEWER'),({org},{second},{u},'OWNER');
INSERT INTO chat_sessions(id,user_id,organization_id) VALUES({chat},{u},{org});
INSERT INTO chat_messages(session_id) VALUES({chat});
INSERT INTO erasure_requests_v103(id,organization_id,resource_type,operation,scope,state,requested_by_user_id,resource_id,expected_resource_version) VALUES({q},{org},'USER_ACCOUNT','DELETE_ACCOUNT','PERSONAL_DATA_AND_ACCESS','SUBMITTED',{u},{u},1);
INSERT INTO erasure_reviews_v105(request_id,organization_id,requester_user_id,updated_by_user_id,review_version,hold_revision,review_state,last_event_code) VALUES({q},{org},{u},{r},1,0,'APPROVED_REVIEW_ONLY','APPROVED_REVIEW_ONLY');
INSERT INTO erasure_review_events_v105(request_id,organization_id,actor_user_id,review_version,event_code) VALUES({q},{org},{r},1,'APPROVED_REVIEW_ONLY');
INSERT INTO erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES({org},{r},'REVIEW',true),({org},{u},'LEGAL',true);
INSERT INTO erasure_execution_epochs_v106(singleton,authority_epoch,all_holds_epoch) VALUES(true,1,1);
INSERT INTO knowledge_retrieval_runs(id,user_id,organization_id) VALUES({chat},{u},{org});
INSERT INTO historical_link(principal) VALUES({u});
""")
propose = f"SELECT account_guard.propose({q},{org},{u},{s},{r});"
sql(propose, "safeai_account_verifier", error="42501")
sql(propose, "safeai_account_api", error="R6_CONTEXT")
sql("SELECT count(*) FROM account_guard.activation",expected="0")
sql("SELECT account_guard.active()",expected="f")
for db_role in ("safeai_account_api","safeai_account_verifier","safeai_account_worker","safeai_account_dispatch"):
    for table in ("identity_map","plan","consent","receipt","activation","logout_job","logout_ack"):
        sql("SELECT * FROM account_guard."+table,db_role,error="42501")
sql("INSERT INTO account_guard.activation(deployment,issuer,key_version) VALUES(gen_random_uuid(),'https://id.invalid/realms/r6',1)")
sql("ALTER DATABASE safeai_r6_disposable SET safeai.knowledge_restore='pending'")
sql(propose,"safeai_account_api",error="R6_CONTEXT")
sql("ALTER DATABASE safeai_r6_disposable RESET safeai.knowledge_restore")
sql(propose.replace(s, r), "safeai_account_api", error="R6_CONTEXT")
p = "'" + sql(propose, "safeai_account_api") + "'"
inspect = f"account_guard.inspect({p},{org},{u})"
sql(f"SELECT {inspect}->>'owned';", "safeai_account_api", expected="2")
sql(f"SELECT account_guard.inspect({p},{org},{other}) IS NULL", "safeai_account_api", expected="t")
sql(f"SELECT inventory #>> '{{dependencies,historical_link.principal,0}}' FROM account_guard.plan WHERE id={p}", expected="1")
def consent(actor):
    args = f"{p},{org},{actor}"
    body = sql(f"SELECT body FROM account_guard.challenge({args})","safeai_account_verifier")
    signature = subprocess.run(["java","-cp",os.environ["R6_TMP"],"ru.safeai.gateway.erasure.AccountProofDrill"],
        input=body+"|"+actor.strip("'"),text=True,capture_output=True,timeout=10,check=True).stdout
    return f"SELECT account_guard.accept({args},(SELECT body FROM account_guard.challenge({args})),{actor}::text,decode('{signature}','hex'));"
prepare = f"SELECT account_guard.prepare_access({p});"
sql(prepare, "safeai_account_worker", error="R6_CONSENT")
sql(prepare, "safeai_account_verifier", error="42501")
sql("SELECT * FROM account_guard.plan;", "safeai_account_worker", error="42501")
sql(consent(u), "safeai_account_verifier", error="R6_BINDING")
sql(consent(r), "safeai_account_api", error="42501")
sql(consent(r), "safeai_account_verifier")
sql(consent(r), "safeai_account_verifier", error="23505")
sql(prepare, "safeai_account_worker", error="R6_CONSENT")
sql(consent(s), "safeai_account_verifier")
sql(f"SELECT count(*) FROM account_guard.proofs({p})","safeai_account_worker",expected="2")
hold = f"INSERT INTO erasure_review_holds_v105(organization_id,released_at) VALUES({org},NULL);"
for change, code in [
    (hold, "HOLD"),
    (f"INSERT INTO knowledge_retrieval_hits(retrieval_run_id,organization_id) VALUES({chat},{org})", "STALE"),
    (f"INSERT INTO knowledge_rag_execution_permits_v85(retrieval_run_id,organization_id,state) VALUES({chat},{org},'ACTIVE')", "BUSY"),
    (f"INSERT INTO chat_retention_holds_v86(organization_id,released_at) VALUES({org},NULL)", "HOLD"),
    (f"UPDATE users SET organization_id=gen_random_uuid() WHERE id={s}", "SUCCESSION"),
    (f"UPDATE users SET enabled=false WHERE id={s}", "SUCCESSION"),
    (f"UPDATE user_roles SET role_id={user} WHERE user_id={s}", "SUCCESSION"),
    (f"UPDATE roles SET name='SUPER_ADMIN' WHERE id={admin}", "SUCCESSION"),
    (f"UPDATE erasure_review_authorities_v105 SET enabled=false WHERE user_id={r}", "REVIEW"),
    (f"UPDATE erasure_requests_v103 SET state='WITHDRAWN' WHERE id={q}", "REVIEW"),
    (f"INSERT INTO chat_turns(session_id,state,outcome_ambiguous) VALUES({chat},'RUNNING',false)", "BUSY"),
    (f"INSERT INTO usage_export_jobs(owner_id,user_id,state) VALUES({u},NULL,'QUEUED')", "BUSY"),
    (f"UPDATE knowledge_bases SET lifecycle_state='DELETING' WHERE id={base}", "BUSY"),
    (f"UPDATE refresh_tokens SET id=gen_random_uuid() WHERE user_id={u}", "STALE"),
    (f"INSERT INTO knowledge_answer_passports(user_id) VALUES({u})", "STALE"),
    (f"UPDATE users SET token_version=8 WHERE id={r}", "STALE"),
    ("UPDATE erasure_execution_epochs_v106 SET all_holds_epoch=2 WHERE singleton", "STALE"),
]:
    sql(statements("BEGIN", change, "SET SESSION AUTHORIZATION safeai_account_worker", prepare), error="R6_"+code)

# Оба порядка блокировок. Читаем подтверждение сервера до запуска конкурента.
for first, contender in [(hold, statements("SET SESSION AUTHORIZATION safeai_account_worker", prepare)),
                         (statements("SET SESSION AUTHORIZATION safeai_account_worker", prepare), hold)]:
    with subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as tx:
        try:
            if tx.stdin is None or tx.stdout is None:
                raise RuntimeError("Missing psql pipes")
            tx.stdin.write(statements("BEGIN", first, "SELECT 'ready'") + "\n")
            tx.stdin.flush()
            line = tx.stdout.readline()
            if line == "\n":
                line = tx.stdout.readline()
            if line.strip() != "ready":
                raise RuntimeError("transaction failed")
            sql(statements("SET statement_timeout='400ms'", contender), error="57014")
        finally:
            tx.communicate("ROLLBACK;\n", timeout=5)

sql(f"SELECT enabled AND token_version=7 FROM users WHERE id={u}", expected="t")
sql(f"SELECT count(*) FROM knowledge_base_memberships WHERE user_id={u}", expected="2")
sql("SELECT count(*) FROM account_guard.receipt", expected="0")
# Второй администратор подал встречную заявку. Ни одного взаимного разрешения.
q2 = f"'{uuid4()}'"
sql(f"""
INSERT INTO erasure_requests_v103(id,organization_id,resource_type,operation,scope,state,requested_by_user_id,resource_id,expected_resource_version) VALUES({q2},{org},'USER_ACCOUNT','DELETE_ACCOUNT','PERSONAL_DATA_AND_ACCESS','SUBMITTED',{s},{s},1);
INSERT INTO erasure_reviews_v105(request_id,organization_id,requester_user_id,updated_by_user_id,review_version,hold_revision,review_state,last_event_code) VALUES({q2},{org},{s},{r},1,0,'APPROVED_REVIEW_ONLY','APPROVED_REVIEW_ONLY');
INSERT INTO erasure_review_events_v105(request_id,organization_id,actor_user_id,review_version,event_code) VALUES({q2},{org},{r},1,'APPROVED_REVIEW_ONLY');""")
barrier = threading.Barrier(2)
def mutual(statement):
    barrier.wait(timeout=10)
    sql(statement,"safeai_account_api",error="R6_BUSY")
with concurrent.futures.ThreadPoolExecutor(2) as pool:
    list(pool.map(mutual,[propose, f"SELECT account_guard.propose({q2},{org},{s},{u},{r})"]))
sql(f"SELECT count(*) FROM users WHERE id IN({u},{s}) AND enabled",expected="2")
sql(f"UPDATE erasure_requests_v103 SET state='WITHDRAWN' WHERE id={q2}")
# Мультимножество строк на отдельной таблице с FK, без загрязнения основного плана.
sql("BEGIN; CREATE TABLE public.volume_r6(principal uuid REFERENCES public.users(id));"
    f"INSERT INTO volume_r6(principal) SELECT {u} FROM generate_series(1,1000000); ANALYZE volume_r6;"
    f"SELECT account_guard.snapshot({q},{org},{u},{s},{r}) #>> '{{dependencies,volume_r6.principal,0}}';ROLLBACK;",expected="1000000")
# Конкурирующие исполнители видят единственную фиксацию, теряем ответ победителя.
n=50
gate=threading.Barrier(n)
def race(_):
    gate.wait(timeout=15)
    result=subprocess.run(PSQL,input=statements("SET SESSION AUTHORIZATION safeai_account_worker","BEGIN",prepare,"COMMIT"),
        text=True,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE,timeout=30)
    if result.returncode and "R6_SPENT" not in result.stderr:
        raise RuntimeError(result.stderr[:250])
    return result.returncode==0
started=time.monotonic()
with concurrent.futures.ThreadPoolExecutor(n) as pool:
    wins=sum(pool.map(race,range(n)))
if wins!=1:
    raise RuntimeError("single commit required")
print("50 contenders, one commit, seconds",round(time.monotonic()-started,3),flush=True)
sql(prepare, "safeai_account_worker", error="R6_SPENT")
sql(f"""SELECT (SELECT NOT enabled AND token_version=8 AND version=2 FROM users WHERE id={u})
 AND (SELECT count(*) FROM knowledge_base_memberships WHERE user_id={s} AND access_level='OWNER')=2
 AND NOT EXISTS(SELECT FROM knowledge_base_memberships WHERE user_id={u})
 AND NOT EXISTS(SELECT FROM erasure_review_authorities_v105 WHERE user_id={u} AND enabled)
 AND (SELECT count(*) FROM refresh_tokens WHERE user_id={s} AND revoked_at IS NULL)=1
 AND (SELECT count(*) FROM refresh_tokens WHERE user_id={u} AND revocation_reason='LOGOUT')=1
 AND (SELECT count(*) FROM knowledge_bases WHERE created_by_user_id={u})=2
 AND (SELECT count(*) FROM chat_messages)=1
 AND (SELECT owners_transferred=2 AND memberships_removed=2 AND tokens_revoked=1 FROM account_guard.receipt)""", expected="t")
for table in ("receipt","plan","consent"):
    sql(f"TRUNCATE account_guard.{table} CASCADE", "safeai_migrator", error="R6_IMMUTABLE")
print("R6 isolation, consent, hold races, rollback, handover, token revocation and replay PASS")

dispatch = "safeai_account_dispatch"
claim = "SELECT lease FROM account_guard.claim_logout()"
sql(claim,"safeai_account_worker",error="42501")
lease = sql(claim,dispatch)
sql(claim,dispatch,expected="")
sql(f"SELECT account_guard.ack_logout({p},gen_random_uuid())",dispatch,error="R6_FENCED")
sql(f"UPDATE account_guard.logout_job SET sub=gen_random_uuid() WHERE plan_id={p}",error="R6_IMMUTABLE")
# Проверяем настоящее истечение аренды без изменения часов или отключения триггеров.
remaining=float(sql("SELECT extract(epoch FROM retry_at-clock_timestamp()) FROM account_guard.logout_job"))
if not 0 < remaining <= 121:
    raise RuntimeError("lease outside contract")
print("Waiting for real dispatch lease expiry",flush=True)
time.sleep(remaining+0.2)
new = sql(claim,dispatch)
sql(f"SELECT account_guard.ack_logout({p},'{lease}')",dispatch,error="R6_FENCED")
sql(f"SELECT account_guard.ack_logout({p},'{new}')",dispatch)
sql(claim,dispatch,expected="")
sql(f"SELECT account_guard.inspect({p},{org},{s})->>'status'", "safeai_account_api",expected="LOGOUT_CONFIRMED")
print("R6 logout fencing and ACK PASS")

for table in ("identity_map","plan","consent","receipt","activation","logout_ack","seal"):
    # Намеренно проверяем запрет удаления всех строк в одноразовой БД.
    # noinspection SqlWithoutWhere
    for command in (f"UPDATE account_guard.{table} SET ",f"DELETE FROM account_guard.{table}",f"TRUNCATE account_guard.{table} CASCADE"):
        if command.endswith("SET "):
            col=sql(f"SELECT attname FROM pg_attribute WHERE attrelid='account_guard.{table}'::regclass AND attnum=1")
            command+=f"{col}={col}"
        sql(command,"safeai_migrator",error="R6_IMMUTABLE")
for change in (
    "ALTER FUNCTION account_guard.prepare_access(uuid) OWNER TO postgres",
    "ALTER TABLE account_guard.consent DISABLE TRIGGER freeze_consent",
    "DROP TRIGGER freeze_receipt ON account_guard.receipt",
    "GRANT SELECT(proof) ON account_guard.consent TO safeai_account_api",
    "GRANT EXECUTE ON FUNCTION account_guard.prepare_access(uuid) TO PUBLIC",
    "ALTER TABLE account_guard.plan OWNER TO postgres",
    "ALTER ROLE safeai_account_worker CREATEROLE",
    "GRANT safeai_account_dispatch TO safeai_account_api",
    "ALTER FUNCTION account_guard.prepare_access(uuid) RESET search_path",
    "ALTER TABLE account_guard.plan ADD COLUMN extra text",
):
    sql(statements("BEGIN",change,"SELECT account_guard.catalog_ok() OR account_guard.active()","ROLLBACK"),expected="f")
sql("SELECT account_guard.catalog_ok() AND account_guard.active()",expected="t")
print("R6 immutable history and catalog drift PASS")
