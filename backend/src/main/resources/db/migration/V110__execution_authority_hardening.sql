-- V110: forward-only authority hardening. V109 grant history is preserved.
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '120s';
SET LOCAL search_path = pg_catalog, pg_temp;
DO $preflight$
DECLARE f record; t record; r record;
BEGIN
    IF current_user <> 'safeai_migrator' OR session_user <> current_user
        OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='109' AND success
            AND checksum=-2147206670 AND installed_by='safeai_migrator')
        OR NOT EXISTS (SELECT FROM pg_roles p WHERE p.rolname='safeai_erasure_authority_source'
            AND NOT (p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid)) THEN
        RAISE EXCEPTION 'V110 requires reviewed V109 and isolated authority source';
    END IF;
    IF has_database_privilege('safeai_erasure_authority_source',current_database(),'CREATE,TEMP')
        OR NOT has_database_privilege('safeai_erasure_authority_source',current_database(),'CONNECT')
        OR has_schema_privilege('safeai_erasure_authority_source','public','CREATE') THEN
        RAISE EXCEPTION 'V110 unsafe authority source capabilities';
    END IF;
    -- Fail immediately if this offline upgrade overlaps a live grant writer.
    -- INSERT already holds a relation lock on the grant history before reading roles.
    LOCK TABLE public.erasure_execution_grant_events_v109 IN ACCESS EXCLUSIVE MODE NOWAIT;
    LOCK TABLE public.roles IN ACCESS EXCLUSIVE MODE NOWAIT;
    IF NOT EXISTS (SELECT FROM pg_class c WHERE c.oid='public.erasure_execution_grant_events_v109'::regclass
            AND c.relowner='safeai_migrator'::regrole AND c.relkind='r')
        OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) x
            WHERE c.oid='public.erasure_execution_grant_events_v109'::regclass AND x.grantee<>c.relowner)
        OR EXISTS (SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) x
            WHERE a.attrelid='public.erasure_execution_grant_events_v109'::regclass) THEN
        RAISE EXCEPTION 'V110 historical grant history ACL or ownership drift';
    END IF;
    FOR t IN SELECT * FROM (VALUES
        ('trg_execution_grant_guard_v109','guard_execution_grant_event_v109',31),
        ('trg_execution_grant_truncate_v109','guard_execution_grant_event_v109',34),
        ('trg_execution_grant_epoch_v109','bump_execution_grant_epoch_v109',5)
    ) triggers(name,fn,kind) LOOP
        IF NOT EXISTS (SELECT FROM pg_trigger g WHERE g.tgrelid='public.erasure_execution_grant_events_v109'::regclass
            AND g.tgname=t.name AND g.tgfoid=to_regprocedure('public.'||t.fn||'()') AND g.tgtype=t.kind
            AND g.tgenabled='A' AND NOT g.tgisinternal AND g.tgnargs=0 AND g.tgqual IS NULL AND g.tgconstraint=0) THEN
            RAISE EXCEPTION 'V110 historical grant trigger drift: %',t.name;
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM pg_trigger WHERE tgrelid='public.erasure_execution_grant_events_v109'::regclass
            AND NOT tgisinternal)<>3 THEN
        RAISE EXCEPTION 'V110 historical grant trigger inventory drift';
    END IF;
    FOR f IN SELECT * FROM (VALUES
        ('guard_execution_grant_event_v109()',false,'8a2f954ce78250bbbaa395d1954d76965853410feb76813aaef170e4b8baf5f0'),
        ('bump_execution_grant_epoch_v109()',false,'ec3bc5493e6bfcf77a397bf42366a6ef45ee1d625346d6bd5316f6ff05d8ced3'),
        ('observe_execution_authority_v109(uuid,uuid,uuid)',true,'563548a10b634eb9ec213c204056da6eebac08257695b633a5ef3e2e1d584b38')
    ) routines(signature,definer,digest) LOOP
        IF NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=to_regprocedure('public.'||f.signature)
            AND p.proowner='safeai_migrator'::regrole AND p.prosecdef=f.definer
            AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
            AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
            AND p.prokind='f' AND p.provolatile=CASE WHEN f.definer THEN 's'::"char" ELSE 'v'::"char" END
            AND p.proretset=f.definer AND NOT p.proisstrict AND NOT p.proleakproof AND p.proparallel='u'
            AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=f.digest) THEN
            RAISE EXCEPTION 'V110 historical routine drift: %',f.signature;
        END IF;
        IF EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
            WHERE p.oid=to_regprocedure('public.'||f.signature) AND x.grantee<>p.proowner
              AND NOT (f.definer AND x.grantee='safeai_erasure_authority_source'::regrole
                  AND x.privilege_type='EXECUTE' AND NOT x.is_grantable)) THEN
            RAISE EXCEPTION 'V110 historical routine ACL drift: %',f.signature;
        END IF;
        FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),('safeai_knowledge_erasure_worker'),
            ('safeai_chat_erasure_operator'),('safeai_knowledge_erasure_operator'),('safeai_erasure_authority_source')) roles(name) LOOP
            IF has_function_privilege(r.name,'public.'||f.signature,'EXECUTE') IS DISTINCT FROM
                    (f.definer AND r.name='safeai_erasure_authority_source')
                OR has_function_privilege(r.name,'public.'||f.signature,'EXECUTE WITH GRANT OPTION') THEN
                RAISE EXCEPTION 'V110 historical routine effective ACL drift: % %',r.name,f.signature;
            END IF;
        END LOOP;
    END LOOP;
