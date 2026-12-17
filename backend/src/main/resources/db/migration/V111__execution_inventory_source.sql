-- V111: metadata-only independent Inventory observation. No signing, execution or writes.
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '120s';
SET LOCAL search_path = pg_catalog, pg_temp;
DO $preflight$
DECLARE role_name constant text := 'safeai_erasure_inventory_source';
BEGIN
    IF current_user <> 'safeai_migrator' OR session_user <> current_user
        OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='110' AND success AND installed_by='safeai_migrator' AND checksum=1419249503)
        OR EXISTS (SELECT FROM public.flyway_schema_history WHERE version='111') THEN
        RAISE EXCEPTION 'V111 requires isolated migrator and accepted V110';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles p WHERE p.rolname=role_name
        AND NOT (p.rolcanlogin OR p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit)
        AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid)) THEN
        RAISE EXCEPTION 'V111 unsafe or missing inventory role';
    END IF;
    IF has_database_privilege(role_name,current_database(),'CREATE,TEMP')
        OR NOT has_database_privilege(role_name,current_database(),'CONNECT')
        OR has_schema_privilege(role_name,'public','CREATE')
        OR NOT has_schema_privilege(role_name,'public','USAGE')
        OR has_database_privilege(role_name,current_database(),'CONNECT WITH GRANT OPTION')
        OR has_schema_privilege(role_name,'public','USAGE WITH GRANT OPTION')
        OR EXISTS (SELECT FROM pg_namespace n WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
            AND n.nspname<>'public' AND has_schema_privilege(role_name,n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_shdepend d WHERE d.refclassid='pg_authid'::regclass
            AND d.refobjid=role_name::regrole AND d.deptype='o')
        OR EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) x
            WHERE x.grantee=role_name::regrole)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$' AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                (has_table_privilege(role_name,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
              OR has_any_column_privilege(role_name,c.oid,'SELECT,INSERT,UPDATE,REFERENCES')) ELSE false END)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$' AND CASE WHEN c.relkind='S' THEN has_sequence_privilege(role_name,c.oid,'USAGE,SELECT,UPDATE') ELSE false END)
        OR EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
            AND has_function_privilege(role_name,p.oid,'EXECUTE')) THEN
        RAISE EXCEPTION 'V111 unexpected effective inventory privileges';
    END IF;
END;
$preflight$;

