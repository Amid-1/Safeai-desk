-- SafeAI-Desk/backend/src/main/resources/db/migration/V118__account_lifecycle.sql
-- Подготовка учётной записи. Схема закрыта, пользовательские данные не удаляются.
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='90s';
DO $$
BEGIN
 IF current_setting('server_version_num')::integer/10000<>16 OR current_user<>'safeai_migrator' OR session_user<>current_user OR NOT EXISTS (
 SELECT FROM public.flyway_schema_history WHERE version='117' AND success AND installed_by=current_user
 AND checksum=1204231153 AND script='V117__knowledge_signed_execution.sql')
 OR EXISTS(SELECT FROM public.flyway_schema_history WHERE version='118')
 OR NOT EXISTS(SELECT FROM pg_namespace WHERE nspname='account_guard' AND nspowner=current_user::regrole)
 OR EXISTS(SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) x
           WHERE n.nspname='account_guard' AND x.grantee<>n.nspowner)
 OR EXISTS(SELECT FROM pg_roles WHERE rolname=current_user AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls OR rolinherit))
 OR EXISTS(SELECT FROM pg_auth_members WHERE current_user::regrole IN(roleid,member))
 OR EXISTS(SELECT FROM pg_class WHERE relnamespace='account_guard'::regnamespace)
 OR EXISTS(SELECT FROM pg_proc WHERE pronamespace='account_guard'::regnamespace)
 OR (SELECT count(*) FROM pg_roles WHERE rolname IN ('safeai_account_api','safeai_account_verifier','safeai_account_worker','safeai_account_dispatch')
 AND NOT (rolsuper OR rolcanlogin OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls OR rolinherit)
 AND NOT EXISTS(SELECT FROM pg_auth_members WHERE roleid=pg_roles.oid OR member=pg_roles.oid))<>4
 THEN RAISE EXCEPTION 'V118 requires reviewed V117 and isolated roles'; END IF;
END $$;
CREATE TABLE account_guard.identity_map (
 tenant uuid NOT NULL, actor uuid PRIMARY KEY, issuer text NOT NULL CHECK(issuer ~ '^https://[^[:space:]|]+/realms/[a-zA-Z0-9_-]+$'),
 sub uuid NOT NULL, UNIQUE(issuer,sub), UNIQUE(tenant,actor)
);
CREATE FUNCTION account_guard.local_oid() RETURNS oid LANGUAGE sql STABLE SET search_path=pg_catalog,pg_temp AS $$
 SELECT oid FROM pg_database WHERE datname=current_database()
$$;
CREATE TABLE account_guard.activation (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton), deployment uuid NOT NULL,
 issuer text NOT NULL, key_version integer NOT NULL CHECK(key_version>0),
 boot timestamptz NOT NULL DEFAULT pg_postmaster_start_time(),
 database_oid oid NOT NULL DEFAULT (account_guard.local_oid())
);
-- Каталог сравнивается по именам и определениям, без нестабильных OID и порядка ACL.
CREATE TABLE account_guard.seal(singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
 digest bytea NOT NULL CHECK(octet_length(digest)=32));