END;
$preflight$;
CREATE TABLE public.erasure_role_catalog_epoch_v110 (
    singleton boolean PRIMARY KEY CHECK (singleton IS TRUE),
    epoch bigint NOT NULL CHECK (epoch>0)
);
INSERT INTO public.erasure_role_catalog_epoch_v110 VALUES (true,1);
-- Existing grants have no witnessed catalog generation. Invalidate, never backfill as current.
ALTER TABLE public.erasure_execution_grant_events_v109
    ADD COLUMN role_catalog_epoch bigint NOT NULL DEFAULT 0 CHECK (role_catalog_epoch>=0);
ALTER TABLE public.erasure_execution_grant_events_v109 ALTER COLUMN role_catalog_epoch DROP DEFAULT;
CREATE FUNCTION public.guard_role_catalog_epoch_v110() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF TG_OP='UPDATE' AND NEW.singleton IS NOT DISTINCT FROM OLD.singleton AND NEW.epoch=OLD.epoch+1 THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V110_ROLE_CATALOG_EPOCH_IMMUTABLE';
END;
$$;
CREATE FUNCTION public.bump_role_catalog_epoch_v110() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF TG_RELID <> 'public.roles'::regclass OR TG_LEVEL <> 'STATEMENT' OR TG_WHEN <> 'AFTER' OR TG_NARGS<>0 THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V110_ROLE_CATALOG_TRIGGER_INVALID';
    END IF;
    -- This trigger sorts after the existing global and scoped epoch triggers.
    UPDATE public.erasure_role_catalog_epoch_v110 SET epoch=epoch+1 WHERE singleton;
    IF NOT FOUND THEN RAISE EXCEPTION 'V110_ROLE_CATALOG_EPOCH_MISSING'; END IF;
    RETURN NULL;
END;
$$;
CREATE TRIGGER trg_role_catalog_epoch_guard_v110 BEFORE INSERT OR UPDATE OR DELETE
ON public.erasure_role_catalog_epoch_v110 FOR EACH ROW EXECUTE FUNCTION public.guard_role_catalog_epoch_v110();
CREATE TRIGGER trg_role_catalog_epoch_truncate_v110 BEFORE TRUNCATE
ON public.erasure_role_catalog_epoch_v110 FOR EACH STATEMENT EXECUTE FUNCTION public.guard_role_catalog_epoch_v110();
CREATE TRIGGER trg_zz_role_catalog_epoch_v110 AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE
ON public.roles FOR EACH STATEMENT EXECUTE FUNCTION public.bump_role_catalog_epoch_v110();
ALTER TABLE public.erasure_role_catalog_epoch_v110 ENABLE ALWAYS TRIGGER trg_role_catalog_epoch_guard_v110;
ALTER TABLE public.erasure_role_catalog_epoch_v110 ENABLE ALWAYS TRIGGER trg_role_catalog_epoch_truncate_v110;
ALTER TABLE public.roles ENABLE ALWAYS TRIGGER trg_zz_role_catalog_epoch_v110;

