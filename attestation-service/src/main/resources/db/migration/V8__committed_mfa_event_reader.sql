-- V8 additive independent committed MFA event projection. Laboratory database only.
-- No token bytes, consumption, KMS access or permit release. V1-V7 unchanged.
-- Requires a freshly provisioned NOLOGIN safeai_mfa_event_reader.
DO $guard$
BEGIN
    IF current_database() <> 'safeai_attestation_lab'
        OR current_setting('server_version_num')::integer NOT BETWEEN 160000 AND 169999
        OR current_user <> 'safeai_attestation_migrator' OR session_user <> current_user
        OR EXISTS (SELECT FROM pg_roles WHERE rolname IN ('safeai_app','safeai_migrator'))
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname=session_user
            AND r.rolcanlogin AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole
                OR r.rolreplication OR r.rolbypassrls))
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname='safeai_idbind_owner'
            AND NOT (r.rolcanlogin OR r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole
                OR r.rolreplication OR r.rolbypassrls))
        OR NOT EXISTS (SELECT FROM pg_auth_members m JOIN pg_roles a ON a.oid=m.roleid
            JOIN pg_roles b ON b.oid=m.member WHERE a.rolname='safeai_idbind_owner' AND b.rolname=session_user
            AND m.set_option AND NOT m.inherit_option AND NOT m.admin_option)
        OR (SELECT count(*) FROM pg_auth_members m
            JOIN pg_roles a ON a.oid=m.roleid JOIN pg_roles b ON b.oid=m.member
            WHERE a.rolname IN ('safeai_attestation_migrator','safeai_idbind_owner')
               OR b.rolname IN ('safeai_attestation_migrator','safeai_idbind_owner'))<>1
        OR has_database_privilege(session_user,current_database(),'CREATE,TEMP')
        OR has_schema_privilege(session_user,'public','CREATE')
        OR pg_is_in_recovery()
        OR EXISTS (SELECT FROM pg_stat_activity WHERE usename='safeai_mfa_event_reader')
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname='safeai_mfa_event_reader'
            AND NOT (r.rolcanlogin OR r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid)
            AND has_database_privilege(r.rolname,current_database(),'CONNECT')
            AND NOT has_database_privilege(r.rolname,current_database(),'CREATE,TEMP')
            AND NOT has_schema_privilege(r.rolname,'public','CREATE'))
        OR (SELECT count(*) FROM pg_namespace n JOIN pg_roles r ON r.oid=n.nspowner
            WHERE n.nspname IN ('identity_binding','step_up_lab','permit_issuance_lab','persistent_intent_lab')
            AND r.rolname='safeai_idbind_owner')<>4
        OR NOT EXISTS (SELECT FROM pg_namespace n JOIN pg_roles r ON r.oid=n.nspowner
            WHERE n.nspname='attestation_history' AND r.rolname='safeai_attestation_migrator')
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_ATTESTATION_MIGRATION_TARGET';
    END IF;
END;
$guard$;
SET LOCAL ROLE safeai_idbind_owner;
DO $owner$
BEGIN
    IF current_user <> 'safeai_idbind_owner' OR session_user <> 'safeai_attestation_migrator'
        OR to_regclass('permit_issuance_lab.signing_outcomes') IS NULL
        OR to_regclass('persistent_intent_lab.receipts') IS NULL
        OR to_regprocedure('persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid)') IS NULL
        OR to_regprocedure('permit_issuance_lab.confirm_verified_outcome(uuid,text,uuid,text,text)') IS NULL THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='EXPECTED_TRANSACTIONAL_OWNER_ROLE';
    END IF;
    IF EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(
        CASE WHEN cardinality(d.defaclacl)>0 THEN d.defaclacl ELSE NULL::aclitem[] END) x
        WHERE d.defaclrole=current_user::regrole AND (d.defaclnamespace=0
            OR d.defaclnamespace='persistent_intent_lab'::regnamespace)
            AND x.grantee<>d.defaclrole) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_MFA_EVENT_DEFAULT_ACL';
    END IF;
    -- Refuse a pre-provisioned reader with any pre-existing lab object access.
    IF EXISTS (SELECT FROM pg_namespace n WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
        AND has_schema_privilege('safeai_mfa_event_reader',n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                (has_table_privilege('safeai_mfa_event_reader',c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
            OR has_any_column_privilege('safeai_mfa_event_reader',c.oid,'SELECT,INSERT,UPDATE,REFERENCES'))
                ELSE false END)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind='S' THEN has_sequence_privilege('safeai_mfa_event_reader',c.oid,'USAGE,SELECT,UPDATE')
                ELSE false END)
        OR EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND has_function_privilege('safeai_mfa_event_reader',p.oid,'EXECUTE')) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_MFA_EVENT_READER_ACL';
    END IF;
