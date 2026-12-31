-- SafeAI-Desk/backend/src/main/resources/db/migration/V119__account_integration.sql
-- API подготовки, сверка и контроль исполнителя. Активация отсутствует.
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='90s';
DO $pre$
BEGIN
 IF current_user<>'safeai_migrator' OR session_user<>current_user OR account_guard.catalog_ok() IS NOT TRUE
 OR NOT EXISTS(SELECT FROM public.flyway_schema_history WHERE version='118' AND success
    AND checksum=-1410523924 AND installed_by=current_user AND script='V118__account_lifecycle.sql')
 OR EXISTS(SELECT FROM public.flyway_schema_history WHERE version='119')
 OR EXISTS(SELECT FROM account_guard.activation) OR EXISTS(SELECT FROM account_guard.plan)
 OR NOT EXISTS(SELECT FROM pg_namespace WHERE nspname='account_flow' AND nspowner=current_user::regrole)
 OR EXISTS(SELECT FROM pg_type WHERE typnamespace='account_flow'::regnamespace)
 OR EXISTS(SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) g
           WHERE n.nspname='account_flow' AND g.grantee<>n.nspowner)
 OR EXISTS(SELECT FROM pg_class WHERE relnamespace='account_flow'::regnamespace)
 OR EXISTS(SELECT FROM pg_proc WHERE pronamespace='account_flow'::regnamespace)
 OR EXISTS(SELECT FROM pg_roles WHERE rolname IN ('safeai_account_api','safeai_account_verifier',
 'safeai_account_worker','safeai_account_dispatch') AND rolcanlogin)
 THEN RAISE EXCEPTION 'R66 requires unactivated V118 and private account_flow'; END IF;
END $pre$;
-- Сохраняем неизменяемый предыдущий отпечаток. Не отключаем триггеры.
ALTER TABLE account_guard.seal RENAME TO seal_v118;
CREATE TABLE account_guard.seal (singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
 digest bytea NOT NULL CHECK(octet_length(digest)=32));
CREATE TRIGGER freeze_seal BEFORE UPDATE OR DELETE OR TRUNCATE ON account_guard.seal
 FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
