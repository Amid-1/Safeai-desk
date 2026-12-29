-- SafeAI-Desk/backend/src/main/resources/db/migration/V115__knowledge_permit.sql
-- V115. Допуски Knowledge и сериализация с удержаниями V105. Выдача в production отключена.
SET LOCAL statement_timeout='120s';
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='3s';
DO $$
BEGIN
 IF current_user <> 'safeai_migrator' OR session_user <> current_user
    OR current_setting('server_version_num')::int/10000<>16
    OR current_setting('transaction_isolation')<>'read committed'
    OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=current_user::regrole AND rolcanlogin AND NOT rolinherit)
    OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='114' AND success
                     AND installed_by=current_user AND checksum=575987256 AND script='V114__message_erasure_requests.sql')
    OR EXISTS (SELECT FROM public.flyway_schema_history WHERE version='115')
    OR (SELECT count(*) FROM pg_roles WHERE rolname IN
        ('safeai_knowledge_verifier','safeai_knowledge_erasure_worker','safeai_migrator')
        AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication)) <> 3
    OR EXISTS (SELECT FROM pg_auth_members WHERE roleid IN
        ('safeai_migrator'::regrole,'safeai_knowledge_verifier'::regrole,'safeai_knowledge_erasure_worker'::regrole)
        OR member IN ('safeai_migrator'::regrole,'safeai_knowledge_verifier'::regrole,'safeai_knowledge_erasure_worker'::regrole))
 THEN RAISE EXCEPTION 'V115 isolated roles and V114 required'; END IF;
END $$;

-- Empty schema pre-provisioned by DBA. No CREATE privilege on the database for migrator.
DO $$ BEGIN
 IF NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='knowledge_guard' AND nspowner=current_user::regrole)
 OR EXISTS (SELECT FROM pg_class WHERE relnamespace='knowledge_guard'::regnamespace)
 OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='knowledge_guard'::regnamespace)
 THEN RAISE EXCEPTION 'expected empty knowledge_guard schema'; END IF;
END $$;
REVOKE ALL ON SCHEMA knowledge_guard FROM PUBLIC;
CREATE TABLE knowledge_guard.fence (
 tenant uuid PRIMARY KEY, revision bigint NOT NULL DEFAULT 0, active uuid UNIQUE
);
COMMENT ON TABLE knowledge_guard.fence IS 'Одна незавершённая операция на организацию. Автоматического снятия нет.';
CREATE TABLE knowledge_guard.permit (
 op uuid PRIMARY KEY, nonce uuid UNIQUE NOT NULL, request uuid UNIQUE NOT NULL,
 tenant uuid NOT NULL, issued bigint NOT NULL, deadline bigint NOT NULL,
 payload text NOT NULL, signature bytea NOT NULL CHECK(octet_length(signature)=64),
 lease uuid, completed timestamptz, CHECK(deadline>issued AND deadline-issued<=300),
 CHECK (issued>0 AND octet_length(payload) BETWEEN 1 AND 1400),
 CHECK (completed IS NULL OR (lease IS NOT NULL AND isfinite(completed))),
 CHECK ('00000000-0000-0000-0000-000000000000'::uuid NOT IN (op,nonce,request,tenant)),
 CHECK (lease IS NULL OR lease<>'00000000-0000-0000-0000-000000000000'::uuid)
);
ALTER TABLE knowledge_guard.permit ADD CONSTRAINT knowledge_permit_tenant_op UNIQUE (tenant,op);
ALTER TABLE knowledge_guard.fence ADD CONSTRAINT knowledge_pending_permit
 FOREIGN KEY (tenant,active) REFERENCES knowledge_guard.permit(tenant,op) ON DELETE RESTRICT ON UPDATE RESTRICT;