END;
$owner$;
CREATE FUNCTION persistent_intent_lab.read_committed_mfa_events(p_operation uuid,p_digest text,
    p_owner_event uuid,p_approver_event uuid)
RETURNS TABLE(operation_id uuid,intent_digest text,owner_event uuid,approver_event uuid,
    owner_subject uuid,approver_subject uuid,owner_nonce_digest text,approver_nonce_digest text,
    owner_token_digest text,approver_token_digest text,owner_authenticated_at timestamptz,
    approver_authenticated_at timestamptz,consumed_at timestamptz,intent_expires_at timestamptz,
    observed_at timestamptz,source_deadline timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz; finished timestamptz; deadline timestamptz; found_row record;
    reader_fn oid := 'persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid)'::regprocedure;
    reader_oid oid := 'safeai_mfa_event_reader'::regrole;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_mfa_event_reader']::name[]);
    IF current_database()<>'safeai_attestation_lab' OR pg_is_in_recovery()
        OR current_setting('transaction_read_only')<>'on'
        OR current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on'
        OR NOT has_database_privilege(session_user,current_database(),'CONNECT')
        OR NOT has_schema_privilege(session_user,'persistent_intent_lab','USAGE')
        OR has_schema_privilege(session_user,'persistent_intent_lab','USAGE WITH GRANT OPTION')
        OR has_database_privilege(session_user,current_database(),'CONNECT WITH GRANT OPTION')
        OR EXISTS (SELECT FROM pg_namespace n WHERE n.nspname !~ '^pg_'
            AND n.nspname NOT IN ('information_schema','persistent_intent_lab')
            AND has_schema_privilege(session_user,n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                (has_table_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
            OR has_any_column_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,REFERENCES'))
                ELSE false END)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind='S' THEN has_sequence_privilege(session_user,c.oid,'USAGE,SELECT,UPDATE')
                ELSE false END)
        OR EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND p.oid<>reader_fn AND has_function_privilege(session_user,p.oid,'EXECUTE'))
        OR NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=reader_fn
            AND p.proowner='safeai_idbind_owner'::regrole AND p.prosecdef AND p.provolatile='s'
            AND p.prokind='f' AND cardinality(p.proconfig)=2
            AND EXISTS (SELECT FROM unnest(p.proconfig) cfg WHERE replace(cfg,' ','')='search_path=pg_catalog,pg_temp')
            AND 'lock_timeout=2s'=ANY(p.proconfig))
        OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(
            CASE WHEN cardinality(coalesce(p.proacl,acldefault('f',p.proowner)))>0
                THEN coalesce(p.proacl,acldefault('f',p.proowner)) ELSE NULL::aclitem[] END) x
            WHERE p.oid=reader_fn AND (x.grantor<>p.proowner OR x.privilege_type<>'EXECUTE'
                OR (x.grantee<>p.proowner AND (x.grantee<>reader_oid OR x.is_grantable))))
        OR NOT EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(
            CASE WHEN cardinality(p.proacl)>0 THEN p.proacl ELSE NULL::aclitem[] END) x
            WHERE p.oid=reader_fn AND x.grantee=reader_oid AND x.grantor=p.proowner
                AND x.privilege_type='EXECUTE' AND NOT x.is_grantable) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_MFA_EVENT_READER';
    END IF;
    IF p_operation IS NULL OR p_digest IS NULL OR p_owner_event IS NULL OR p_approver_event IS NULL
        OR p_digest COLLATE "C" !~ '^[0-9a-f]{64}$' OR p_owner_event=p_approver_event
        OR '00000000-0000-0000-0000-000000000000'::uuid
            IN (p_operation,p_owner_event,p_approver_event) THEN RETURN; END IF;
    t:=statement_timestamp();
    SELECT i.operation_id,i.digest,r.owner_event,r.approver_event,
        ob.subject AS owner_subject,ab.subject AS approver_subject,
        oc.nonce_digest AS owner_nonce,ac.nonce_digest AS approver_nonce,
        oe.token_digest AS owner_token,ae.token_digest AS approver_token,
        oe.authenticated_at AS owner_auth,ae.authenticated_at AS approver_auth,
        r.consumed_at,i.expires_at,least(i.expires_at,r.consumed_at+interval '15 seconds') AS deadline
    INTO found_row
    FROM persistent_intent_lab.intents i
    JOIN persistent_intent_lab.receipts r ON r.operation_id=i.operation_id
    JOIN step_up_lab.consumptions c ON c.operation_id=i.operation_id AND c.owner_event=r.owner_event
        AND c.approver_event=r.approver_event AND c.consumed_at=r.consumed_at
    JOIN step_up_lab.challenges oc ON oc.id=r.owner_event
    JOIN step_up_lab.challenges ac ON ac.id=r.approver_event
    JOIN step_up_lab.events oe ON oe.id=oc.id
    JOIN step_up_lab.events ae ON ae.id=ac.id
    JOIN identity_binding.bindings ob ON ob.id=i.owner_binding
    JOIN identity_binding.bindings ab ON ab.id=i.approver_binding
    JOIN identity_binding.registry_state s ON s.singleton AND s.epoch=i.registry_epoch
    WHERE i.operation_id=p_operation AND i.digest=p_digest
        AND r.owner_event=p_owner_event AND r.approver_event=p_approver_event
        AND i.digest=encode(sha256(i.canonical_intent),'hex')
        AND i.expires_at<=i.created_at+interval '120 seconds'
        AND ob.organization_id=ab.organization_id AND ob.user_id<>ab.user_id AND ob.subject<>ab.subject
        AND NOT EXISTS (SELECT FROM identity_binding.revocations rv WHERE rv.binding_id IN (ob.id,ab.id))
        AND oc.operation_id=i.operation_id AND ac.operation_id=i.operation_id
        AND oc.actor='OWNER' AND ac.actor='APPROVER' AND oc.context_digest=i.digest AND ac.context_digest=i.digest
        AND oc.owner_binding=i.owner_binding AND ac.owner_binding=i.owner_binding
        AND oc.approver_binding=i.approver_binding AND ac.approver_binding=i.approver_binding
        AND oc.registry_epoch=i.registry_epoch AND ac.registry_epoch=i.registry_epoch
        AND oc.nonce_digest COLLATE "C" ~ '^[0-9a-f]{64}$' AND ac.nonce_digest COLLATE "C" ~ '^[0-9a-f]{64}$'
        AND oe.token_digest COLLATE "C" ~ '^[0-9a-f]{64}$' AND ae.token_digest COLLATE "C" ~ '^[0-9a-f]{64}$'
        AND oc.nonce_digest<>ac.nonce_digest AND oe.token_digest<>ae.token_digest
        AND i.registered_at<=oc.issued_at AND oc.issued_at<=ac.issued_at AND ac.issued_at<i.expires_at
        AND isfinite(oe.authenticated_at) AND isfinite(ae.authenticated_at)
        AND isfinite(oe.recorded_at) AND isfinite(ae.recorded_at)
        AND oe.authenticated_at=date_trunc('second',oe.authenticated_at)
        AND ae.authenticated_at=date_trunc('second',ae.authenticated_at)
        AND oe.authenticated_at>=date_trunc('second',oc.issued_at)
        AND ae.authenticated_at>=date_trunc('second',ac.issued_at)
        AND oe.recorded_at<oc.expires_at AND ae.recorded_at<ac.expires_at
        AND i.created_at<=oe.authenticated_at AND oe.authenticated_at<=ae.authenticated_at
        AND oe.authenticated_at<=oe.recorded_at AND ae.authenticated_at<=ae.recorded_at
        AND oc.issued_at<=oe.recorded_at AND oe.recorded_at<=ac.issued_at
        AND ac.issued_at<=ae.recorded_at AND ae.recorded_at<=r.consumed_at
        AND i.registered_at<=r.consumed_at AND r.consumed_at<=t
        AND t<least(i.expires_at,r.consumed_at+interval '15 seconds');
    IF NOT FOUND THEN RETURN; END IF;
    deadline:=found_row.deadline;
    finished:=clock_timestamp();
    IF finished<t OR finished>=deadline THEN RETURN; END IF;
    RETURN QUERY SELECT found_row.operation_id,found_row.digest,found_row.owner_event,found_row.approver_event,
        found_row.owner_subject,found_row.approver_subject,found_row.owner_nonce,found_row.approver_nonce,
        found_row.owner_token,found_row.approver_token,found_row.owner_auth,found_row.approver_auth,
        found_row.consumed_at,found_row.expires_at,t,deadline;
END;
$$;
REVOKE ALL ON FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) FROM PUBLIC;
GRANT USAGE ON SCHEMA persistent_intent_lab TO safeai_mfa_event_reader;
GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid) TO safeai_mfa_event_reader;
RESET ROLE;