REVOKE ALL ON account_guard.seal FROM PUBLIC;
-- Отпечаток включает также новую схему и её права.
CREATE OR REPLACE FUNCTION account_guard.catalog_digest() RETURNS bytea LANGUAGE sql STABLE
 SET search_path=pg_catalog,pg_temp AS $$
 WITH ns AS (SELECT * FROM pg_namespace WHERE nspname IN ('account_guard','account_flow')),
 rel AS (SELECT c.* FROM pg_class c JOIN ns n ON c.relnamespace=n.oid WHERE c.relkind IN ('r','p','v','m','f','S')),
 fn AS (SELECT p.* FROM pg_proc p JOIN ns n ON p.pronamespace=n.oid),
 inventory(v) AS (
 SELECT jsonb_build_array('namespace',nspname,nspowner::regrole::text) FROM ns
 UNION ALL SELECT jsonb_build_array('table',relnamespace::regnamespace::text,relname,relowner::regrole::text,relkind,relpersistence,relrowsecurity,relforcerowsecurity) FROM rel
 UNION ALL SELECT jsonb_build_array('column',relname,a.attname,a.attnum,format_type(a.atttypid,a.atttypmod),
    a.attnotnull,a.attidentity,a.attgenerated,pg_get_expr(d.adbin,d.adrelid))
 FROM rel c JOIN pg_attribute a ON a.attrelid=c.oid LEFT JOIN pg_attrdef d ON d.adrelid=c.oid AND d.adnum=a.attnum
 WHERE a.attnum>0 AND NOT a.attisdropped
 UNION ALL SELECT jsonb_build_array('constraint',relname,k.conname,k.convalidated,pg_get_constraintdef(k.oid))
 FROM rel c JOIN pg_constraint k ON k.conrelid=c.oid
 UNION ALL SELECT jsonb_build_array('index',relname,i.indisvalid,i.indisready,pg_get_indexdef(i.indexrelid))
 FROM rel c JOIN pg_index i ON i.indrelid=c.oid
 UNION ALL SELECT jsonb_build_array('trigger',relname,t.tgenabled,pg_get_triggerdef(t.oid))
 FROM rel c JOIN pg_trigger t ON t.tgrelid=c.oid WHERE NOT t.tgisinternal
 UNION ALL SELECT jsonb_build_array('fk',relname,t.tgenabled,count(*)) FROM rel c
 JOIN pg_trigger t ON t.tgrelid=c.oid WHERE t.tgisinternal GROUP BY relname,t.tgenabled
 UNION ALL SELECT jsonb_build_array('rule',relname,pg_get_ruledef(w.oid)) FROM rel c JOIN pg_rewrite w ON w.ev_class=c.oid
 UNION ALL SELECT jsonb_build_array('function',oid::regprocedure::text,proowner::regrole::text,pg_get_functiondef(oid)) FROM fn
 UNION ALL SELECT jsonb_build_array('type',n.nspname,t.typname,t.typtype,t.typowner::regrole::text)
 FROM pg_type t JOIN ns n ON n.oid=t.typnamespace
 UNION ALL SELECT jsonb_build_array('policy',c.relname,p.polname,p.polcmd,p.polpermissive,
   pg_get_expr(p.polqual,c.oid),pg_get_expr(p.polwithcheck,c.oid))
 FROM pg_policy p JOIN rel c ON c.oid=p.polrelid
 UNION ALL SELECT jsonb_build_array('acl',obj,x.grantee::regrole::text,x.grantor::regrole::text,x.privilege_type,x.is_grantable)
 FROM (
 SELECT 'schema:'||nspname obj,nspacl acl FROM ns
 UNION ALL SELECT 'table:'||relname,coalesce(relacl,acldefault('r',relowner)) FROM rel
 UNION ALL SELECT 'column:'||relname||'.'||a.attname,a.attacl FROM rel c JOIN pg_attribute a ON a.attrelid=c.oid
 UNION ALL SELECT 'function:'||oid::regprocedure::text,coalesce(proacl,acldefault('f',proowner)) FROM fn
 ) a CROSS JOIN LATERAL aclexplode(a.acl) x
 )
 SELECT sha256(convert_to(jsonb_agg(v ORDER BY v::text COLLATE "C")::text,'UTF8')) FROM inventory
$$;