CREATE OR REPLACE FUNCTION public.guard_execution_grant_event_v109() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
DECLARE previous public.erasure_execution_grant_events_v109%ROWTYPE;
        token_epoch bigint; org_epoch bigint; observed timestamptz;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V109_GRANT_HISTORY_APPEND_ONLY';
    END IF;
    IF session_user <> 'safeai_migrator' OR current_user <> session_user THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='V109_OFFLINE_GRANT_ADMIN_REQUIRED';
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V109_GRANT_REQUIRES_READ_COMMITTED';
    END IF;
    -- Lock live actor/org before epochs, matching auth mutation -> epoch order.
    -- Revocation remains possible after an actor was disabled, moved or deleted.
    IF NEW.event_type='GRANTED' THEN
        SELECT u.token_version,o.auth_version INTO token_epoch,org_epoch
        FROM public.users u JOIN public.organizations o ON o.id=u.organization_id
        WHERE u.id=NEW.approver_id AND o.id=NEW.organization_id AND u.enabled AND o.enabled
        FOR SHARE OF u,o;
        IF NOT FOUND OR NOT EXISTS (SELECT FROM public.user_roles ur JOIN public.roles rr ON rr.id=ur.role_id
            WHERE ur.user_id=NEW.approver_id AND rr.name IN ('ADMIN','USER'))
            OR EXISTS (SELECT FROM public.user_roles ur JOIN public.roles rr ON rr.id=ur.role_id
            WHERE ur.user_id=NEW.approver_id AND rr.name='SUPER_ADMIN') THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V109_GRANT_ACTOR_NOT_CURRENT';
        END IF;
    END IF;
    PERFORM 1 FROM public.erasure_execution_epochs_v106 WHERE singleton FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'V109_GLOBAL_EPOCH_MISSING'; END IF;
    IF NEW.event_type='GRANTED' AND (NOT EXISTS (SELECT FROM public.user_roles ur JOIN public.roles rr ON rr.id=ur.role_id
            WHERE ur.user_id=NEW.approver_id AND rr.name IN ('ADMIN','USER'))
        OR EXISTS (SELECT FROM public.user_roles ur JOIN public.roles rr ON rr.id=ur.role_id
            WHERE ur.user_id=NEW.approver_id AND rr.name='SUPER_ADMIN')) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V110_GRANT_ACTOR_NOT_CURRENT';
    END IF;
    SELECT * INTO previous FROM public.erasure_execution_grant_events_v109 g
    WHERE g.organization_id=NEW.organization_id AND g.approver_id=NEW.approver_id
    ORDER BY g.revision DESC LIMIT 1;
    observed := clock_timestamp();
    NEW.revision := coalesce(previous.revision,0)+1;
    NEW.recorded_by := session_user;
    NEW.recorded_at := observed;
    IF NEW.event_type='GRANTED' THEN
        IF previous.event_type='GRANTED' AND previous.expires_at>observed THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V109_ACTIVE_GRANT_EXISTS';
        END IF;
        IF NEW.expires_at IS NULL OR NEW.expires_at<=observed OR NEW.expires_at>observed+interval '24 hours' THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V109_GRANT_WINDOW_INVALID';
        END IF;
        SELECT epoch INTO NEW.role_catalog_epoch FROM public.erasure_role_catalog_epoch_v110 WHERE singleton;
        IF NOT FOUND THEN RAISE EXCEPTION 'V110_ROLE_CATALOG_EPOCH_MISSING'; END IF;
        NEW.approver_token_version := token_epoch;
        NEW.organization_auth_version := org_epoch;
        -- The V107 organization counter also invalidates a grant if an actor
        -- is disabled/re-enabled or moved without rotating its token version.
        NEW.organization_scope_epoch := coalesce((SELECT epoch FROM public.erasure_scoped_epochs_v107
            WHERE scope_kind='ORGANIZATION' AND organization_id=NEW.organization_id
                AND resource_id=NEW.organization_id),0);
    ELSIF NEW.event_type='REVOKED' THEN
        IF previous.event_type IS DISTINCT FROM 'GRANTED' OR previous.grant_id IS DISTINCT FROM NEW.grant_id THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V109_GRANT_NOT_REVOCABLE';
        END IF;
        NEW.role_catalog_epoch := previous.role_catalog_epoch;
        NEW.expires_at := previous.expires_at;
        NEW.approver_token_version := previous.approver_token_version;
        NEW.organization_auth_version := previous.organization_auth_version;
        NEW.organization_scope_epoch := previous.organization_scope_epoch;
    ELSE
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V109_UNKNOWN_GRANT_EVENT';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION public.observe_execution_authority_v109(p_request uuid,p_org uuid,p_approver uuid)
RETURNS TABLE(grant_id uuid,grant_revision bigint,grant_expires_at timestamptz,observed_at timestamptz,
    owner_id uuid,reviewer_id uuid,chat_id uuid,case_version bigint,resource_version bigint,review_version bigint,
    hold_revision bigint,owner_token_version bigint,reviewer_token_version bigint,approver_token_version bigint,
    organization_auth_version bigint,policy_version bigint,authority_epoch bigint,all_holds_epoch bigint,intake_digest text)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF session_user <> 'safeai_erasure_authority_source' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='V109_AUTHORITY_SOURCE_LOGIN_REQUIRED';
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V109_SOURCE_REQUIRES_READ_COMMITTED';
    END IF;
    IF has_database_privilege(session_user,current_database(),'CREATE,TEMP')
        OR NOT has_database_privilege(session_user,current_database(),'CONNECT')
        OR has_schema_privilege(session_user,'public','CREATE')
        OR NOT EXISTS (SELECT FROM pg_roles p WHERE p.rolname=session_user
            AND NOT (p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid)) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='V110_UNSAFE_AUTHORITY_SOURCE';
    END IF;
    RETURN QUERY
    SELECT g.grant_id,g.revision,g.expires_at,statement_timestamp(),r.requested_by_user_id,v.updated_by_user_id,
        c.id,r.version,c.version,v.review_version,v.hold_revision,u.token_version,reviewer.token_version,
        approver.token_version,o.auth_version,p.version,e.authority_epoch,e.all_holds_epoch,r.request_digest::text
    FROM public.erasure_requests_v103 r
    JOIN public.erasure_reviews_v105 v ON v.request_id=r.id AND v.organization_id=r.organization_id
        AND v.requester_user_id=r.requested_by_user_id
    JOIN public.chat_sessions c ON c.id=r.resource_id AND c.organization_id=r.organization_id AND c.user_id=r.requested_by_user_id
    JOIN public.users u ON u.id=r.requested_by_user_id AND u.organization_id=r.organization_id
    JOIN public.users reviewer ON reviewer.id=v.updated_by_user_id AND reviewer.organization_id=r.organization_id
    JOIN public.users approver ON approver.id=p_approver AND approver.organization_id=r.organization_id
    JOIN public.organizations o ON o.id=r.organization_id
    JOIN public.platform_erasure_policy_v102 p ON p.singleton
    JOIN public.erasure_execution_epochs_v106 e ON e.singleton
    JOIN LATERAL (SELECT x.* FROM public.erasure_execution_grant_events_v109 x
        WHERE x.organization_id=p_org AND x.approver_id=p_approver ORDER BY x.revision DESC LIMIT 1) g ON true
    WHERE r.id=p_request AND r.organization_id=p_org AND r.resource_type='CHAT' AND r.operation='REDACT_CONTENT'
        AND r.scope='FULL_CHAT_CONTENT' AND r.state='SUBMITTED' AND v.review_state='APPROVED_REVIEW_ONLY'
        AND u.enabled AND reviewer.enabled AND approver.enabled AND o.enabled AND p.chat_allowed
        AND u.id<>reviewer.id AND u.id<>approver.id AND reviewer.id<>approver.id
        AND g.role_catalog_epoch=(SELECT epoch FROM public.erasure_role_catalog_epoch_v110 WHERE singleton)
        AND g.event_type='GRANTED' AND g.expires_at>statement_timestamp()
        AND g.approver_token_version=approver.token_version AND g.organization_auth_version=o.auth_version
        AND g.organization_scope_epoch=coalesce((SELECT se.epoch FROM public.erasure_scoped_epochs_v107 se
            WHERE se.scope_kind='ORGANIZATION' AND se.organization_id=p_org AND se.resource_id=p_org),0)
        AND c.version=r.expected_resource_version AND c.archived_at IS NOT NULL AND c.erasure_state='AVAILABLE'
        AND NOT EXISTS (SELECT FROM public.user_roles ur JOIN public.roles rr ON rr.id=ur.role_id
            WHERE ur.user_id IN (u.id,reviewer.id,approver.id) AND rr.name='SUPER_ADMIN')
        AND (SELECT count(DISTINCT ur.user_id) FROM public.user_roles ur JOIN public.roles rr ON rr.id=ur.role_id
            WHERE ur.user_id IN (u.id,reviewer.id,approver.id) AND rr.name IN ('ADMIN','USER'))=3
        AND EXISTS (SELECT FROM public.erasure_review_authorities_v105 a WHERE a.organization_id=p_org
            AND a.user_id=reviewer.id AND a.authority='REVIEW' AND a.enabled)
        AND EXISTS (SELECT FROM public.erasure_review_events_v105 ev WHERE ev.request_id=r.id AND ev.organization_id=p_org
            AND ev.review_version=v.review_version AND ev.actor_user_id=reviewer.id AND ev.event_code='APPROVED_REVIEW_ONLY')
        AND NOT EXISTS (SELECT FROM public.chat_retention_holds_v86 h WHERE h.chat_id=c.id AND h.organization_id=p_org AND h.released_at IS NULL)
        AND NOT EXISTS (SELECT FROM public.erasure_review_holds_v105 h JOIN public.erasure_requests_v103 other
            ON other.id=h.request_id AND other.organization_id=h.organization_id
            WHERE other.organization_id=p_org AND other.resource_type='CHAT' AND other.resource_id=c.id AND h.released_at IS NULL)
        AND NOT public.chat_has_active_execution_v86(c.id)
        AND NOT EXISTS (SELECT FROM public.chat_erasure_operations_v86 op WHERE op.chat_id=c.id
            AND op.organization_id=p_org AND op.state<>'CANCELLED');