COMMENT ON TABLE knowledge_guard.permit IS 'Подписанные допуски. Подпись повторно проверяется исполнителем.';
REVOKE ALL ON ALL TABLES IN SCHEMA knowledge_guard FROM PUBLIC;
-- After durable reservation no automatic unlock, including after a lost S3 response.
CREATE FUNCTION knowledge_guard.interlock() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF EXISTS (SELECT FROM public.erasure_requests_v103 WHERE id=NEW.request_id
            AND organization_id=NEW.organization_id
            AND resource_type IN ('KNOWLEDGE_BASE','KNOWLEDGE_DOCUMENT','ORGANIZATION')) THEN
    INSERT INTO knowledge_guard.fence AS f(tenant,revision) VALUES(NEW.organization_id,1)
    ON CONFLICT(tenant) DO UPDATE SET revision=f.revision+1 WHERE f.active IS NULL;
    IF NOT FOUND THEN
       RAISE EXCEPTION USING ERRCODE='55P03', MESSAGE='KNOWLEDGE_ERASURE_IN_FLIGHT_HOLD_NOT_APPLIED';
    END IF;
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER aa_knowledge_hold_v115 BEFORE INSERT OR UPDATE ON public.erasure_review_holds_v105
FOR EACH ROW EXECUTE FUNCTION knowledge_guard.interlock();
ALTER TABLE public.erasure_review_holds_v105 ENABLE ALWAYS TRIGGER aa_knowledge_hold_v115;

-- Canonical ASCII fields. Hash exact keys, including historic CLEANED intents.
CREATE FUNCTION knowledge_guard.plan(p uuid,q uuid,n uuid,i bigint,e bigint) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE a record; r record; rev bigint; inventory text; ts bigint;
BEGIN
 IF session_user NOT IN ('safeai_knowledge_verifier','safeai_knowledge_erasure_worker')
 OR current_setting('transaction_isolation')<>'read committed' THEN RAISE EXCEPTION 'bad caller'; END IF;
 ts:=floor(extract(epoch FROM clock_timestamp()));
 IF n IS NULL OR n='00000000-0000-0000-0000-000000000000' OR i IS NULL OR e IS NULL
 OR i>ts OR e<=ts OR e-i>300 THEN RAISE EXCEPTION 'bad permit lifetime'; END IF;
 SELECT * INTO STRICT a FROM (
   SELECT organization_id tenant,knowledge_base_id base,document_id doc,requested_by_user_id actor,
          expected_version ver FROM public.knowledge_document_deletions_v78 WHERE id=p AND state='DELETING'
   UNION ALL SELECT organization_id,knowledge_base_id,NULL,requested_by_user_id,expected_version
          FROM public.knowledge_base_deletions_v82 WHERE id=p AND state='DELETING') s;
 SELECT v.review_version,v.hold_revision,v.updated_by_user_id reviewer,u.token_version av,
        w.token_version rv,o.auth_version ov,x.preview_digest digest INTO STRICT r
 FROM public.erasure_requests_v103 x JOIN public.erasure_reviews_v105 v ON v.request_id=x.id
 JOIN public.users u ON u.id=a.actor AND u.organization_id=a.tenant AND u.enabled
 JOIN public.users w ON w.id=v.updated_by_user_id AND w.organization_id=a.tenant AND w.enabled
 JOIN public.organizations o ON o.id=a.tenant AND o.enabled
 JOIN public.erasure_review_authorities_v105 g ON g.organization_id=a.tenant
      AND g.user_id=w.id AND g.authority='REVIEW' AND g.enabled
 WHERE x.id=q AND x.organization_id=a.tenant AND x.requested_by_user_id=a.actor
   AND (SELECT count(*) FROM public.user_roles WHERE user_id=u.id)=1
   AND EXISTS(SELECT FROM public.user_roles ur JOIN public.roles role ON role.id=ur.role_id
         WHERE ur.user_id=u.id AND (role.name='ADMIN' OR (role.name='USER' AND EXISTS(
           SELECT FROM public.knowledge_base_memberships bm WHERE bm.user_id=u.id
             AND bm.organization_id=a.tenant AND bm.knowledge_base_id=a.base AND bm.access_level='OWNER'))))
   AND NOT EXISTS(SELECT FROM public.user_roles ur JOIN public.roles role ON role.id=ur.role_id
         WHERE ur.user_id=w.id AND role.name='SUPER_ADMIN')
   AND x.operation='DELETE_OBJECT' AND x.state='SUBMITTED' AND x.expected_resource_version=a.ver
   AND x.resource_id=coalesce(a.doc,a.base)
   AND ((a.doc IS NULL AND x.resource_type='KNOWLEDGE_BASE' AND x.scope='FULL_BASE')
     OR (a.doc IS NOT NULL AND x.resource_type='KNOWLEDGE_DOCUMENT' AND x.scope='FULL_DOCUMENT'))
   AND v.organization_id=a.tenant AND v.requester_user_id=a.actor AND w.id<>u.id
   AND v.review_state='APPROVED_REVIEW_ONLY' AND v.last_event_code='APPROVED_REVIEW_ONLY'
   AND x.preview_digest ~ '^[0-9a-f]{64}$'
   AND EXISTS(SELECT FROM public.erasure_review_events_v105 ev WHERE ev.request_id=q
       AND ev.organization_id=a.tenant AND ev.review_version=v.review_version
       AND ev.actor_user_id=w.id AND ev.event_code='APPROVED_REVIEW_ONLY');
 IF NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid='public.erasure_review_holds_v105'::regclass
    AND tgname='aa_knowledge_hold_v115' AND tgenabled='A' AND tgtype=23 AND tgqual IS NULL
    AND tgfoid='knowledge_guard.interlock()'::regprocedure)
 OR EXISTS (SELECT FROM public.erasure_review_holds_v105 h JOIN public.erasure_requests_v103 x
    ON x.id=h.request_id WHERE h.organization_id=a.tenant AND h.released_at IS NULL
    AND x.resource_type IN ('KNOWLEDGE_DOCUMENT','KNOWLEDGE_BASE','ORGANIZATION'))
 THEN RAISE EXCEPTION 'knowledge hold or interlock unavailable'; END IF;
 SELECT revision INTO rev FROM knowledge_guard.fence WHERE tenant=a.tenant;
 SELECT encode(sha256(convert_to(coalesce(string_agg(encode(sha256(convert_to(k,'UTF8')),'hex'),
       '' ORDER BY k COLLATE "C"),''),'UTF8')),'hex') INTO inventory FROM (
    SELECT storage_key k FROM public.knowledge_document_versions WHERE organization_id=a.tenant
        AND knowledge_base_id=a.base AND document_id=a.doc
    UNION SELECT storage_key FROM public.knowledge_storage_upload_intents WHERE organization_id=a.tenant
        AND knowledge_base_id=a.base AND document_id=a.doc AND state IN ('LINKED','CLEANED')
    UNION SELECT id::text FROM public.knowledge_document_deletions_v78 WHERE a.doc IS NULL
        AND organization_id=a.tenant AND knowledge_base_id=a.base) keys;
 RETURN concat_ws('|','SAFEAI-KNOWLEDGE-LAB-1',p,a.tenant,a.base,coalesce(a.doc::text,'BASE'),
          a.actor,a.ver,q,n,i,e,r.reviewer,r.review_version,r.hold_revision,r.av,r.rv,r.ov,
          r.digest,coalesce(rev,0),inventory);