CREATE FUNCTION account_guard.catalog_digest() RETURNS bytea LANGUAGE sql STABLE
 SET search_path=pg_catalog,pg_temp AS $$
 WITH ns AS (SELECT * FROM pg_namespace WHERE nspname='account_guard'),
 rel AS (SELECT c.* FROM pg_class c JOIN ns n ON c.relnamespace=n.oid WHERE c.relkind IN ('r','p','v','m','f','S')),
 fn AS (SELECT p.* FROM pg_proc p JOIN ns n ON p.pronamespace=n.oid),
 inventory(v) AS (
 SELECT jsonb_build_array('namespace',nspowner::regrole::text) FROM ns
 UNION ALL SELECT jsonb_build_array('table',relname,relowner::regrole::text,relkind,relpersistence,relrowsecurity,relforcerowsecurity) FROM rel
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
 UNION ALL SELECT jsonb_build_array('function',proname,proowner::regrole::text,pg_get_functiondef(oid)) FROM fn
 UNION ALL SELECT jsonb_build_array('acl',obj,x.grantee::regrole::text,x.grantor::regrole::text,x.privilege_type,x.is_grantable)
 FROM (
 SELECT 'schema' obj,nspacl acl FROM ns
 UNION ALL SELECT 'table:'||relname,coalesce(relacl,acldefault('r',relowner)) FROM rel
 UNION ALL SELECT 'column:'||relname||'.'||a.attname,a.attacl FROM rel c JOIN pg_attribute a ON a.attrelid=c.oid
 UNION ALL SELECT 'function:'||proname,coalesce(proacl,acldefault('f',proowner)) FROM fn
 ) a CROSS JOIN LATERAL aclexplode(a.acl) x
 )
 SELECT sha256(convert_to(jsonb_agg(v ORDER BY v::text COLLATE "C")::text,'UTF8')) FROM inventory
$$;
CREATE FUNCTION account_guard.catalog_ok() RETURNS boolean LANGUAGE sql STABLE SET search_path=pg_catalog,pg_temp AS $$
 SELECT EXISTS(SELECT FROM account_guard.seal WHERE singleton AND digest=account_guard.catalog_digest())
 AND (SELECT count(*) FROM pg_roles r WHERE rolname IN ('safeai_migrator','safeai_account_worker','safeai_account_verifier',
 'safeai_account_dispatch','safeai_account_api') AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls OR rolinherit)
 AND NOT EXISTS(SELECT FROM pg_auth_members WHERE r.oid IN(roleid,member)))=5
$$;
CREATE FUNCTION account_guard.active() RETURNS boolean LANGUAGE sql STABLE SET search_path=pg_catalog,pg_temp AS $$
 SELECT current_database()='safeai_r6_disposable' AND EXISTS(SELECT FROM account_guard.activation WHERE database_oid=account_guard.local_oid() AND boot=pg_postmaster_start_time())
 AND account_guard.catalog_ok()
 AND NOT pg_is_in_recovery() AND current_setting('transaction_isolation')='read committed'
 AND NOT EXISTS(SELECT FROM pg_db_role_setting WHERE setdatabase=(SELECT oid FROM pg_database WHERE datname=current_database())
 AND EXISTS(SELECT FROM unnest(setconfig) v WHERE v LIKE 'safeai.knowledge_restore=%'))
$$;
CREATE TABLE account_guard.plan (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), request_id uuid NOT NULL, tenant uuid NOT NULL,
 subject uuid NOT NULL, successor uuid NOT NULL, reviewer uuid NOT NULL,
 inventory jsonb NOT NULL, created_tx xid8 NOT NULL DEFAULT pg_current_xact_id(),
 expires_at timestamptz NOT NULL DEFAULT clock_timestamp()+interval '5 minutes',
 CHECK(subject<>successor AND subject<>reviewer AND successor<>reviewer)
);
CREATE UNIQUE INDEX plan_request_pair ON account_guard.plan(id,request_id);
CREATE TABLE account_guard.consent (
 plan_id uuid REFERENCES account_guard.plan, actor uuid NOT NULL,
 recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 tx xid8 NOT NULL DEFAULT pg_current_xact_id(), proof bytea NOT NULL CHECK(octet_length(proof)=64 AND proof<>decode(repeat('00',64),'hex')),
 jti text UNIQUE NOT NULL CHECK(jti ~ '^[A-Za-z0-9._:-]{1,160}$'), payload text NOT NULL, PRIMARY KEY(plan_id,actor)
);
CREATE TABLE account_guard.receipt (
 request_id uuid PRIMARY KEY, plan_id uuid UNIQUE NOT NULL REFERENCES account_guard.plan,
 FOREIGN KEY(plan_id,request_id) REFERENCES account_guard.plan(id,request_id),
 owners_transferred integer NOT NULL CHECK(owners_transferred>=0), memberships_removed integer NOT NULL CHECK(memberships_removed>=owners_transferred),
 tokens_revoked integer NOT NULL, prepared_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 result text NOT NULL DEFAULT 'LOCAL_ACCESS_DISABLED' CHECK(result='LOCAL_ACCESS_DISABLED')
);
CREATE FUNCTION account_guard.immutable() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN RAISE EXCEPTION 'R6_IMMUTABLE'; END $$;
CREATE TRIGGER freeze_seal BEFORE UPDATE OR DELETE OR TRUNCATE ON account_guard.seal
 FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_plan BEFORE UPDATE OR DELETE OR TRUNCATE ON account_guard.plan
 FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_consent BEFORE UPDATE OR DELETE OR TRUNCATE ON account_guard.consent
 FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_receipt BEFORE UPDATE OR DELETE OR TRUNCATE ON account_guard.receipt
 FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();