CREATE FUNCTION public.observe_execution_inventory_v111(p_request uuid,p_org uuid)
RETURNS TABLE(request_id uuid,organization_id uuid,owner_id uuid,chat_id uuid,
    case_version bigint,resource_version bigint,intake_digest text,observed_at timestamptz,
    message_ids uuid[],retrieval_run_ids uuid[])
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $inventory$
BEGIN
    IF session_user <> 'safeai_erasure_inventory_source' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='V111_INVENTORY_SOURCE_LOGIN_REQUIRED';
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V111_SOURCE_REQUIRES_READ_COMMITTED';
    END IF;
    IF has_database_privilege(session_user,current_database(),'CREATE,TEMP')
        OR NOT has_database_privilege(session_user,current_database(),'CONNECT')
        OR has_schema_privilege(session_user,'public','CREATE')
        OR NOT has_schema_privilege(session_user,'public','USAGE')
        OR has_database_privilege(session_user,current_database(),'CONNECT WITH GRANT OPTION')
        OR has_schema_privilege(session_user,'public','USAGE WITH GRANT OPTION')
        OR EXISTS (SELECT FROM pg_namespace n WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
            AND n.nspname<>'public' AND has_schema_privilege(session_user,n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_shdepend d WHERE d.refclassid='pg_authid'::regclass
            AND d.refobjid=session_user::regrole AND d.deptype='o')
        OR EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) x
            WHERE x.grantee=session_user::regrole)
        OR NOT EXISTS (SELECT FROM pg_roles p WHERE p.rolname=session_user AND p.rolcanlogin
            AND (p.rolvaliduntil IS NULL OR p.rolvaliduntil>statement_timestamp())
            AND NOT (p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid))
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$' AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                (has_table_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
              OR has_any_column_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,REFERENCES')) ELSE false END)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$' AND CASE WHEN c.relkind='S' THEN has_sequence_privilege(session_user,c.oid,'USAGE,SELECT,UPDATE') ELSE false END)
        OR EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$' AND
            (has_function_privilege(session_user,p.oid,'EXECUTE') IS DISTINCT FROM
                (p.oid='public.observe_execution_inventory_v111(uuid,uuid)'::regprocedure)
             OR has_function_privilege(session_user,p.oid,'EXECUTE WITH GRANT OPTION'))) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='V111_UNSAFE_INVENTORY_SOURCE';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_proc p
        WHERE p.oid='public.observe_execution_inventory_v111(uuid,uuid)'::regprocedure
          AND p.proowner='safeai_migrator'::regrole AND p.prosecdef AND p.proretset
          AND p.provolatile='s' AND p.proparallel='u'
          AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp'])
        OR EXISTS (SELECT FROM pg_proc p
            CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
            WHERE p.oid='public.observe_execution_inventory_v111(uuid,uuid)'::regprocedure
              AND x.grantee<>p.proowner
              AND NOT (x.grantee=session_user::regrole AND x.privilege_type='EXECUTE' AND NOT x.is_grantable)) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='V111_UNSAFE_ROUTINE_METADATA';
    END IF;
    IF p_request IS NULL OR p_org IS NULL
        OR p_request='00000000-0000-0000-0000-000000000000'::uuid
        OR p_org='00000000-0000-0000-0000-000000000000'::uuid THEN
        RAISE EXCEPTION USING ERRCODE='22023', MESSAGE='V111_INVALID_SCOPE';
    END IF;
    -- STABLE + one statement: parent and both ID lists share the caller statement snapshot.
    -- LIMIT+1 probes reject oversize lists; no partial manifest is returned.
    RETURN QUERY
    SELECT r.id,r.organization_id,r.requested_by_user_id,c.id,r.version::bigint,c.version::bigint,
        r.request_digest::text,statement_timestamp(),messages.ids,retrievals.ids
    FROM public.erasure_requests_v103 r
    JOIN public.erasure_reviews_v105 v ON v.request_id=r.id AND v.organization_id=r.organization_id
        AND v.requester_user_id=r.requested_by_user_id
    JOIN public.chat_sessions c ON c.id=r.resource_id AND c.organization_id=r.organization_id AND c.user_id=r.requested_by_user_id
    JOIN public.users u ON u.id=r.requested_by_user_id AND u.organization_id=r.organization_id
    JOIN public.users reviewer ON reviewer.id=v.updated_by_user_id AND reviewer.organization_id=r.organization_id
    JOIN public.organizations o ON o.id=r.organization_id
    JOIN public.platform_erasure_policy_v102 p ON p.singleton
    CROSS JOIN LATERAL (SELECT ARRAY(SELECT m.id FROM public.chat_messages m
        WHERE m.session_id=c.id AND m.organization_id=r.organization_id
          AND m.content IS DISTINCT FROM '[СОДЕРЖИМОЕ УДАЛЕНО]'
        ORDER BY m.id LIMIT 10001) AS ids) messages
    CROSS JOIN LATERAL (SELECT ARRAY(SELECT rr.id FROM public.knowledge_retrieval_runs rr
        JOIN public.chat_turns t ON t.id=rr.chat_turn_id AND t.organization_id=rr.organization_id AND t.user_id=rr.user_id
        WHERE t.session_id=c.id AND t.organization_id=r.organization_id AND t.user_id=r.requested_by_user_id
          AND rr.query_text IS DISTINCT FROM '[REDACTED:SHA256_ONLY]'
        ORDER BY rr.id LIMIT 10001) AS ids) retrievals
    WHERE r.id=p_request AND r.organization_id=p_org AND r.resource_type='CHAT' AND r.operation='REDACT_CONTENT'
        AND r.scope='FULL_CHAT_CONTENT' AND r.state='SUBMITTED' AND v.review_state='APPROVED_REVIEW_ONLY'
        AND u.enabled AND reviewer.enabled AND o.enabled AND p.chat_allowed AND u.id<>reviewer.id
        AND c.version=r.expected_resource_version AND c.archived_at IS NOT NULL AND c.erasure_state='AVAILABLE'
        AND NOT EXISTS (SELECT FROM public.user_roles ur JOIN public.roles role_row ON role_row.id=ur.role_id
            WHERE ur.user_id IN (u.id,reviewer.id) AND role_row.name='SUPER_ADMIN')
        AND (SELECT count(DISTINCT ur.user_id) FROM public.user_roles ur JOIN public.roles role_row ON role_row.id=ur.role_id
            WHERE ur.user_id IN (u.id,reviewer.id) AND role_row.name IN ('ADMIN','USER'))=2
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
            AND op.organization_id=p_org AND op.state<>'CANCELLED')
        AND cardinality(messages.ids)<=10000 AND cardinality(retrievals.ids)<=10000;
END;
$inventory$;
REVOKE ALL ON FUNCTION public.observe_execution_inventory_v111(uuid,uuid) FROM PUBLIC,
    safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker,
    safeai_chat_erasure_operator,safeai_knowledge_erasure_operator,safeai_erasure_authority_source;
GRANT EXECUTE ON FUNCTION public.observe_execution_inventory_v111(uuid,uuid) TO safeai_erasure_inventory_source;