END $$;

CREATE FUNCTION knowledge_guard.register(p uuid,q uuid,n uuid,i bigint,e bigint,body text,sig bytea)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF session_user<>'safeai_knowledge_verifier' OR body IS DISTINCT FROM knowledge_guard.plan(p,q,n,i,e)
 THEN RAISE EXCEPTION 'unverified or stale binding'; END IF;
 INSERT INTO knowledge_guard.permit(op,request,nonce,tenant,issued,deadline,payload,signature)
 VALUES(p,q,n,split_part(body,'|',3)::uuid,i,e,body,sig);
END $$;

CREATE FUNCTION knowledge_guard.reserve(p uuid,t uuid,first_use boolean) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE a knowledge_guard.permit%ROWTYPE;
BEGIN
 IF session_user<>'safeai_knowledge_erasure_worker' OR first_use IS NULL OR t IS NULL
 THEN RAISE EXCEPTION 'bad worker'; END IF;
 SELECT * INTO STRICT a FROM knowledge_guard.permit WHERE op=p AND completed IS NULL FOR UPDATE;
 IF first_use THEN
    IF a.lease IS NOT NULL THEN RAISE EXCEPTION 'permit already spent'; END IF;
    INSERT INTO knowledge_guard.fence AS f(tenant,active) VALUES(a.tenant,p)
      ON CONFLICT(tenant) DO UPDATE SET active=p WHERE f.active IS NULL;
    IF NOT FOUND THEN RAISE EXCEPTION 'pending reconciliation'; END IF;
    UPDATE knowledge_guard.permit SET lease=t WHERE op=p;
 ELSIF a.lease IS DISTINCT FROM t OR NOT EXISTS
    (SELECT FROM knowledge_guard.fence WHERE tenant=a.tenant AND active=p)
 THEN RAISE EXCEPTION 'lost reservation'; END IF;
 IF NOT EXISTS (SELECT FROM public.knowledge_document_deletions_v78 WHERE id=p AND lease_token=t
      AND lease_until>clock_timestamp() AND state='DELETING'
      UNION ALL SELECT FROM public.knowledge_base_deletions_v82 WHERE id=p AND lease_token=t
      AND lease_until>clock_timestamp() AND state='DELETING')
 OR a.payload IS DISTINCT FROM knowledge_guard.plan(p,a.request,a.nonce,a.issued,a.deadline)
 THEN RAISE EXCEPTION 'stale authorization'; END IF;
 RETURN a.payload||'|'||encode(a.signature,'hex');
