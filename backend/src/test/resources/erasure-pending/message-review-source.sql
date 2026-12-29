-- R3b.5f.2b.3. Disposable PG16 only. Install in one transaction after message-resource-source.sql.
-- Only the isolated fixture administrator inserts these observations. NO production approval writer.
-- V103/V105 FULL_CHAT_CONTENT decisions and V109 CHAT grants cannot authorize a message.
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='2s';
DO $guard$
BEGIN
    IF current_database()<>'safeai_message_source_disposable' OR current_user<>'safeai_migrator'
       OR session_user<>current_user OR pg_is_in_recovery()
       OR current_setting('server_version_num')::int NOT BETWEEN 160000 AND 169999
       OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='113' AND success
                     AND installed_by='safeai_migrator')
       OR to_regprocedure('public.observe_message_resource_lab(uuid,uuid,uuid,text)') IS NULL
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace
                  AND proname IN ('apply_message_r3b','observe_message_review_lab'))
       OR EXISTS (SELECT FROM public.message_admission_r3b)
       OR EXISTS (SELECT FROM public.message_journal_r3b)
       OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname='safeai_message_review_reader_lab'
           AND rolcanlogin AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls OR rolinherit))
    THEN RAISE EXCEPTION 'Expected sealed disposable message review source'; END IF;
END $guard$;