-- Упрощённая сериализация только на стенде. Снимок пересчитывается после ожидания блокировок.
CREATE FUNCTION account_guard.snapshot(q uuid, org uuid, u uuid, s uuid, r uuid)
RETURNS jsonb LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
DECLARE item record; result jsonb; part jsonb;
BEGIN
 IF NOT account_guard.active() OR current_setting('transaction_isolation')<>'read committed'
    OR q IS NULL OR org IS NULL OR u IS NULL OR s IS NULL OR r IS NULL OR u=s OR u=r OR s=r
 THEN RAISE EXCEPTION 'R6_CONTEXT'; END IF;
 LOCK TABLE account_guard.identity_map, public.organizations, public.users, public.user_roles,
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


-- Отдельная очередь. Отсутствие ответа внешнего сервиса не отменяет локальный запрет.
CREATE TABLE account_guard.logout_job (
 plan_id uuid PRIMARY KEY REFERENCES account_guard.receipt(plan_id), issuer text NOT NULL, sub uuid NOT NULL,
 lease uuid, retry_at timestamptz NOT NULL DEFAULT clock_timestamp(), attempts integer NOT NULL DEFAULT 0 CHECK(attempts BETWEEN 0 AND 12)
);
-- Запрещаем заменять адресата уже зарегистрированного выхода.
CREATE FUNCTION account_guard.guard_job() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF TG_OP='UPDATE' AND (OLD.plan_id,OLD.issuer,OLD.sub) IS NOT DISTINCT FROM (NEW.plan_id,NEW.issuer,NEW.sub)
    AND NEW.attempts=OLD.attempts+1 AND NEW.lease IS NOT NULL AND NEW.lease IS DISTINCT FROM OLD.lease
    AND OLD.retry_at<=clock_timestamp() AND NEW.retry_at>clock_timestamp()
    AND NOT EXISTS(SELECT FROM account_guard.logout_ack WHERE plan_id=OLD.plan_id)
 THEN RETURN NEW; END IF;
 RAISE EXCEPTION 'R6_IMMUTABLE';