END $$;

CREATE FUNCTION knowledge_guard.finish(p uuid,t uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF session_user<>'safeai_knowledge_erasure_worker' THEN RAISE EXCEPTION 'bad worker'; END IF;
 UPDATE knowledge_guard.permit a SET completed=clock_timestamp()
 WHERE a.op=p AND lease=t AND completed IS NULL AND deadline>extract(epoch FROM clock_timestamp())
 AND EXISTS (SELECT FROM public.knowledge_erasure_commit_outbox_v89 r
     WHERE r.operation_id=p AND r.organization_id=a.tenant AND r.knowledge_base_id::text=split_part(a.payload,'|',4)
       AND coalesce(r.document_id::text,'BASE')=split_part(a.payload,'|',5)
       AND r.requested_by_user_id::text=split_part(a.payload,'|',6)
       AND r.expected_version::text=split_part(a.payload,'|',7));
 IF NOT FOUND THEN RAISE EXCEPTION 'missing commit evidence'; END IF;
 UPDATE knowledge_guard.fence SET active=NULL WHERE active=p;
 IF NOT FOUND THEN RAISE EXCEPTION 'missing fence'; END IF;
END $$;
REVOKE ALL ON SCHEMA knowledge_guard FROM safeai_app,safeai_knowledge_verifier,safeai_knowledge_erasure_worker;
REVOKE ALL ON ALL TABLES IN SCHEMA knowledge_guard FROM PUBLIC,safeai_app,safeai_knowledge_verifier,safeai_knowledge_erasure_worker;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA knowledge_guard FROM PUBLIC,safeai_app,safeai_knowledge_verifier,safeai_knowledge_erasure_worker;
DO $acl$
BEGIN
 IF EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) x
             WHERE relnamespace='knowledge_guard'::regnamespace AND x.grantee<>c.relowner)
    OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
             WHERE pronamespace='knowledge_guard'::regnamespace AND x.grantee<>p.proowner)
    OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) x
             WHERE nspname='knowledge_guard' AND x.grantee<>n.nspowner)
 THEN RAISE EXCEPTION 'unexpected Knowledge grants'; END IF;
END $acl$;
GRANT USAGE ON SCHEMA knowledge_guard TO safeai_knowledge_verifier,safeai_knowledge_erasure_worker;
GRANT EXECUTE ON FUNCTION knowledge_guard.plan(uuid,uuid,uuid,bigint,bigint),
 knowledge_guard.register(uuid,uuid,uuid,bigint,bigint,text,bytea) TO safeai_knowledge_verifier;
GRANT EXECUTE ON FUNCTION knowledge_guard.reserve(uuid,uuid,boolean),
 knowledge_guard.finish(uuid,uuid) TO safeai_knowledge_erasure_worker;