-- Each case is a frozen single-use request. Corrections need a new request and operation, never an update.
CREATE TABLE public.message_review_cases_lab (
    operation_id uuid PRIMARY KEY, deployment_id uuid NOT NULL, request_id uuid NOT NULL UNIQUE,
    case_id uuid NOT NULL UNIQUE, permit_id uuid NOT NULL UNIQUE,
    tenant_id uuid NOT NULL, owner_id uuid NOT NULL, chat_id uuid NOT NULL, message_id uuid NOT NULL,
    scope text NOT NULL CHECK (scope IN ('MESSAGE_CONTENT','AI_RESPONSE_CONTENT')),
    reviewer_id uuid NOT NULL, approver_id uuid NOT NULL,
    case_version bigint NOT NULL, chat_version bigint NOT NULL, review_version bigint NOT NULL,
    owner_token_version bigint NOT NULL, reviewer_token_version bigint NOT NULL, approver_token_version bigint NOT NULL,
    auth_version bigint NOT NULL, policy_version bigint NOT NULL, authority_epoch bigint NOT NULL,
    holds_epoch bigint NOT NULL, role_catalog_epoch bigint NOT NULL CHECK (role_catalog_epoch>0),
    intake_digest text COLLATE "C" NOT NULL CHECK (intake_digest~'^[0-9a-f]{64}$'),
    manifest_digest text COLLATE "C" NOT NULL CHECK (manifest_digest~'^[0-9a-f]{64}$'),
    evidence_digest text COLLATE "C" NOT NULL CHECK (evidence_digest~'^[0-9a-f]{64}$'),
    resource_digest text COLLATE "C" NOT NULL CHECK (resource_digest~'^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (isfinite(created_at)),
    CHECK ('00000000-0000-0000-0000-000000000000'::uuid NOT IN
        (deployment_id,operation_id,request_id,case_id,permit_id,tenant_id,owner_id,chat_id,message_id,reviewer_id,approver_id)),
    CHECK (owner_id<>reviewer_id AND owner_id<>approver_id AND reviewer_id<>approver_id),
    CHECK (least(case_version,chat_version,review_version,owner_token_version,reviewer_token_version,
        approver_token_version,auth_version,policy_version,authority_epoch,holds_epoch)>=0)
);
CREATE TABLE public.message_review_grants_lab (
    operation_id uuid PRIMARY KEY REFERENCES public.message_review_cases_lab(operation_id),
    grant_id uuid NOT NULL UNIQUE, approver_id uuid NOT NULL, operator_id uuid NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(), expires_at timestamptz NOT NULL,
    CHECK (operator_id<>approver_id AND '00000000-0000-0000-0000-000000000000'::uuid NOT IN
        (grant_id,approver_id,operator_id)),
    CHECK (isfinite(recorded_at) AND isfinite(expires_at) AND recorded_at<expires_at
        AND expires_at<=recorded_at+interval '5 minutes')
);
CREATE TABLE public.message_review_decisions_lab (
    operation_id uuid NOT NULL REFERENCES public.message_review_cases_lab(operation_id),
    purpose text NOT NULL CHECK (purpose IN ('REVIEW','APPROVAL')),
    actor_id uuid NOT NULL, proof_id uuid NOT NULL UNIQUE, accepted boolean NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(recorded_at)),
    CHECK ('00000000-0000-0000-0000-000000000000'::uuid NOT IN (actor_id,proof_id)),
    PRIMARY KEY (operation_id,purpose), UNIQUE (operation_id,actor_id)
);
-- A withdrawal, message hold or grant revocation burns this operation permanently.
CREATE TABLE public.message_review_revocations_lab (
    operation_id uuid PRIMARY KEY REFERENCES public.message_review_cases_lab(operation_id),
    revoked_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(revoked_at))
);
CREATE FUNCTION public.reject_message_review_change_lab() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='MESSAGE_REVIEW_IMMUTABLE';
END $$;
REVOKE ALL ON FUNCTION public.reject_message_review_change_lab() FROM PUBLIC;
DO $private$
DECLARE t regclass;
BEGIN
    FOREACH t IN ARRAY ARRAY['public.message_review_cases_lab'::regclass,'public.message_review_grants_lab'::regclass,
        'public.message_review_decisions_lab'::regclass,'public.message_review_revocations_lab'::regclass] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %s FROM PUBLIC,safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker',t);
        IF EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL
            aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) a WHERE c.oid=t AND a.grantee<>c.relowner)
        THEN RAISE EXCEPTION 'Unexpected message review grants'; END IF;
        EXECUTE format('CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON %s
            FOR EACH STATEMENT EXECUTE FUNCTION public.reject_message_review_change_lab()',t);
        EXECUTE format('ALTER TABLE %s ENABLE ALWAYS TRIGGER immutable',t);
    END LOOP;
END $private$;

CREATE FUNCTION public.observe_message_review_lab(p_operation uuid)
RETURNS TABLE(deployment_id uuid,operation_id uuid,request_id uuid,case_id uuid,tenant_id uuid,
    owner_id uuid,chat_id uuid,message_id uuid,scope text,reviewer_id uuid,approver_id uuid,
    case_version bigint,chat_version bigint,review_version bigint,owner_token_version bigint,
    reviewer_token_version bigint,approver_token_version bigint,auth_version bigint,policy_version bigint,
    authority_epoch bigint,holds_epoch bigint,intake_digest text,manifest_digest text,evidence_digest text,
    permit_id uuid,resource_digest text,role_catalog_epoch bigint,approved_at timestamptz,
    observed_at timestamptz,expires_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER
SET search_path=pg_catalog,pg_temp SET timezone='UTC' SET lock_timeout='2s' AS $source$
BEGIN
    IF current_database()<>'safeai_message_source_disposable' OR pg_is_in_recovery()
       OR session_user<>'safeai_message_review_reader_lab' OR current_user<>'safeai_migrator'
       OR current_setting('transaction_isolation')<>'read committed'
       OR current_setting('transaction_read_only')<>'on'
       OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname=session_user AND r.rolcanlogin
            AND (r.rolvaliduntil IS NULL OR r.rolvaliduntil>statement_timestamp())
            AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls OR r.rolinherit)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid))
       OR has_database_privilege(session_user,current_database(),'CREATE,TEMP')
       OR NOT has_database_privilege(session_user,current_database(),'CONNECT')
       OR has_database_privilege(session_user,current_database(),'CONNECT WITH GRANT OPTION')
       OR NOT has_schema_privilege(session_user,'public','USAGE')
       OR has_schema_privilege(session_user,'public','CREATE')
       OR has_schema_privilege(session_user,'public','USAGE WITH GRANT OPTION')
       OR EXISTS (SELECT FROM pg_namespace n WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast','public')
           AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
           AND has_schema_privilege(session_user,n.oid,'USAGE,CREATE'))
       OR EXISTS (SELECT FROM pg_shdepend d WHERE d.refclassid='pg_authid'::regclass
           AND d.refobjid=session_user::regrole AND d.deptype='o')
       OR EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
           WHERE a.grantee=session_user::regrole)
       OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
           WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast')
           AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
           AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
             has_table_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
             OR has_any_column_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,REFERENCES')
             WHEN c.relkind='S' THEN has_sequence_privilege(session_user,c.oid,'USAGE,SELECT,UPDATE') ELSE false END)
       OR EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
           WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast')
             AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$' AND
             (has_function_privilege(session_user,p.oid,'EXECUTE') IS DISTINCT FROM
                (p.oid='public.observe_message_review_lab(uuid)'::regprocedure)
              OR has_function_privilege(session_user,p.oid,'EXECUTE WITH GRANT OPTION')))
       OR NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid='public.observe_message_review_lab(uuid)'::regprocedure
           AND p.proowner='safeai_migrator'::regrole AND p.prosecdef AND p.proretset
           AND p.provolatile='s' AND p.proparallel='u'
           AND cardinality(p.proconfig)=3
           AND p.proconfig @> ARRAY['search_path=pg_catalog, pg_temp','lock_timeout=2s']
           AND EXISTS (SELECT FROM unnest(p.proconfig) AS cfg(setting) WHERE lower(cfg.setting)='timezone=utc'))
       OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
           WHERE p.oid='public.observe_message_review_lab(uuid)'::regprocedure
             AND a.grantee<>p.proowner AND NOT (a.grantee=session_user::regrole
                AND a.privilege_type='EXECUTE' AND NOT a.is_grantable AND a.grantor=p.proowner))
    THEN RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_MESSAGE_REVIEW_SOURCE'; END IF;

    -- A stale case must not follow a re-grant, role reassignment or hold add/remove cycle.
    IF (SELECT count(*) FROM pg_trigger t WHERE t.tgrelid IN
            ('public.message_review_cases_lab'::regclass,'public.message_review_grants_lab'::regclass,
             'public.message_review_decisions_lab'::regclass,'public.message_review_revocations_lab'::regclass)
            AND t.tgname='immutable' AND t.tgenabled='A' AND t.tgtype=58 AND t.tgqual IS NULL
            AND t.tgfoid='public.reject_message_review_change_lab()'::regprocedure)<>4
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) x
            WHERE c.oid IN ('public.message_review_cases_lab'::regclass,'public.message_review_grants_lab'::regclass,
                'public.message_review_decisions_lab'::regclass,'public.message_review_revocations_lab'::regclass)
            AND (c.relowner<>current_user::regrole OR x.grantee<>c.relowner))
       OR EXISTS (SELECT FROM pg_attribute a WHERE a.attrelid IN
            ('public.message_review_cases_lab'::regclass,'public.message_review_grants_lab'::regclass,
             'public.message_review_decisions_lab'::regclass,'public.message_review_revocations_lab'::regclass)
            AND a.attacl IS NOT NULL AND cardinality(a.attacl)>0)
    THEN RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_MESSAGE_REVIEW_LEDGER'; END IF;

    RETURN QUERY
    SELECT b.deployment_id,b.operation_id,b.request_id,b.case_id,b.tenant_id,b.owner_id,b.chat_id,b.message_id,
        b.scope,b.reviewer_id,b.approver_id,b.case_version,b.chat_version,b.review_version,b.owner_token_version,
        b.reviewer_token_version,b.approver_token_version,b.auth_version,b.policy_version,b.authority_epoch,
        b.holds_epoch,b.intake_digest,b.manifest_digest,b.evidence_digest,b.permit_id,b.resource_digest,
        b.role_catalog_epoch,a.recorded_at,statement_timestamp(),g.expires_at
    FROM public.message_review_cases_lab b
    JOIN public.message_review_grants_lab g ON g.operation_id=b.operation_id AND g.approver_id=b.approver_id
    JOIN public.message_review_decisions_lab r ON r.operation_id=b.operation_id
        AND r.purpose='REVIEW' AND r.actor_id=b.reviewer_id AND r.accepted
    JOIN public.message_review_decisions_lab a ON a.operation_id=b.operation_id
        AND a.purpose='APPROVAL' AND a.actor_id=b.approver_id AND a.accepted
    JOIN public.organizations o ON o.id=b.tenant_id AND o.enabled AND o.auth_version=b.auth_version
    JOIN public.users u ON u.id=b.owner_id AND u.organization_id=o.id AND u.enabled AND u.token_version=b.owner_token_version
    JOIN public.users v ON v.id=b.reviewer_id AND v.organization_id=o.id AND v.enabled AND v.token_version=b.reviewer_token_version
    JOIN public.users w ON w.id=b.approver_id AND w.organization_id=o.id AND w.enabled AND w.token_version=b.approver_token_version
    JOIN public.erasure_review_authorities_v105 ra ON ra.organization_id=o.id AND ra.user_id=v.id AND ra.enabled
        AND ra.authority='REVIEW'
    JOIN public.platform_erasure_policy_v102 p ON p.singleton AND p.chat_allowed AND p.version=b.policy_version
    JOIN public.erasure_execution_epochs_v106 e ON e.singleton AND e.authority_epoch=b.authority_epoch
        AND e.all_holds_epoch=b.holds_epoch
    JOIN public.erasure_role_catalog_epoch_v110 rc ON rc.singleton AND rc.epoch=b.role_catalog_epoch
    JOIN public.chat_sessions c ON c.organization_id=o.id AND c.user_id=u.id AND c.id=b.chat_id AND c.version=b.chat_version
    JOIN public.chat_messages m ON m.session_id=c.id AND m.organization_id=o.id AND m.id=b.message_id
    WHERE b.operation_id=p_operation AND g.operator_id NOT IN (u.id,v.id,w.id)
      AND b.created_at<=g.recorded_at AND g.recorded_at<=r.recorded_at AND r.recorded_at<a.recorded_at
      AND a.recorded_at<=statement_timestamp() AND g.expires_at>statement_timestamp()
      AND NOT EXISTS (SELECT FROM public.message_review_revocations_lab x WHERE x.operation_id=b.operation_id)
      AND NOT EXISTS (SELECT FROM public.user_roles ur JOIN public.roles rr ON rr.id=ur.role_id
            WHERE ur.user_id IN (u.id,v.id,w.id) AND rr.name='SUPER_ADMIN')
      AND (SELECT count(DISTINCT ur.user_id) FROM public.user_roles ur JOIN public.roles rr ON rr.id=ur.role_id
            WHERE ur.user_id IN (u.id,v.id,w.id) AND rr.name IN ('ADMIN','USER'))=3
      AND c.archived_at IS NULL AND c.erasure_state='AVAILABLE'
      AND m.status='COMPLETED' AND m.content<>'[СОДЕРЖИМОЕ УДАЛЕНО]'
      AND ((b.scope='MESSAGE_CONTENT' AND m.role='USER' AND m.reply_to_message_id IS NULL)
        OR (b.scope='AI_RESPONSE_CONTENT' AND m.role='ASSISTANT' AND m.reply_to_message_id IS NOT NULL))
      AND public.chat_has_active_execution_v86(c.id) IS FALSE
      AND NOT EXISTS (SELECT FROM public.chat_erasure_operations_v86 op WHERE op.chat_id=c.id
          AND op.organization_id=o.id AND op.state<>'CANCELLED')
      AND NOT EXISTS (SELECT FROM public.chat_retention_holds_v86 h
          WHERE h.chat_id=c.id AND h.organization_id=o.id AND h.released_at IS NULL)
      AND NOT EXISTS (SELECT FROM public.erasure_review_holds_v105 h JOIN public.erasure_requests_v103 q
          ON q.id=h.request_id AND q.organization_id=h.organization_id
          WHERE q.organization_id=o.id AND h.released_at IS NULL
            AND ((q.resource_type='CHAT' AND q.resource_id=c.id)
              OR (q.resource_type='USER_ACCOUNT' AND q.resource_id IN (u.id,v.id,w.id))
              OR q.resource_type='ORGANIZATION'));
END $source$;
REVOKE ALL ON FUNCTION public.observe_message_review_lab(uuid) FROM PUBLIC,
    safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker,
    safeai_erasure_authority_source,safeai_erasure_inventory_source;
GRANT EXECUTE ON FUNCTION public.observe_message_review_lab(uuid) TO safeai_message_review_reader_lab;