-- Явная версия снимка. Множества зависимостей защищены от фантомных вставок.
CREATE OR REPLACE FUNCTION account_guard.snapshot(q uuid, org uuid, u uuid, s uuid, r uuid)
RETURNS jsonb LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
DECLARE item record; result jsonb; part jsonb;
BEGIN
 IF NOT account_guard.active() OR current_setting('transaction_isolation')<>'read committed'
    OR q IS NULL OR org IS NULL OR u IS NULL OR s IS NULL OR r IS NULL OR u=s OR u=r OR s=r
 THEN RAISE EXCEPTION 'R6_CONTEXT'; END IF;
 PERFORM pg_advisory_xact_lock(hashtextextended(org::text,6602));
 PERFORM 1 FROM public.organizations WHERE id=org FOR UPDATE;
 PERFORM 1 FROM public.users WHERE id IN (u,s,r) ORDER BY id FOR UPDATE;
 PERFORM 1 FROM account_guard.identity_map WHERE tenant=org AND actor IN (u,s,r) ORDER BY actor FOR SHARE;
 LOCK TABLE public.user_roles,
 public.roles, public.erasure_requests_v103, public.erasure_reviews_v105, public.erasure_review_events_v105,
 public.erasure_review_authorities_v105, public.erasure_review_holds_v105, public.chat_retention_holds_v86,
 public.chat_sessions, public.chat_messages, public.chat_turns, public.knowledge_bases,
 public.knowledge_base_memberships, public.refresh_tokens, public.usage_export_jobs,
 public.knowledge_document_versions, public.knowledge_document_chunks, public.knowledge_answer_citations,
 public.knowledge_answer_passports, public.knowledge_retrieval_hits, public.knowledge_retrieval_runs,
 public.knowledge_rag_execution_permits_v85, public.erasure_execution_epochs_v106 IN SHARE ROW EXCLUSIVE MODE;
 IF NOT EXISTS (
  SELECT FROM public.erasure_requests_v103 a JOIN public.erasure_reviews_v105 b
   ON (b.request_id,b.organization_id)=(a.id,a.organization_id)
  JOIN public.erasure_review_events_v105 e ON (e.request_id,e.organization_id,e.review_version)=(a.id,org,b.review_version)
  JOIN public.users t ON t.id=u AND t.organization_id=org
  WHERE a.id=q AND a.organization_id=org AND a.resource_type='USER_ACCOUNT'
    AND a.operation='DELETE_ACCOUNT' AND a.scope='PERSONAL_DATA_AND_ACCESS' AND a.state='SUBMITTED'
    AND a.requested_by_user_id=u AND a.resource_id=u AND a.expected_resource_version=t.version
    AND b.requester_user_id=u AND b.review_state='APPROVED_REVIEW_ONLY'
    AND b.updated_by_user_id=r AND b.last_event_code=b.review_state
    AND e.event_code=b.review_state AND e.actor_user_id=r)
 OR NOT EXISTS (SELECT FROM public.erasure_review_authorities_v105 WHERE organization_id=org
    AND user_id=r AND authority='REVIEW' AND enabled)
 OR NOT EXISTS (SELECT FROM public.organizations WHERE id=org AND enabled)
 OR (SELECT count(*) FROM account_guard.identity_map WHERE tenant=org AND actor IN(u,s,r) AND issuer=(SELECT issuer FROM account_guard.activation))<>3
 THEN RAISE EXCEPTION 'R6_REVIEW'; END IF;
 -- Преемник уже должен быть администратором. Роли не повышаются.
 IF (SELECT count(*) FROM (
   SELECT t.id FROM public.users t JOIN public.user_roles ur ON ur.user_id=t.id
   JOIN public.roles z ON z.id=ur.role_id
   WHERE t.organization_id=org AND t.enabled AND t.id IN(u,s,r)
   GROUP BY t.id HAVING count(*)=1 AND bool_and(z.name='ADMIN' OR (t.id<>s AND z.name='USER'))
 ) valid)<>3 THEN RAISE EXCEPTION 'R6_SUCCESSION'; END IF;
 IF EXISTS (SELECT FROM public.erasure_review_holds_v105 WHERE organization_id=org AND released_at IS NULL)
 OR EXISTS (SELECT FROM public.chat_retention_holds_v86 WHERE organization_id=org AND released_at IS NULL)
 THEN RAISE EXCEPTION 'R6_HOLD'; END IF;
 IF EXISTS (SELECT FROM public.chat_sessions c JOIN public.chat_turns t ON t.session_id=c.id
   WHERE c.user_id=u AND (t.state NOT IN ('SUCCEEDED','FAILED') OR t.outcome_ambiguous IS NOT FALSE))
 OR EXISTS (SELECT FROM public.knowledge_rag_execution_permits_v85 k JOIN public.knowledge_retrieval_runs d
   ON d.id=k.retrieval_run_id WHERE d.user_id=u AND k.state='ACTIVE')
 OR EXISTS (SELECT FROM public.usage_export_jobs WHERE (owner_id=u OR user_id=u) AND state IN ('QUEUED','RUNNING'))
 OR EXISTS (SELECT FROM public.erasure_requests_v103 WHERE resource_type='USER_ACCOUNT'
    AND resource_id IN(s,r) AND state='SUBMITTED')
 OR EXISTS (SELECT FROM public.knowledge_base_memberships m LEFT JOIN public.knowledge_bases b
   ON b.id=m.knowledge_base_id AND b.organization_id=org WHERE m.user_id IN(u,s)
   AND (m.organization_id<>org OR b.lifecycle_state IS DISTINCT FROM 'AVAILABLE'))
 THEN RAISE EXCEPTION 'R6_BUSY'; END IF;
 SELECT jsonb_build_object('deployment',(SELECT deployment FROM account_guard.activation),'bindings',
  (SELECT jsonb_agg(jsonb_build_array(actor,issuer,sub) ORDER BY actor) FROM account_guard.identity_map WHERE actor IN(u,s,r)),
  'request',q,'subject',u,'successor',s,'reviewer',r,'tenant',org,
  'review',(SELECT jsonb_build_array(review_version,hold_revision) FROM public.erasure_reviews_v105 WHERE request_id=q),'auth',o.auth_version,'authority',x.authority_epoch,'holds',x.all_holds_epoch,
  'members',(SELECT jsonb_agg(jsonb_build_array(t.id,t.version,t.token_version,z.name) ORDER BY t.id)
    FROM public.users t JOIN public.user_roles ur ON ur.user_id=t.id JOIN public.roles z ON z.id=ur.role_id
    WHERE t.id IN(u,s,r)),
  'bases',(SELECT jsonb_agg(jsonb_build_array(m.knowledge_base_id,m.access_level,b.version)
     ORDER BY m.knowledge_base_id) FROM public.knowledge_base_memberships m
     JOIN public.knowledge_bases b ON b.id=m.knowledge_base_id WHERE m.user_id=u),
  'messages',(SELECT count(*) FROM public.chat_messages m JOIN public.chat_sessions c ON c.id=m.session_id
    WHERE c.user_id=u AND c.organization_id=org),
  'derived',(SELECT jsonb_object_agg(kind, jsonb_build_array(total,pin)) FROM (
    SELECT kind,count(*) total,encode(sha256(convert_to(string_agg(locator,',' ORDER BY locator),'UTF8')),'hex') pin
    FROM (
      SELECT 'chunks' kind,c.xmin::text||c.ctid::text locator FROM public.knowledge_document_chunks c
      JOIN public.knowledge_document_versions v ON v.id=c.document_version_id
      WHERE v.created_by_user_id=u AND v.organization_id=org AND c.organization_id=org
      UNION ALL SELECT 'hits',h.xmin::text||h.ctid::text FROM public.knowledge_retrieval_hits h
      JOIN public.knowledge_retrieval_runs d ON d.id=h.retrieval_run_id
      WHERE d.user_id=u AND d.organization_id=org AND h.organization_id=org
      UNION ALL SELECT 'citations',c.xmin::text||c.ctid::text FROM public.knowledge_answer_citations c
      JOIN public.knowledge_answer_passports d ON d.id=c.answer_passport_id
      WHERE d.user_id=u AND d.organization_id=org AND c.organization_id=org
      UNION ALL SELECT 'messages',m.xmin::text||m.ctid::text FROM public.chat_messages m
      JOIN public.chat_sessions d ON d.id=m.session_id WHERE d.user_id=u AND d.organization_id=org
    ) links GROUP BY kind) grouped),
  'dependencies','{}'::jsonb) INTO STRICT result
 FROM public.organizations o CROSS JOIN public.erasure_execution_epochs_v106 x WHERE o.id=org AND x.singleton;
 -- Прямые UUID-ссылки, включая исторические без FK. В журнал не попадают тексты и токены.
 -- xmin и ctid делают план недействительным даже при замене одной строки другой с тем же числом записей.
 FOR item IN
   SELECT DISTINCT c.relname,a.attname FROM pg_class c JOIN pg_attribute a ON a.attrelid=c.oid
   WHERE c.relnamespace='public'::regnamespace AND c.relkind='r' AND NOT a.attisdropped
     AND a.atttypid='uuid'::regtype AND (a.attname ~ '(^|_)user_id$|^(owner|actor|subject|requester)_id$'
       OR EXISTS (SELECT FROM pg_constraint k WHERE k.conrelid=c.oid AND k.contype='f'
         AND k.confrelid='public.users'::regclass AND k.confkey[array_position(k.conkey,a.attnum)]=(
           SELECT attnum FROM pg_attribute WHERE attrelid=k.confrelid AND attname='id')))
   ORDER BY 1,2
 LOOP
   EXECUTE format('LOCK TABLE public.%I IN SHARE ROW EXCLUSIVE MODE',item.relname);
   EXECUTE format('SELECT jsonb_build_array(count(*),encode(sha256(convert_to(coalesce(
      string_agg(xmin::text||ctid::text,'','' ORDER BY ctid),''''),''UTF8'')),''hex''))
      FROM public.%I WHERE %I=$1',item.relname,item.attname) INTO part USING u;
   result:=jsonb_set(result,ARRAY['dependencies',item.relname||'.'||item.attname],part);
 END LOOP;
 RETURN result;
END $$;

REVOKE ALL ON SCHEMA account_flow FROM PUBLIC;
CREATE FUNCTION account_flow.options(org uuid,u uuid) RETURNS jsonb
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 WITH mine AS (
 SELECT q.id,q.created_at,b.updated_by_user_id AS reviewer FROM public.erasure_requests_v103 q
 JOIN public.erasure_reviews_v105 b ON (b.request_id,b.organization_id)=(q.id,org)
 WHERE q.organization_id=org AND q.resource_id=u AND q.requested_by_user_id=u
 AND q.resource_type='USER_ACCOUNT' AND q.operation='DELETE_ACCOUNT' AND q.state='SUBMITTED'
 AND q.scope='PERSONAL_DATA_AND_ACCESS' AND NOT EXISTS(SELECT FROM account_guard.receipt WHERE request_id=q.id)
 AND b.review_state='APPROVED_REVIEW_ONLY' AND b.updated_by_user_id<>u
 ORDER BY q.created_at DESC LIMIT 50),
 admins AS (
 SELECT a.id,a.email FROM public.users a JOIN account_guard.identity_map i ON i.actor=a.id AND i.tenant=org
 WHERE a.organization_id=org AND a.enabled AND a.id<>u AND EXISTS(SELECT FROM mine WHERE reviewer<>a.id)
 AND (SELECT array_agg(r.name::text) FROM public.user_roles x JOIN public.roles r ON r.id=x.role_id
      WHERE x.user_id=a.id)=ARRAY['ADMIN'] ORDER BY a.email LIMIT 100),
 plans AS (
 SELECT p.id,a.email,p.expires_at FROM account_guard.plan p JOIN public.users a ON a.id=p.subject AND a.organization_id=org
 WHERE p.tenant=org AND u IN(p.subject,p.successor,p.reviewer)
 ORDER BY p.expires_at DESC LIMIT 100)
 SELECT jsonb_build_object(
 'requests',coalesce((SELECT jsonb_agg(jsonb_build_object('id',id,'label','Заявка от '||to_char(created_at AT TIME ZONE 'UTC','DD.MM.YYYY HH24:MI:SS')||' UTC') ORDER BY created_at DESC) FROM mine),'[]'),
 'admins',coalesce((SELECT jsonb_agg(jsonb_build_object('id',id,'label',email) ORDER BY email) FROM admins),'[]'),
 'plans',coalesce((SELECT jsonb_agg(jsonb_build_object('id',id,'label',email||' · '||to_char(expires_at AT TIME ZONE 'UTC','DD.MM.YYYY HH24:MI:SS')||' UTC') ORDER BY expires_at DESC) FROM plans),'[]'))
 WHERE account_guard.active() AND EXISTS(SELECT FROM public.users WHERE id=u AND organization_id=org AND enabled)
$$;
CREATE FUNCTION account_flow.details(p uuid,org uuid,u uuid) RETURNS jsonb
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT account_guard.inspect(p,org,u)||jsonb_build_object('ownerName',a.email,'nextName',b.email,'reviewName',c.email,
 'canApprove',u IN(x.successor,x.reviewer) AND x.expires_at>clock_timestamp()
 AND NOT EXISTS(SELECT FROM account_guard.receipt WHERE request_id=x.request_id)
 AND NOT EXISTS(SELECT FROM public.erasure_review_holds_v105 WHERE organization_id=org AND released_at IS NULL)
 AND NOT EXISTS(SELECT FROM public.chat_retention_holds_v86 WHERE organization_id=org AND released_at IS NULL) AND NOT EXISTS(SELECT FROM account_guard.consent WHERE plan_id=p AND actor=u))
 FROM account_guard.plan x JOIN public.users a ON a.id=x.subject AND a.organization_id=org
 JOIN public.users b ON b.id=x.successor AND b.organization_id=org
 JOIN public.users c ON c.id=x.reviewer AND c.organization_id=org
 WHERE x.id=p AND x.tenant=org AND u IN(x.successor,x.reviewer,x.subject)
$$;
CREATE FUNCTION account_flow.open_plan(q uuid,org uuid,u uuid,s uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
DECLARE r uuid; a account_guard.plan;
BEGIN
 IF NOT account_guard.active() OR s IS NULL THEN RAISE EXCEPTION 'R66_INACTIVE'; END IF;
 PERFORM pg_advisory_xact_lock(hashtextextended(q::text,6601));
 SELECT b.updated_by_user_id INTO STRICT r FROM public.erasure_requests_v103 x
 JOIN public.erasure_reviews_v105 b ON b.request_id=x.id AND b.organization_id=org
 WHERE x.id=q AND x.organization_id=org AND x.requested_by_user_id=u AND x.resource_id=u
 AND x.resource_type='USER_ACCOUNT' AND x.operation='DELETE_ACCOUNT' AND x.scope='PERSONAL_DATA_AND_ACCESS' AND x.state='SUBMITTED' AND b.review_state='APPROVED_REVIEW_ONLY';
 IF EXISTS(SELECT FROM account_guard.receipt WHERE request_id=q) THEN RAISE EXCEPTION 'R6_SPENT'; END IF;
 SELECT * INTO a FROM account_guard.plan WHERE request_id=q AND expires_at>clock_timestamp() ORDER BY expires_at DESC LIMIT 1;
 IF FOUND THEN
   IF (a.tenant,a.subject,a.successor,a.reviewer) IS DISTINCT FROM (org,u,s,r)
      OR a.inventory IS DISTINCT FROM account_guard.snapshot(q,org,u,s,r) THEN RAISE EXCEPTION 'R66_CONFLICT'; END IF;
   IF a.expires_at<=clock_timestamp() THEN RAISE EXCEPTION 'R6_STALE'; END IF;
  RETURN a.id;
 END IF;
 RETURN account_guard.propose(q,org,u,s,r);
END $$;
CREATE FUNCTION account_flow.evidence(p uuid) RETURNS TABLE(deployment uuid,binding text)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET bytea_output=hex AS $$
 SELECT m.deployment,encode(sha256(convert_to(jsonb_build_array(m.deployment,p,x.tenant,x.subject,x.successor,x.reviewer,
 j.issuer,j.sub,to_jsonb(r)-'prepared_at',encode(sha256(convert_to(x.inventory::text,'UTF8')),'hex'),
 (SELECT jsonb_agg(to_jsonb(c)-'tx'-'recorded_at' ORDER BY actor) FROM account_guard.consent c WHERE c.plan_id=p))::text,'UTF8')),'hex')
 FROM account_guard.plan x JOIN account_guard.receipt r ON r.plan_id=x.id AND r.request_id=x.request_id
 JOIN account_guard.logout_job j ON j.plan_id=x.id
 JOIN account_guard.identity_map i ON i.tenant=x.tenant AND i.actor=x.subject AND (i.issuer,i.sub)=(j.issuer,j.sub)
 JOIN account_guard.activation m ON m.issuer=j.issuer
 JOIN public.users t ON t.id=x.subject AND t.organization_id=x.tenant AND NOT t.enabled
 WHERE x.id=p AND account_guard.catalog_ok()
 AND x.inventory->>'deployment'=m.deployment::text
 AND NOT EXISTS(SELECT FROM public.erasure_review_authorities_v105 WHERE user_id=x.subject AND enabled)
 AND (SELECT count(*) FROM account_guard.consent WHERE plan_id=p)=2
 AND NOT EXISTS(
  SELECT FROM account_guard.consent c LEFT JOIN account_guard.identity_map b
   ON (b.actor,b.tenant,b.issuer)=(c.actor,x.tenant,m.issuer)
  WHERE c.plan_id=p AND (b.sub IS NULL OR c.payload IS DISTINCT FROM
    concat_ws('|','SAFEAI-R6-1',m.deployment,m.key_version,p,x.tenant,c.actor,b.sub,x.request_id,
       x.subject,x.successor,x.reviewer,extract(epoch FROM x.expires_at)::bigint,
       encode(sha256(convert_to(x.inventory::text,'UTF8')),'hex'))))
 AND NOT EXISTS(SELECT FROM public.refresh_tokens WHERE user_id=x.subject AND revoked_at IS NULL)
 AND NOT EXISTS(SELECT FROM public.knowledge_base_memberships WHERE user_id=x.subject)
 AND (SELECT count(*) FROM account_guard.consent WHERE plan_id=p AND actor IN(x.successor,x.reviewer))=2
$$;
CREATE FUNCTION account_flow.dispatch_binding(p uuid,l uuid) RETURNS TABLE(deployment uuid,binding text)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT e.* FROM account_flow.evidence(p) e JOIN account_guard.logout_job j ON j.plan_id=p
 WHERE j.lease=l AND j.retry_at>clock_timestamp()+interval '10 seconds' AND account_guard.active()
 AND NOT EXISTS(SELECT FROM account_guard.logout_ack WHERE plan_id=p)
$$;
CREATE FUNCTION account_flow.completed(p uuid,d uuid) RETURNS boolean
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT account_guard.active() AND EXISTS(SELECT FROM account_flow.evidence(p) WHERE deployment=d)
$$;
-- Повторная сверка под блокировкой задания. Старый ACK диспетчеру недоступен.
CREATE FUNCTION account_flow.confirm_logout(p uuid,l uuid,expected text) RETURNS void
 LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
BEGIN
 PERFORM 1 FROM account_guard.logout_job WHERE plan_id=p AND lease=l FOR UPDATE;
 IF NOT FOUND OR expected IS NULL OR expected !~ '^[0-9a-f]{64}$'
 THEN RAISE EXCEPTION 'R6_FENCED'; END IF;
 PERFORM 1 FROM public.users t JOIN account_guard.plan a ON a.subject=t.id AND a.tenant=t.organization_id
 WHERE a.id=p AND NOT t.enabled FOR UPDATE OF t;
 IF NOT FOUND OR expected IS DISTINCT FROM (SELECT e.binding FROM account_flow.dispatch_binding(p,l) e)
 THEN RAISE EXCEPTION 'R6_FENCED'; END IF;
 PERFORM account_guard.ack_logout(p,l);
END $$;
REVOKE EXECUTE ON FUNCTION account_guard.ack_logout(uuid,uuid) FROM safeai_account_dispatch;
REVOKE EXECUTE ON FUNCTION account_guard.inspect(uuid,uuid,uuid) FROM safeai_account_api;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA account_flow FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION account_guard.propose(uuid,uuid,uuid,uuid,uuid) FROM safeai_account_api;
DO $$ BEGIN
 IF EXISTS(SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) g
 WHERE p.pronamespace='account_flow'::regnamespace AND g.grantee<>p.proowner)
 OR EXISTS(SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) g
 WHERE n.nspname='account_flow' AND g.grantee<>n.nspowner) THEN RAISE EXCEPTION 'R66 grants'; END IF;
END $$;
GRANT USAGE ON SCHEMA account_flow TO safeai_account_api,safeai_account_dispatch,safeai_account_worker;
GRANT EXECUTE ON FUNCTION account_flow.completed(uuid,uuid) TO safeai_account_worker;
GRANT EXECUTE ON FUNCTION account_flow.open_plan(uuid,uuid,uuid,uuid),account_flow.options(uuid,uuid),
 account_flow.details(uuid,uuid,uuid) TO safeai_account_api;
GRANT EXECUTE ON FUNCTION account_flow.dispatch_binding(uuid,uuid),account_flow.confirm_logout(uuid,uuid,text) TO safeai_account_dispatch;
DO $post$
BEGIN
 IF EXISTS(SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) g
 WHERE c.oid='account_guard.seal'::regclass AND g.grantee<>c.relowner) THEN RAISE EXCEPTION 'Unexpected seal ACL'; END IF;
 INSERT INTO account_guard.seal(digest) SELECT account_guard.catalog_digest();
 IF account_guard.catalog_ok() IS NOT TRUE OR account_guard.active() IS NOT FALSE
 OR has_function_privilege('safeai_account_dispatch','account_guard.ack_logout(uuid,uuid)','EXECUTE')
 OR has_function_privilege('safeai_account_api','account_guard.inspect(uuid,uuid,uuid)','EXECUTE')
 OR has_schema_privilege('safeai_app','account_flow','USAGE') THEN RAISE EXCEPTION 'R66 catalog'; END IF;
END $post$;
