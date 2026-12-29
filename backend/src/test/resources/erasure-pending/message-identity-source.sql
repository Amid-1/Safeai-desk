-- Only for disposable Attestation PostgreSQL 16, after canonical V1/V2.
-- The V4/V8 full-chat intent protocol is not a message receipt.
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='2s';
DO $guard$
BEGIN
    IF current_database()<>'safeai_attestation_lab' OR session_user<>'safeai_attestation_migrator'
        OR current_user<>session_user OR current_setting('server_version_num')::integer / 10000<>16
        OR pg_is_in_recovery() OR EXISTS (SELECT FROM pg_roles WHERE rolname IN ('safeai_migrator','safeai_app'))
        OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname='safeai_message_mfa_reader_lab' AND NOT rolcanlogin
            AND NOT (rolsuper OR rolinherit OR rolbypassrls OR rolreplication OR rolcreatedb OR rolcreaterole))
    THEN RAISE EXCEPTION 'Expected dedicated message identity lab'; END IF;
END $guard$;
SET LOCAL ROLE safeai_idbind_owner;
CREATE FUNCTION step_up_lab.read_message_pair(p_operation uuid,p_context text)
RETURNS TABLE(operation_id uuid,context_digest text,tenant uuid,owner_id uuid,approver_id uuid,issuer text,
    registry_epoch bigint,owner_event uuid,owner_subject uuid,owner_binding uuid,owner_nonce text,
    owner_token text,owner_auth timestamptz,approver_event uuid,approver_subject uuid,approver_binding uuid,
    approver_nonce text,approver_token text,approver_auth timestamptz,consumed_at timestamptz,
    valid_until timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $reader$
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_message_mfa_reader_lab']::name[]);
    IF current_database()<>'safeai_attestation_lab' OR current_user<>'safeai_idbind_owner'
        OR current_setting('transaction_read_only')<>'on' OR pg_is_in_recovery()
        OR current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on'
        OR has_database_privilege(session_user,current_database(),'CONNECT WITH GRANT OPTION')
        OR has_schema_privilege(session_user,'step_up_lab','USAGE WITH GRANT OPTION')
        OR has_function_privilege(session_user,'step_up_lab.read_message_pair(uuid,text)','EXECUTE WITH GRANT OPTION')
        OR EXISTS (SELECT FROM pg_namespace n WHERE n.nspname !~ '^pg_'
            AND n.nspname NOT IN ('information_schema','step_up_lab')
            AND has_schema_privilege(session_user,n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND p.oid<>'step_up_lab.read_message_pair(uuid,text)'::regprocedure
            AND has_function_privilege(session_user,p.oid,'EXECUTE'))
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema' AND
            CASE WHEN c.relkind IN ('r','p','m','v','f') THEN
                has_table_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
                OR has_any_column_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,REFERENCES')
            WHEN c.relkind='S' THEN has_sequence_privilege(session_user,c.oid,'USAGE,SELECT,UPDATE')
            ELSE false END)
    THEN RAISE EXCEPTION USING ERRCODE='42501',MESSAGE='UNSAFE_MESSAGE_MFA_READER'; END IF;
    RETURN QUERY SELECT c.operation_id,o.context_digest,b.organization_id,b.user_id,d.user_id,b.issuer,
        s.epoch,o.id,b.subject,b.id,o.nonce_digest,e.token_digest,e.authenticated_at,
        a.id,d.subject,d.id,a.nonce_digest,f.token_digest,f.authenticated_at,c.consumed_at,
        least(o.expires_at,a.expires_at,c.consumed_at+interval '15 seconds')
    FROM step_up_lab.consumptions c
    JOIN step_up_lab.challenges o ON o.id=c.owner_event AND o.actor='OWNER'
    JOIN step_up_lab.challenges a ON a.id=c.approver_event AND a.actor='APPROVER'
    JOIN step_up_lab.events e ON e.id=o.id
    JOIN step_up_lab.events f ON f.id=a.id
    JOIN identity_binding.bindings b ON b.id=o.owner_binding AND b.id=a.owner_binding
    JOIN identity_binding.bindings d ON d.id=o.approver_binding AND d.id=a.approver_binding
    JOIN identity_binding.registry_state s ON s.singleton AND s.epoch=o.registry_epoch AND s.epoch=a.registry_epoch
    WHERE c.operation_id=p_operation AND o.operation_id=p_operation AND a.operation_id=p_operation
        AND o.context_digest=p_context AND a.context_digest=p_context
        AND b.organization_id=d.organization_id AND b.issuer=d.issuer AND b.subject<>d.subject AND b.user_id<>d.user_id
        AND NOT EXISTS (SELECT FROM identity_binding.revocations r WHERE r.binding_id IN (b.id,d.id))
        AND o.issued_at<=e.recorded_at AND e.recorded_at<=a.issued_at AND a.issued_at<=f.recorded_at
        AND e.authenticated_at>=date_trunc('second',o.issued_at) AND e.authenticated_at<=e.recorded_at
        AND f.authenticated_at>=date_trunc('second',a.issued_at) AND f.authenticated_at<=f.recorded_at
        AND f.recorded_at<=c.consumed_at AND c.consumed_at<=clock_timestamp()
        AND clock_timestamp()<least(o.expires_at,a.expires_at,c.consumed_at+interval '15 seconds');
END $reader$;
REVOKE ALL ON FUNCTION step_up_lab.read_message_pair(uuid,text) FROM PUBLIC;
GRANT USAGE ON SCHEMA step_up_lab TO safeai_message_mfa_reader_lab;
GRANT EXECUTE ON FUNCTION step_up_lab.read_message_pair(uuid,text) TO safeai_message_mfa_reader_lab;
RESET ROLE;