END $$;
CREATE TRIGGER guard_job BEFORE UPDATE ON account_guard.logout_job FOR EACH ROW EXECUTE FUNCTION account_guard.guard_job();
CREATE TRIGGER freeze_job BEFORE DELETE OR TRUNCATE ON account_guard.logout_job FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TABLE account_guard.logout_ack (
 plan_id uuid PRIMARY KEY REFERENCES account_guard.logout_job, done_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TRIGGER freeze_ack BEFORE UPDATE OR DELETE OR TRUNCATE ON account_guard.logout_ack
 FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_binding BEFORE UPDATE OR DELETE OR TRUNCATE ON account_guard.identity_map
 FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_activation BEFORE UPDATE OR DELETE OR TRUNCATE ON account_guard.activation
 FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();

CREATE FUNCTION account_guard.propose(q uuid, org uuid, u uuid,s uuid,r uuid) RETURNS uuid LANGUAGE plpgsql
 SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE p uuid;
BEGIN
 INSERT INTO account_guard.plan(request_id,tenant,subject,successor,reviewer,inventory)
 VALUES(q,org,u,s,r,account_guard.snapshot(q,org,u,s,r)) RETURNING id INTO p;
 RETURN p;
END $$;

CREATE FUNCTION account_guard.inspect(p uuid,org uuid,u uuid) RETURNS jsonb LANGUAGE sql SECURITY DEFINER
 SET search_path=pg_catalog,pg_temp AS $$
 SELECT jsonb_build_object('id',p,'subject',a.subject,'successor',a.successor,'reviewer',a.reviewer,
 'request',a.request_id,'expires',extract(epoch FROM a.expires_at)::bigint,
 'owned',(SELECT count(*) FROM jsonb_array_elements(nullif(a.inventory->'bases','null'::jsonb)) b WHERE b->>1='OWNER'),
 'messages',a.inventory->'messages','digest',encode(sha256(convert_to(a.inventory::text,'UTF8')),'hex'),
 'consents',(SELECT count(*) FROM account_guard.consent WHERE plan_id=p),
 'status',CASE WHEN EXISTS(SELECT FROM account_guard.logout_ack WHERE plan_id=p) THEN 'LOGOUT_CONFIRMED'
 WHEN EXISTS(SELECT FROM account_guard.logout_job WHERE plan_id=p AND attempts=12 AND retry_at<=clock_timestamp()) THEN 'NEEDS_REVIEW'
 WHEN EXISTS(SELECT FROM account_guard.receipt WHERE plan_id=p) THEN 'LOGOUT_PENDING'
 WHEN expires_at<=clock_timestamp() THEN 'EXPIRED' ELSE 'PENDING' END)
 FROM account_guard.plan a JOIN public.users t ON t.id=u AND t.organization_id=org AND t.enabled
 WHERE a.id=p AND a.tenant=org AND u IN(a.subject,a.successor,a.reviewer) AND account_guard.active()
$$;
CREATE FUNCTION account_guard.validate_plan(p uuid) RETURNS account_guard.plan LANGUAGE plpgsql
 SET search_path=pg_catalog,pg_temp AS $$
DECLARE a account_guard.plan;
BEGIN
 SELECT * INTO STRICT a FROM account_guard.plan WHERE id=p FOR UPDATE;
 IF EXISTS(SELECT FROM account_guard.receipt WHERE request_id=a.request_id) THEN RAISE EXCEPTION 'R6_SPENT'; END IF;
 IF a.created_tx=pg_current_xact_id() OR a.inventory IS DISTINCT FROM
    account_guard.snapshot(a.request_id,a.tenant,a.subject,a.successor,a.reviewer)
    OR a.expires_at<=clock_timestamp() THEN RAISE EXCEPTION 'R6_STALE'; END IF;
 RETURN a;
END $$;


CREATE FUNCTION account_guard.challenge(p uuid,org uuid,u uuid)
 RETURNS TABLE(issuer text,sub uuid,body text,key_version integer)
 LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT i.issuer,i.sub,concat_ws('|','SAFEAI-R6-1',m.deployment,m.key_version,p,org,u,i.sub,
    a.request_id,a.subject,a.successor,a.reviewer,extract(epoch FROM a.expires_at)::bigint,
    encode(sha256(convert_to(a.inventory::text,'UTF8')),'hex')),m.key_version
 FROM account_guard.plan a JOIN account_guard.identity_map i ON i.tenant=a.tenant AND i.actor=u
 JOIN account_guard.activation m ON m.issuer=i.issuer
 WHERE a.id=p AND a.tenant=org AND u IN(a.successor,a.reviewer) AND account_guard.active()
 AND a.expires_at>clock_timestamp() AND NOT EXISTS(SELECT FROM account_guard.receipt WHERE request_id=a.request_id)
$$;
CREATE FUNCTION account_guard.accept(p uuid,org uuid,u uuid,body text,j text,sig bytea) RETURNS void LANGUAGE plpgsql
 SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
BEGIN
 PERFORM account_guard.validate_plan(p);
 IF body IS DISTINCT FROM (SELECT c.body FROM account_guard.challenge(p,org,u) c) OR body IS NULL
 THEN RAISE EXCEPTION 'R6_BINDING'; END IF;
 INSERT INTO account_guard.consent(plan_id,actor,proof,jti,payload) VALUES(p,u,sig,j,body);
END $$;

-- Только выделенный исполнитель повторно проверяет обе подписи перед локальной транзакцией.
CREATE FUNCTION account_guard.proofs(p uuid) RETURNS TABLE(payload text,jti text,proof bytea,key_version integer)
 LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT c.payload,c.jti,c.proof,h.key_version FROM account_guard.plan a JOIN account_guard.consent c ON c.plan_id=a.id
 CROSS JOIN LATERAL account_guard.challenge(p,a.tenant,c.actor) h WHERE a.id=p AND h.body=c.payload ORDER BY c.actor
$$;
CREATE FUNCTION account_guard.prepare_access(p uuid) RETURNS void LANGUAGE plpgsql
 SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
DECLARE a account_guard.plan; transferred integer; removed integer; revoked integer;
BEGIN
 IF session_user<>'safeai_account_worker' THEN RAISE EXCEPTION 'R6_WORKER'; END IF;
 a:=account_guard.validate_plan(p);
 IF (SELECT count(DISTINCT tx) FROM account_guard.consent WHERE plan_id=p
   AND actor IN(a.successor,a.reviewer) AND tx<>pg_current_xact_id())<>2
 THEN RAISE EXCEPTION 'R6_CONSENT'; END IF;
 INSERT INTO public.knowledge_base_memberships AS dst(id,organization_id,knowledge_base_id,user_id,access_level)
 SELECT gen_random_uuid(),a.tenant,knowledge_base_id,a.successor,'OWNER'
 FROM public.knowledge_base_memberships WHERE organization_id=a.tenant AND user_id=a.subject AND access_level='OWNER'
 ON CONFLICT(knowledge_base_id,user_id) DO UPDATE SET access_level='OWNER',
   version=dst.version+1,updated_at=clock_timestamp() WHERE dst.organization_id=a.tenant;
 GET DIAGNOSTICS transferred=ROW_COUNT;
 IF EXISTS(SELECT knowledge_base_id FROM public.knowledge_base_memberships
  WHERE user_id=a.subject AND access_level='OWNER'
  EXCEPT SELECT knowledge_base_id FROM public.knowledge_base_memberships
  WHERE user_id=a.successor AND organization_id=a.tenant AND access_level='OWNER')
 THEN RAISE EXCEPTION 'R6_TRANSFER'; END IF;
 DELETE FROM public.knowledge_base_memberships WHERE user_id=a.subject AND organization_id=a.tenant;
 GET DIAGNOSTICS removed=ROW_COUNT;
 UPDATE public.erasure_review_authorities_v105 SET enabled=false WHERE user_id=a.subject AND organization_id=a.tenant AND enabled;
 UPDATE public.users SET enabled=false,token_version=token_version+1,version=version+1,updated_at=clock_timestamp()
 WHERE id=a.subject AND organization_id=a.tenant AND enabled;
 IF NOT FOUND THEN RAISE EXCEPTION 'R6_USER'; END IF;
 UPDATE public.refresh_tokens SET revoked_at=clock_timestamp(),revocation_reason='USER_DISABLED'
 WHERE user_id=a.subject AND revoked_at IS NULL;
 GET DIAGNOSTICS revoked=ROW_COUNT;
 IF EXISTS(SELECT FROM public.refresh_tokens WHERE user_id=a.subject AND revoked_at IS NULL)
 OR EXISTS(SELECT FROM public.knowledge_base_memberships WHERE user_id=a.subject)
 OR EXISTS(SELECT FROM public.users WHERE id=a.subject AND enabled)
 OR EXISTS(SELECT FROM public.erasure_review_authorities_v105 WHERE user_id=a.subject AND enabled)
 OR NOT account_guard.active()
 OR a.expires_at<=clock_timestamp() THEN RAISE EXCEPTION 'R6_INCOMPLETE'; END IF;
 INSERT INTO account_guard.receipt(request_id,plan_id,owners_transferred,memberships_removed,tokens_revoked)
 VALUES(a.request_id,p,transferred,removed,revoked);
 INSERT INTO account_guard.logout_job(plan_id,issuer,sub)
 SELECT p,issuer,sub FROM account_guard.identity_map WHERE tenant=a.tenant AND actor=a.subject;
 IF NOT FOUND THEN RAISE EXCEPTION 'R6_NO_IDENTITY'; END IF;
END $$;

CREATE INDEX logout_pending_v118 ON account_guard.logout_job(retry_at,plan_id) WHERE attempts<12;
CREATE FUNCTION account_guard.claim_logout() RETURNS TABLE(plan_id uuid,issuer text,sub uuid,lease uuid)
 LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 WITH next_job AS (SELECT j.plan_id FROM account_guard.logout_job j WHERE (SELECT account_guard.active())
 AND j.retry_at<=clock_timestamp() AND j.attempts<12 AND NOT EXISTS(
 SELECT FROM account_guard.logout_ack a WHERE a.plan_id=j.plan_id)
 ORDER BY j.retry_at,j.plan_id LIMIT 1 FOR UPDATE SKIP LOCKED)
 UPDATE account_guard.logout_job j SET attempts=j.attempts+1,lease=gen_random_uuid(),
 retry_at=clock_timestamp()+interval '2 minutes' FROM next_job n WHERE j.plan_id=n.plan_id
 RETURNING j.plan_id,j.issuer,j.sub,j.lease
$$;
CREATE FUNCTION account_guard.ack_logout(p uuid,l uuid) RETURNS void
 LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 INSERT INTO account_guard.logout_ack(plan_id)
 SELECT plan_id FROM account_guard.logout_job WHERE plan_id=p AND lease=l AND retry_at>clock_timestamp()
 AND account_guard.active() FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'R6_FENCED'; END IF;
END $$;
REVOKE ALL ON ALL TABLES IN SCHEMA account_guard FROM PUBLIC;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA account_guard FROM PUBLIC;
DO $$
BEGIN
 IF EXISTS(SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) g
 WHERE c.relnamespace='account_guard'::regnamespace AND g.grantee<>c.relowner)
 OR EXISTS(SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) g
 WHERE p.pronamespace='account_guard'::regnamespace AND g.grantee<>p.proowner)
 THEN RAISE EXCEPTION 'R6 unexpected default grants'; END IF;
END $$;
GRANT USAGE ON SCHEMA account_guard TO safeai_account_api,safeai_account_verifier,safeai_account_worker,safeai_account_dispatch;
GRANT EXECUTE ON FUNCTION account_guard.propose(uuid,uuid,uuid,uuid,uuid),account_guard.inspect(uuid,uuid,uuid) TO safeai_account_api;
GRANT EXECUTE ON FUNCTION account_guard.challenge(uuid,uuid,uuid),account_guard.accept(uuid,uuid,uuid,text,text,bytea) TO safeai_account_verifier;
GRANT EXECUTE ON FUNCTION account_guard.proofs(uuid),account_guard.prepare_access(uuid) TO safeai_account_worker;
GRANT EXECUTE ON FUNCTION account_guard.claim_logout(),account_guard.ack_logout(uuid,uuid) TO safeai_account_dispatch;
INSERT INTO account_guard.seal(digest) SELECT account_guard.catalog_digest();
DO $check$
BEGIN
 IF NOT account_guard.catalog_ok() OR account_guard.active() THEN RAISE EXCEPTION 'R6_INSTALL'; END IF;
END $check$;