END;
$$;
REVOKE ALL ON public.erasure_role_catalog_epoch_v110 FROM PUBLIC,safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker,safeai_chat_erasure_operator,safeai_knowledge_erasure_operator,safeai_erasure_authority_source;
REVOKE ALL ON FUNCTION public.guard_role_catalog_epoch_v110(),public.bump_role_catalog_epoch_v110() FROM PUBLIC,safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker,safeai_chat_erasure_operator,safeai_knowledge_erasure_operator,safeai_erasure_authority_source;
-- If V109 was populated, invalidate already signed candidates as well as the grants.
DO $invalidate$
BEGIN
    IF EXISTS (SELECT FROM public.erasure_execution_grant_events_v109) THEN
        UPDATE public.erasure_execution_epochs_v106 SET authority_epoch=authority_epoch+1 WHERE singleton;
        IF NOT FOUND THEN RAISE EXCEPTION 'V110_GLOBAL_EPOCH_MISSING'; END IF;
        UPDATE public.erasure_scoped_epochs_v107 SET epoch=epoch+1 WHERE scope_kind='PLATFORM'
            AND organization_id='00000000-0000-0000-0000-000000000000' AND resource_id=organization_id;
        IF NOT FOUND THEN RAISE EXCEPTION 'V110_PLATFORM_EPOCH_MISSING'; END IF;
    END IF;
END;
$invalidate$;
