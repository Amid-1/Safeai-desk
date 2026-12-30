-- R3b.5f.2b.1: READ-ONLY inventory of an actual Backend message.
-- Install only as the isolated migrator in a fresh disposable acceptance DB,
-- in one transaction AFTER V113. No production Flyway/ACL or signing changes.
SET LOCAL search_path=pg_catalog,pg_temp;
DO $guard$
BEGIN
    IF current_database()<>'safeai_message_source_disposable'
       OR current_user<>'safeai_migrator' OR session_user<>current_user
       OR current_setting('server_version_num')::int NOT BETWEEN 160000 AND 169999
       OR pg_is_in_recovery()
       OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='113' AND success
                     AND installed_by='safeai_migrator')
       OR EXISTS (SELECT FROM public.message_admission_r3b)
       OR EXISTS (SELECT FROM public.message_journal_r3b)
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace
                  AND proname IN ('apply_message_r3b','observe_message_resource_lab'))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname='safeai_message_resource_reader_lab'
           AND rolcanlogin AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls OR rolinherit))
    THEN RAISE EXCEPTION 'Expected sealed disposable message resource source'; END IF;
END $guard$;

CREATE FUNCTION public.observe_message_resource_lab(p_tenant uuid,p_chat uuid,p_message uuid,p_scope text)
RETURNS TABLE(tenant_id uuid,owner_id uuid,chat_id uuid,message_id uuid,scope text,
    chat_version bigint,owner_token_version bigint,auth_version bigint,policy_version bigint,
    authority_epoch bigint,holds_epoch bigint,role_catalog_epoch bigint,
    reply_to uuid,replies bigint,turns bigint,retrievals bigint,unmasked_queries bigint,
    passports bigint,citations bigint,provider_reference boolean,resource_digest text,observed_at timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER
SET search_path=pg_catalog,pg_temp SET timezone='UTC' SET lock_timeout='2s' AS $source$
BEGIN
    IF current_database()<>'safeai_message_source_disposable' OR pg_is_in_recovery()
       OR session_user<>'safeai_message_resource_reader_lab' OR current_user<>'safeai_migrator'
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
                (p.oid='public.observe_message_resource_lab(uuid,uuid,uuid,text)'::regprocedure)
              OR has_function_privilege(session_user,p.oid,'EXECUTE WITH GRANT OPTION')))
       OR NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid='public.observe_message_resource_lab(uuid,uuid,uuid,text)'::regprocedure
           AND p.proowner='safeai_migrator'::regrole AND p.prosecdef AND p.proretset
           AND p.provolatile='s' AND p.proparallel='u'
           AND cardinality(p.proconfig)=3
           AND p.proconfig @> ARRAY['search_path=pg_catalog, pg_temp','lock_timeout=2s']
           AND EXISTS (SELECT FROM unnest(p.proconfig) AS cfg(setting) WHERE lower(cfg.setting)='timezone=utc'))
       OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
           WHERE p.oid='public.observe_message_resource_lab(uuid,uuid,uuid,text)'::regprocedure
             AND a.grantee<>p.proowner AND NOT (a.grantee=session_user::regrole
                AND a.privilege_type='EXECUTE' AND NOT a.is_grantable AND a.grantor=p.proowner))
    THEN RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_MESSAGE_RESOURCE_SOURCE'; END IF;
    IF p_tenant IS NULL OR p_chat IS NULL OR p_message IS NULL
       OR '00000000-0000-0000-0000-000000000000'::uuid IN (p_tenant,p_chat,p_message)
       OR p_scope IS NULL OR p_scope NOT IN ('MESSAGE_CONTENT','AI_RESPONSE_CONTENT') THEN RETURN; END IF;
    -- One committed statement snapshot. All IDs, owner, versions and dependency
    -- state come from Backend rows. A selector locates data, never grants authority.
    -- Limit+1 rejects larger graphs. No truncation or arbitrary partial snapshot.
    RETURN QUERY
    SELECT c.organization_id,c.user_id,c.id,m.id,p_scope,
        c.version::bigint,u.token_version::bigint,o.auth_version::bigint,p.version,
        e.authority_epoch,e.all_holds_epoch,rc.epoch,m.reply_to_message_id,
        cardinality(children.ids)::bigint,cardinality(turn_rows.ids)::bigint,
        cardinality(retrieval_rows.ids)::bigint,cardinality(retrieval_rows.unmasked)::bigint,
        cardinality(passport_rows.ids)::bigint,cardinality(citation_rows.ids)::bigint,
        (m.provider_message_id IS NOT NULL OR m.provider_request_id IS NOT NULL OR turn_rows.dispatched),
        -- Private resource commitment, NOT the final signed manifest. Do not log or publish it.
        encode(sha256(convert_to(jsonb_build_array('SAFEAI_MESSAGE_RESOURCE_OBSERVATION_LAB_V1',
            c.organization_id,c.user_id,c.id,m.id,p_scope,c.version,u.token_version,o.auth_version,
            p.version,e.authority_epoch,e.all_holds_epoch,rc.epoch,
            m.content,m.reply_to_message_id,m.role,m.status,m.provider_message_id,m.provider_request_id,
            children.ids,turn_rows.ids,turn_rows.dispatched,retrieval_rows.ids,retrieval_rows.unmasked,
            passport_rows.ids,citation_rows.ids)::text,'UTF8')),'hex'),statement_timestamp()
    FROM public.chat_sessions c JOIN public.chat_messages m
        ON m.session_id=c.id AND m.organization_id=c.organization_id
    JOIN public.users u ON u.id=c.user_id AND u.organization_id=c.organization_id
    JOIN public.organizations o ON o.id=c.organization_id
    JOIN public.platform_erasure_policy_v102 p ON p.singleton
    JOIN public.erasure_execution_epochs_v106 e ON e.singleton
    JOIN public.erasure_role_catalog_epoch_v110 rc ON rc.singleton
    CROSS JOIN LATERAL (SELECT ARRAY(SELECT a.id FROM public.chat_messages a
        WHERE a.reply_to_message_id=m.id AND a.session_id=c.id AND a.organization_id=c.organization_id
        ORDER BY a.id LIMIT 10001) ids) children
    CROSS JOIN LATERAL (SELECT ARRAY(SELECT t.id FROM public.chat_turns t
        WHERE t.session_id=c.id AND t.organization_id=c.organization_id AND t.user_id=c.user_id
         AND (t.user_message_id=m.id OR t.assistant_message_id=m.id)
        ORDER BY t.id LIMIT 10001) ids,
        EXISTS(SELECT FROM public.chat_turns t WHERE t.session_id=c.id
         AND t.organization_id=c.organization_id AND t.user_id=c.user_id
         AND (t.user_message_id=m.id OR t.assistant_message_id=m.id) AND t.provider_call_started_at IS NOT NULL) dispatched
    ) turn_rows
    CROSS JOIN LATERAL (SELECT
        ARRAY(SELECT r.id FROM public.knowledge_retrieval_runs r WHERE r.chat_turn_id=ANY(turn_rows.ids)
          AND r.organization_id=c.organization_id AND r.user_id=c.user_id ORDER BY r.id LIMIT 10001) ids,
        ARRAY(SELECT r.id FROM public.knowledge_retrieval_runs r WHERE r.chat_turn_id=ANY(turn_rows.ids)
          AND r.organization_id=c.organization_id AND r.user_id=c.user_id
          AND r.query_text IS DISTINCT FROM '[REDACTED:SHA256_ONLY]' ORDER BY r.id LIMIT 10001) unmasked
    ) retrieval_rows
    CROSS JOIN LATERAL (SELECT ARRAY(SELECT a.id FROM public.knowledge_answer_passports a
        WHERE a.chat_turn_id=ANY(turn_rows.ids) AND a.organization_id=c.organization_id
          AND a.user_id=c.user_id AND a.chat_id=c.id ORDER BY a.id LIMIT 10001) ids) passport_rows
    CROSS JOIN LATERAL (SELECT ARRAY(SELECT x.id FROM public.knowledge_answer_citations x
        WHERE x.answer_passport_id=ANY(passport_rows.ids) AND x.organization_id=c.organization_id
        ORDER BY x.id LIMIT 10001) ids) citation_rows
    WHERE c.organization_id=p_tenant AND c.id=p_chat AND m.id=p_message
      AND c.archived_at IS NULL AND c.erasure_state='AVAILABLE'
      AND u.enabled AND o.enabled AND p.chat_allowed
      AND EXISTS (SELECT FROM public.user_roles ur JOIN public.roles r ON r.id=ur.role_id
                  WHERE ur.user_id=u.id AND r.name IN ('ADMIN','USER'))
      AND NOT EXISTS (SELECT FROM public.user_roles ur JOIN public.roles r ON r.id=ur.role_id
                  WHERE ur.user_id=u.id AND r.name='SUPER_ADMIN')
      AND m.status='COMPLETED' AND m.content<>'[СОДЕРЖИМОЕ УДАЛЕНО]'
      AND ((p_scope='MESSAGE_CONTENT' AND m.role='USER' AND m.reply_to_message_id IS NULL)
        OR (p_scope='AI_RESPONSE_CONTENT' AND m.role='ASSISTANT' AND EXISTS (
            SELECT FROM public.chat_messages a WHERE a.id=m.reply_to_message_id
              AND a.session_id=c.id AND a.organization_id=c.organization_id AND a.role='USER')))
      AND NOT EXISTS (SELECT FROM public.chat_retention_holds_v86 h
          WHERE h.chat_id=c.id AND h.organization_id=c.organization_id AND h.released_at IS NULL)
      AND NOT EXISTS (SELECT FROM public.erasure_review_holds_v105 h JOIN public.erasure_requests_v103 q
          ON q.id=h.request_id AND q.organization_id=h.organization_id
          WHERE q.organization_id=c.organization_id AND q.resource_type='CHAT'
            AND q.resource_id=c.id AND h.released_at IS NULL)
      AND public.chat_has_active_execution_v86(c.id) IS FALSE
      AND NOT EXISTS (SELECT FROM public.chat_turns t WHERE t.session_id=c.id
          AND (t.state IS NULL OR t.state NOT IN ('SUCCEEDED','FAILED') OR t.outcome_ambiguous IS NOT FALSE))
      AND NOT EXISTS (SELECT FROM public.chat_erasure_operations_v86 op WHERE op.chat_id=c.id
          AND op.organization_id=c.organization_id AND op.state<>'CANCELLED')
      AND cardinality(children.ids)<=10000 AND cardinality(turn_rows.ids)<=10000
      AND cardinality(retrieval_rows.ids)<=10000 AND cardinality(retrieval_rows.unmasked)<=10000
      AND cardinality(passport_rows.ids)<=10000 AND cardinality(citation_rows.ids)<=10000;
END $source$;
REVOKE ALL ON FUNCTION public.observe_message_resource_lab(uuid,uuid,uuid,text) FROM PUBLIC,
    safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker,
    safeai_erasure_authority_source,safeai_erasure_inventory_source;
GRANT EXECUTE ON FUNCTION public.observe_message_resource_lab(uuid,uuid,uuid,text)
    TO safeai_message_resource_reader_lab;
