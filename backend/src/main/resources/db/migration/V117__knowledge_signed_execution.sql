-- SafeAI-Desk/backend/src/main/resources/db/migration/V117__knowledge_signed_execution.sql
-- Одноразовое потребление V116. Незавершённое внешнее удаление удерживает fence.
-- Режим SIGNED включается отдельно владельцем схемы после эксплуатационной приёмки.
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='5s';
SET LOCAL statement_timeout='120s';
DO $pre$
BEGIN
 IF current_user<>'safeai_migrator' OR session_user<>current_user
 OR current_setting('server_version_num')::int/10000<>16
 OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='116' AND success
       AND installed_by=current_user AND checksum=1874992688 AND script='V116__knowledge_signing_journal.sql')
 OR EXISTS (SELECT FROM public.flyway_schema_history WHERE version='117')
 THEN RAISE EXCEPTION 'V117 requires reviewed V116'; END IF;
 PERFORM knowledge_guard.assert_catalog_v116();
END $pre$;

CREATE TABLE knowledge_guard.mode_v117 (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
 deployment text NOT NULL CHECK(deployment COLLATE "C" ~ '^[a-z][a-z0-9_-]{1,62}$'),
 activation_id uuid NOT NULL UNIQUE CHECK(activation_id<>'00000000-0000-0000-0000-000000000000'),
 activated_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE knowledge_guard.execution_v117 (
 op uuid PRIMARY KEY REFERENCES knowledge_guard.signing_attempt(operation_id) ON DELETE RESTRICT,
 tenant uuid NOT NULL, lease uuid NOT NULL UNIQUE CHECK(lease<>'00000000-0000-0000-0000-000000000000'),
 reserved_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 reserved_tx xid8 NOT NULL DEFAULT pg_current_xact_id(),
 checked_tx xid8 NOT NULL DEFAULT pg_current_xact_id(),
 completed_at timestamptz, UNIQUE(tenant,op),
 CHECK(completed_at IS NULL OR (isfinite(completed_at) AND completed_at>=reserved_at))
);
CREATE UNIQUE INDEX one_signed_pending_per_tenant_v117 ON knowledge_guard.execution_v117(tenant)
 WHERE completed_at IS NULL;
ALTER TABLE knowledge_guard.fence ADD COLUMN signed_active uuid UNIQUE,
 ADD CONSTRAINT exclusive_knowledge_domain_v117 CHECK(active IS NULL OR signed_active IS NULL),
 ADD CONSTRAINT signed_pending_v117 FOREIGN KEY(tenant,signed_active)
 REFERENCES knowledge_guard.execution_v117(tenant,op) ON DELETE RESTRICT;
COMMENT ON TABLE knowledge_guard.execution_v117 IS 'Резервация допуска до S3. Неизвестный результат не допускает повторного исполнения.';

CREATE FUNCTION knowledge_guard.restore_clear_v117() RETURNS boolean
LANGUAGE sql STABLE SET search_path=pg_catalog,pg_temp AS $$
 SELECT NOT EXISTS (SELECT FROM pg_db_role_setting d,LATERAL unnest(d.setconfig) cfg
    WHERE d.setdatabase=(SELECT oid FROM pg_database WHERE datname=current_database()) AND d.setrole=0
    AND split_part(cfg,'=',1)='safeai.knowledge_restore')
$$;
CREATE FUNCTION knowledge_guard.guard_mode_v117() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF TG_OP<>'INSERT' THEN RAISE EXCEPTION 'Immutable Knowledge cutover'; END IF;
 LOCK TABLE knowledge_guard.trust_v116,knowledge_guard.fence,knowledge_guard.permit IN SHARE MODE;
 IF NOT knowledge_guard.restore_clear_v117()
 OR EXISTS (SELECT FROM knowledge_guard.fence WHERE active IS NOT NULL OR signed_active IS NOT NULL)
 OR EXISTS (SELECT FROM knowledge_guard.permit WHERE completed IS NULL)
 OR NOT EXISTS (SELECT FROM (SELECT * FROM knowledge_guard.trust_v116 ORDER BY revision DESC LIMIT 1) t
    WHERE t.enabled AND t.deployment=NEW.deployment)
 THEN RAISE EXCEPTION 'Unsettled legacy domain, restore or trust'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER activate_signed_v117 BEFORE INSERT ON knowledge_guard.mode_v117
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_mode_v117();
CREATE TRIGGER immutable_mode_v117 BEFORE UPDATE OR DELETE OR TRUNCATE ON knowledge_guard.mode_v117
 FOR EACH STATEMENT EXECUTE FUNCTION knowledge_guard.reject_change_v116();

-- LAB закрывается необратимо после cutover. Блокировки сериализуют вставку режима и LAB.
CREATE FUNCTION knowledge_guard.guard_lab_mode_v117() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 LOCK TABLE knowledge_guard.mode_v117 IN SHARE MODE;
 IF EXISTS (SELECT FROM knowledge_guard.mode_v117) THEN
   RAISE EXCEPTION 'LAB disabled after signed cutover';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER aa_guard_lab_mode_v117 BEFORE INSERT OR UPDATE ON knowledge_guard.permit
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_lab_mode_v117();

-- V115 Legal Hold увеличивает revision под блокировкой той же строки.
-- При занятом signed_active весь INSERT/UPDATE удержания откатывается.
CREATE FUNCTION knowledge_guard.guard_fence_v117() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF OLD.signed_active IS NOT NULL AND
    (NEW.revision IS DISTINCT FROM OLD.revision OR NEW.active IS NOT NULL)
 THEN RAISE EXCEPTION USING ERRCODE='55P03', MESSAGE='KNOWLEDGE_SIGNED_ERASURE_IN_FLIGHT_HOLD_NOT_APPLIED';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER guard_signed_fence_v117 BEFORE UPDATE ON knowledge_guard.fence
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_fence_v117();

CREATE FUNCTION knowledge_guard.guard_execution_v117() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF TG_OP='UPDATE' AND OLD.completed_at IS NULL
 AND (to_jsonb(OLD)-'checked_tx'-'completed_at')=(to_jsonb(NEW)-'checked_tx'-'completed_at')
 THEN RETURN NEW; END IF;
 RAISE EXCEPTION 'Immutable signed execution history';
END $$;
CREATE TRIGGER immutable_execution_v117 BEFORE UPDATE OR DELETE ON knowledge_guard.execution_v117
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_execution_v117();
CREATE TRIGGER no_truncate_execution_v117 BEFORE TRUNCATE ON knowledge_guard.execution_v117
 FOR EACH STATEMENT EXECUTE FUNCTION knowledge_guard.reject_change_v116();

CREATE FUNCTION knowledge_guard.ready_v117(p uuid) RETURNS boolean
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
 SELECT session_user='safeai_knowledge_erasure_worker' AND knowledge_guard.restore_clear_v117()
 AND EXISTS (SELECT FROM knowledge_guard.signing_attempt a JOIN knowledge_guard.signing_result r USING(operation_id)
   JOIN knowledge_guard.mode_v117 m ON m.deployment=a.deployment_id
   JOIN (SELECT * FROM knowledge_guard.trust_v116 ORDER BY revision DESC LIMIT 1) t
       ON t.revision=a.trust_revision AND t.enabled
   WHERE a.operation_id=p AND a.deadline>extract(epoch FROM clock_timestamp())
     AND NOT EXISTS (SELECT FROM knowledge_guard.execution_v117 e WHERE e.op=p)
     AND NOT EXISTS (SELECT FROM knowledge_guard.fence f WHERE f.tenant=a.tenant_id
                     AND (f.active IS NOT NULL OR f.signed_active IS NOT NULL)))
$$;

CREATE FUNCTION knowledge_guard.reserve_v117(p uuid,t uuid,first_use boolean) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
DECLARE a knowledge_guard.signing_attempt%ROWTYPE; v knowledge_guard.trust_v116%ROWTYPE;
 f knowledge_guard.fence%ROWTYPE; sig bytea; facts text; doc boolean; expiry timestamptz;
BEGIN
 IF session_user<>'safeai_knowledge_erasure_worker' OR current_user<>'safeai_migrator'
 OR current_setting('transaction_isolation')<>'read committed' OR first_use IS NULL OR t IS NULL
 OR NOT knowledge_guard.restore_clear_v117() THEN RAISE EXCEPTION 'Invalid execution context'; END IF;
 PERFORM knowledge_guard.assert_catalog_v116();
 LOCK TABLE knowledge_guard.trust_v116 IN SHARE MODE;
 SELECT * INTO STRICT v FROM knowledge_guard.trust_v116 ORDER BY revision DESC LIMIT 1;
 SELECT * INTO STRICT a FROM knowledge_guard.signing_attempt WHERE operation_id=p;
 SELECT signature INTO STRICT sig FROM knowledge_guard.signing_result WHERE operation_id=p;
 IF NOT v.enabled OR NOT EXISTS (SELECT FROM knowledge_guard.mode_v117 WHERE deployment=v.deployment)
 OR a.trust_revision<>v.revision THEN RAISE EXCEPTION 'Signed mode or trust unavailable'; END IF;
 doc:=split_part(a.message,'|',9)<>'BASE';
 -- Lock the exact operation, then the tenant interlock. No network I/O in this transaction.
 IF doc THEN
   SELECT lease_until INTO STRICT expiry FROM public.knowledge_document_deletions_v78
   WHERE id=p AND organization_id=a.tenant_id AND lease_token=t AND state='DELETING' FOR UPDATE;
 ELSE
   SELECT lease_until INTO STRICT expiry FROM public.knowledge_base_deletions_v82
   WHERE id=p AND organization_id=a.tenant_id AND lease_token=t AND state='DELETING' FOR UPDATE;
 END IF;
 IF expiry IS NULL OR expiry<=clock_timestamp() THEN RAISE EXCEPTION 'Lost execution lease'; END IF;
 INSERT INTO knowledge_guard.fence(tenant) VALUES(a.tenant_id) ON CONFLICT(tenant) DO NOTHING;
 SELECT * INTO STRICT f FROM knowledge_guard.fence WHERE tenant=a.tenant_id FOR UPDATE;
 IF f.active IS NOT NULL THEN RAISE EXCEPTION 'LAB in flight'; END IF;
 IF first_use THEN
   IF f.signed_active IS NOT NULL THEN RAISE EXCEPTION 'Pending signed execution'; END IF;
 ELSE
   IF f.signed_active IS DISTINCT FROM p OR NOT EXISTS (SELECT FROM knowledge_guard.execution_v117 e
        WHERE e.op=p AND e.tenant=a.tenant_id AND e.lease=t AND e.completed_at IS NULL
          AND (NOT doc OR e.reserved_tx<>pg_current_xact_id()))
   THEN RAISE EXCEPTION 'Lost or uncommitted signed reservation'; END IF;
 END IF;
 facts:=knowledge_guard.plan(p,a.request_id,a.nonce,a.issued,a.deadline);
 IF a.message COLLATE "C" IS DISTINCT FROM concat_ws('|','SAFEAI-KNOWLEDGE-PERMIT-2',
       v.deployment,v.key_name,v.key_version,v.issuer,substr(facts,strpos(facts,'|')+1),v.revision,v.approver)
 OR expiry<=clock_timestamp() OR a.deadline<=extract(epoch FROM clock_timestamp())
 THEN RAISE EXCEPTION 'Stale signed binding'; END IF;
 IF first_use THEN
   INSERT INTO knowledge_guard.execution_v117(op,tenant,lease) VALUES(p,a.tenant_id,t);
   UPDATE knowledge_guard.fence SET signed_active=p WHERE tenant=a.tenant_id;
 ELSE
   UPDATE knowledge_guard.execution_v117 SET checked_tx=pg_current_xact_id() WHERE op=p;
 END IF;
 RETURN a.message||'|'||encode(a.approval,'hex')||'|'||encode(sig,'hex');
END $$;

CREATE FUNCTION knowledge_guard.finish_v117(p uuid,t uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
DECLARE a knowledge_guard.signing_attempt%ROWTYPE;
BEGIN
 IF session_user<>'safeai_knowledge_erasure_worker' OR current_user<>'safeai_migrator'
 OR current_setting('transaction_isolation')<>'read committed'
 OR NOT knowledge_guard.restore_clear_v117() THEN RAISE EXCEPTION 'Invalid finish context'; END IF;
 PERFORM knowledge_guard.assert_catalog_v116();
 SELECT * INTO STRICT a FROM knowledge_guard.signing_attempt WHERE operation_id=p;
 -- A checked_tx from this transaction proves revalidation before the local mutation.
 UPDATE knowledge_guard.execution_v117 e SET completed_at=clock_timestamp()
 WHERE e.op=p AND e.lease=t AND e.completed_at IS NULL AND e.checked_tx=pg_current_xact_id()
 AND a.deadline>extract(epoch FROM clock_timestamp())
 AND EXISTS (SELECT FROM knowledge_guard.fence WHERE tenant=e.tenant AND signed_active=p)
 AND EXISTS (SELECT FROM public.knowledge_erasure_commit_outbox_v89 r
     WHERE r.operation_id=p AND r.organization_id=a.tenant_id
       AND r.knowledge_base_id::text=split_part(a.message,'|',8)
       AND coalesce(r.document_id::text,'BASE')=split_part(a.message,'|',9)
       AND r.requested_by_user_id::text=split_part(a.message,'|',10)
       AND r.expected_version::text=split_part(a.message,'|',11))
 AND (EXISTS (SELECT FROM public.knowledge_document_deletions_v78 WHERE id=p AND state='DELETED'
                AND split_part(a.message,'|',9)<>'BASE')
      OR EXISTS (SELECT FROM public.knowledge_base_deletions_v82 WHERE id=p AND state='DELETED'
                AND split_part(a.message,'|',9)='BASE'));
 IF NOT FOUND THEN RAISE EXCEPTION 'Missing current transaction or commit evidence'; END IF;
 UPDATE knowledge_guard.fence SET signed_active=NULL WHERE tenant=a.tenant_id AND signed_active=p;
 IF NOT FOUND THEN RAISE EXCEPTION 'Missing signed fence'; END IF;
END $$;

-- Existing V81/V82 guards remain in force. In signed mode, require a checked reservation
-- in the very transaction that removes rows or reaches DELETED.
CREATE FUNCTION knowledge_guard.guard_local_delete_v117() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE oldrow jsonb:=to_jsonb(OLD); p uuid; t uuid; is_base boolean; doc text;
BEGIN
 IF session_user<>'safeai_knowledge_erasure_worker' THEN
   IF TG_OP='DELETE' THEN RETURN OLD; ELSE RETURN NEW; END IF;
 END IF;
 LOCK TABLE knowledge_guard.mode_v117 IN SHARE MODE;
 IF NOT EXISTS (SELECT FROM knowledge_guard.mode_v117) THEN
   IF TG_OP='DELETE' THEN RETURN OLD; ELSE RETURN NEW; END IF;
 END IF;
 IF TG_OP='UPDATE' THEN
   IF OLD.state='DELETED' OR NEW.state<>'DELETED' THEN RETURN NEW; END IF;
 END IF;
 is_base:=TG_TABLE_NAME IN ('knowledge_bases','knowledge_base_deletions_v82');
 IF TG_OP='UPDATE' THEN
   p:=OLD.id; t:=OLD.lease_token;
 ELSE
   p:=nullif(current_setting(CASE WHEN is_base THEN 'safeai.knowledge.base_erasure_operation'
                                      ELSE 'safeai.knowledge.erasure_operation' END,true),'')::uuid;
   t:=nullif(current_setting(CASE WHEN is_base THEN 'safeai.knowledge.base_erasure_token'
                                      ELSE 'safeai.knowledge.erasure_token' END,true),'')::uuid;
 END IF;
 doc:=CASE WHEN is_base THEN 'BASE' WHEN TG_TABLE_NAME='knowledge_documents' THEN oldrow->>'id'
          ELSE oldrow->>'document_id' END;
 IF NOT knowledge_guard.restore_clear_v117() OR NOT EXISTS (
   SELECT FROM knowledge_guard.execution_v117 e JOIN knowledge_guard.signing_attempt a ON a.operation_id=e.op
   JOIN knowledge_guard.fence f ON f.tenant=e.tenant AND f.signed_active=e.op
   WHERE e.op=p AND e.lease=t AND e.checked_tx=pg_current_xact_id() AND e.completed_at IS NULL
     AND a.deadline>extract(epoch FROM clock_timestamp()) AND a.tenant_id::text=oldrow->>'organization_id'
     AND split_part(a.message,'|',8)=CASE WHEN TG_TABLE_NAME='knowledge_bases' THEN oldrow->>'id'
                                        ELSE oldrow->>'knowledge_base_id' END
     AND split_part(a.message,'|',9)=doc)
 THEN RAISE EXCEPTION 'Signed transaction required'; END IF;
 IF TG_OP='DELETE' THEN RETURN OLD; ELSE RETURN NEW; END IF;
END $$;
CREATE TRIGGER aa_signed_document_complete_v117 BEFORE UPDATE OF state ON public.knowledge_document_deletions_v78
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_local_delete_v117();
CREATE TRIGGER aa_signed_base_complete_v117 BEFORE UPDATE OF state ON public.knowledge_base_deletions_v82
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_local_delete_v117();
CREATE TRIGGER aa_signed_delete_v117 BEFORE DELETE ON public.knowledge_documents
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_local_delete_v117();
CREATE TRIGGER aa_signed_delete_v117 BEFORE DELETE ON public.knowledge_bases
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_local_delete_v117();
CREATE TRIGGER aa_signed_delete_v117 BEFORE DELETE ON public.knowledge_document_versions
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_local_delete_v117();
CREATE TRIGGER aa_signed_delete_v117 BEFORE DELETE ON public.knowledge_document_chunks
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_local_delete_v117();
CREATE TRIGGER aa_signed_delete_v117 BEFORE DELETE ON public.knowledge_ingestion_jobs
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.guard_local_delete_v117();

-- Не расширяем ACL приложения. Только три операции рабочего исполнителя.
REVOKE ALL ON knowledge_guard.mode_v117,knowledge_guard.execution_v117 FROM PUBLIC,safeai_app,
 safeai_knowledge_verifier,safeai_knowledge_erasure_worker;
REVOKE ALL ON FUNCTION knowledge_guard.restore_clear_v117(),knowledge_guard.guard_mode_v117(),
 knowledge_guard.guard_lab_mode_v117(),knowledge_guard.guard_fence_v117(),knowledge_guard.guard_execution_v117(),
 knowledge_guard.guard_local_delete_v117(),knowledge_guard.ready_v117(uuid),
 knowledge_guard.reserve_v117(uuid,uuid,boolean),knowledge_guard.finish_v117(uuid,uuid) FROM PUBLIC,
 safeai_app,safeai_knowledge_verifier,safeai_knowledge_erasure_worker;
GRANT EXECUTE ON FUNCTION knowledge_guard.ready_v117(uuid),knowledge_guard.reserve_v117(uuid,uuid,boolean),
 knowledge_guard.finish_v117(uuid,uuid) TO safeai_knowledge_erasure_worker;

-- V116 продолжает проверять актуальный каталог, теперь включающий V117.
CREATE OR REPLACE FUNCTION knowledge_guard.assert_catalog_v116() RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $guard$
DECLARE actual text;
BEGIN
 IF (SELECT count(*) FROM pg_proc WHERE pronamespace='knowledge_guard'::regnamespace
     AND proname='assert_catalog_v116')<>1
 OR NOT EXISTS (SELECT FROM pg_proc WHERE oid='knowledge_guard.assert_catalog_v116()'::regprocedure
    AND proowner='safeai_migrator'::regrole AND NOT prosecdef AND proconfig=ARRAY['search_path=pg_catalog, pg_temp'])
 OR EXISTS (SELECT FROM pg_auth_members WHERE roleid IN ('safeai_migrator'::regrole,'safeai_knowledge_verifier'::regrole,
   'safeai_knowledge_erasure_worker'::regrole) OR member IN ('safeai_migrator'::regrole,
    'safeai_knowledge_verifier'::regrole,'safeai_knowledge_erasure_worker'::regrole))
 OR EXISTS (SELECT FROM pg_roles WHERE rolname IN ('safeai_migrator','safeai_knowledge_verifier',
    'safeai_knowledge_erasure_worker') AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
 THEN RAISE EXCEPTION 'V116 role or guard drift'; END IF;
 SELECT fingerprint INTO actual FROM (
-- SafeAI-Desk/infra/knowledge/catalog_v116.sql
-- Воспроизводимый отпечаток PostgreSQL 16. Не включаем OID и физические имена файлов.
WITH ns AS (SELECT * FROM pg_namespace WHERE nspname='knowledge_guard'),
rels AS (SELECT c.* FROM pg_class c JOIN ns ON c.relnamespace=ns.oid),
procs AS (SELECT p.* FROM pg_proc p JOIN ns ON p.pronamespace=ns.oid),
entries AS (
 SELECT jsonb_build_array('schema',nspowner::regrole::text) item FROM ns
 UNION ALL SELECT jsonb_build_array('relation',relname,relowner::regrole::text,relkind,relpersistence,
   relrowsecurity,relforcerowsecurity,relispartition,relhasrules,reloptions)
 FROM rels
 UNION ALL SELECT jsonb_build_array('column',r.relname,a.attnum,a.attname,format_type(a.atttypid,a.atttypmod),
    a.attnotnull,a.attidentity,a.attgenerated,a.attisdropped,a.attcollation::regcollation::text,
    pg_get_expr(d.adbin,d.adrelid))
 FROM rels r JOIN pg_attribute a ON a.attrelid=r.oid LEFT JOIN pg_attrdef d
    ON d.adrelid=r.oid AND d.adnum=a.attnum WHERE a.attnum>0 AND r.relkind='r'
 UNION ALL SELECT jsonb_build_array('constraint',r.relname,k.conname,k.contype,k.convalidated,k.condeferrable,
    k.condeferred,pg_get_constraintdef(k.oid,true)) FROM rels r JOIN pg_constraint k ON k.conrelid=r.oid
 UNION ALL SELECT jsonb_build_array('index',r.relname,i.indisvalid,i.indisready,i.indislive,pg_get_indexdef(i.indexrelid))
    FROM rels r JOIN pg_index i ON i.indrelid=r.oid
 UNION ALL SELECT jsonb_build_array('trigger',t.tgrelid::regclass::text,
    CASE WHEN NOT t.tgisinternal THEN pg_get_triggerdef(t.oid) END,
    t.tgfoid::regprocedure::text,t.tgtype,t.tgenabled,t.tgisinternal,t.tgdeferrable,t.tginitdeferred)
    FROM pg_trigger t WHERE t.tgrelid IN (SELECT oid FROM rels)
       OR t.tgfoid IN (SELECT oid FROM procs)
 UNION ALL SELECT jsonb_build_array('function',p.oid::regprocedure::text,p.proowner::regrole::text,
    p.prosecdef,p.proconfig,p.provolatile,p.proisstrict,p.proleakproof,p.proparallel,p.prorettype::regtype::text,
    (SELECT lanname FROM pg_language WHERE oid=p.prolang),encode(sha256(convert_to(pg_get_functiondef(p.oid),'UTF8')),'hex'))
    FROM procs p WHERE p.proname<>'assert_catalog_v116'
 UNION ALL SELECT jsonb_build_array('acl',object_name,x.grantee::regrole::text,x.grantor::regrole::text,
    x.privilege_type,x.is_grantable)
    FROM (SELECT 'schema' object_name,nspacl acl FROM ns
          UNION ALL SELECT 'rel:'||relname,relacl FROM rels
          UNION ALL SELECT 'col:'||relname||':'||attname,attacl FROM rels JOIN pg_attribute ON attrelid=rels.oid
          UNION ALL SELECT 'proc:'||oid::regprocedure::text,proacl FROM procs) o
    CROSS JOIN LATERAL aclexplode(o.acl) x
    WHERE x.grantee<>'safeai_migrator'::regrole
 UNION ALL SELECT jsonb_build_array('rule',pg_get_ruledef(oid)) FROM pg_rewrite WHERE ev_class IN (SELECT oid FROM rels)
 UNION ALL SELECT jsonb_build_array('inheritance',inhrelid::regclass::text,inhparent::regclass::text)
    FROM pg_inherits WHERE inhrelid IN (SELECT oid FROM rels) OR inhparent IN (SELECT oid FROM rels)
 UNION ALL SELECT jsonb_build_array('policy',polname) FROM pg_policy WHERE polrelid IN (SELECT oid FROM rels)
)
SELECT encode(sha256(convert_to(string_agg(item::text,chr(10) ORDER BY item::text COLLATE "C"),'UTF8')),'hex')
FROM entries

 ) AS computed(fingerprint);
 IF actual IS DISTINCT FROM 'f897e24c7b0165630b5a51f977474189eed6f21427171978493661a9670b533a' THEN RAISE EXCEPTION 'V116 catalog drift %',actual; END IF;
END $guard$;
REVOKE ALL ON FUNCTION knowledge_guard.assert_catalog_v116() FROM PUBLIC;
SELECT knowledge_guard.assert_catalog_v116();
