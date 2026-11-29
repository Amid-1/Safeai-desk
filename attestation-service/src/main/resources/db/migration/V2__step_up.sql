-- SafeAI-Desk/attestation-service/src/main/resources/db/migration/V2__step_up.sql
-- Purpose: One-time authentication challenges, verified event metadata and atomic consumption.

-- Versioned lab DDL. Run only after bootstrap-roles.sql, in a transaction.
-- Flyway history lives in attestation_history, outside the application schemas.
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
        OR NOT EXISTS (SELECT FROM pg_namespace n JOIN pg_roles r ON r.oid=n.nspowner
            WHERE n.nspname='step_up_lab' AND r.rolname='safeai_idbind_owner')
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
    IF current_user <> 'safeai_idbind_owner' OR session_user <> 'safeai_attestation_migrator' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='EXPECTED_TRANSACTIONAL_OWNER_ROLE';
    END IF;
    IF to_regclass('step_up_lab.challenges') IS NOT NULL
        OR to_regclass('identity_binding.registry_state') IS NULL
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNEXPECTED_MIGRATION_SCHEMA_STATE';
    END IF;
END;
$owner$;
CREATE TABLE step_up_lab.challenges (
    id uuid PRIMARY KEY CHECK (id<>'00000000-0000-0000-0000-000000000000'),
    operation_id uuid NOT NULL CHECK (operation_id<>'00000000-0000-0000-0000-000000000000'),
    context_digest text NOT NULL CHECK (context_digest ~ '^[0-9a-f]{64}$'),
    owner_binding uuid NOT NULL REFERENCES identity_binding.bindings(id),
    approver_binding uuid NOT NULL REFERENCES identity_binding.bindings(id),
    actor text NOT NULL CHECK (actor IN ('OWNER','APPROVER')),
    nonce_digest text NOT NULL UNIQUE CHECK (nonce_digest ~ '^[0-9a-f]{64}$'),
    registry_epoch bigint NOT NULL CHECK (registry_epoch>0),
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at=issued_at+interval '120 seconds'),
    CHECK (owner_binding<>approver_binding), UNIQUE(operation_id,actor)
);
CREATE TABLE step_up_lab.events (
    id uuid PRIMARY KEY REFERENCES step_up_lab.challenges(id),
    token_digest text NOT NULL UNIQUE CHECK (token_digest ~ '^[0-9a-f]{64}$'),
    authenticated_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL
);
CREATE TABLE step_up_lab.consumptions (
    operation_id uuid PRIMARY KEY,
    owner_event uuid NOT NULL UNIQUE REFERENCES step_up_lab.events(id),
    approver_event uuid NOT NULL UNIQUE REFERENCES step_up_lab.events(id),
    consumed_at timestamptz NOT NULL,
    CHECK (owner_event<>approver_event)
);
CREATE TRIGGER immutable_challenges BEFORE UPDATE OR DELETE OR TRUNCATE ON step_up_lab.challenges
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
CREATE TRIGGER immutable_events BEFORE UPDATE OR DELETE OR TRUNCATE ON step_up_lab.events
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
CREATE TRIGGER immutable_consumptions BEFORE UPDATE OR DELETE OR TRUNCATE ON step_up_lab.consumptions
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
ALTER TABLE step_up_lab.challenges ENABLE ALWAYS TRIGGER immutable_challenges;
ALTER TABLE step_up_lab.events ENABLE ALWAYS TRIGGER immutable_events;
ALTER TABLE step_up_lab.consumptions ENABLE ALWAYS TRIGGER immutable_consumptions;
CREATE FUNCTION step_up_lab.assert_actor() RETURNS void LANGUAGE plpgsql
SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_stepup_lab']::name[]);
    IF has_schema_privilege(session_user,'step_up_lab','CREATE') THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_STEP_UP_ACTOR';
    END IF;
END;
$$;
-- Serialize with all enrollment/revocation changes. No row metadata is accepted from caller as proof.
CREATE FUNCTION step_up_lab.current_epoch(p_owner uuid,p_approver uuid) RETURNS bigint
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
DECLARE e bigint;
BEGIN
    SELECT epoch INTO STRICT e FROM identity_binding.registry_state WHERE singleton FOR UPDATE;
    IF NOT EXISTS (SELECT FROM identity_binding.bindings a JOIN identity_binding.bindings b
        ON a.organization_id=b.organization_id AND a.user_id<>b.user_id
        WHERE a.id=p_owner AND b.id=p_approver AND a.subject<>b.subject
        AND NOT EXISTS (SELECT FROM identity_binding.revocations r WHERE r.binding_id IN (a.id,b.id))) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='PAIR_NOT_CURRENT';
    END IF;
    RETURN e;
END;
$$;
CREATE FUNCTION step_up_lab.start_challenge(p_id uuid,p_operation uuid,p_context text,
    p_owner uuid,p_approver uuid,p_actor text,p_nonce text,p_epoch bigint)
RETURNS timestamptz LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE e bigint; t timestamptz; c step_up_lab.challenges%ROWTYPE;
BEGIN
    PERFORM step_up_lab.assert_actor();
    PERFORM identity_binding.require_durable_write();
    e:=step_up_lab.current_epoch(p_owner,p_approver);
    IF e IS DISTINCT FROM p_epoch THEN RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='STALE_EPOCH'; END IF;
    t:=clock_timestamp();
    IF p_actor='APPROVER' THEN
        SELECT * INTO c FROM step_up_lab.challenges WHERE operation_id=p_operation AND actor='OWNER';
        IF NOT FOUND OR NOT EXISTS (SELECT FROM step_up_lab.events WHERE id=c.id)
            OR c.context_digest IS DISTINCT FROM p_context OR c.owner_binding IS DISTINCT FROM p_owner
            OR c.approver_binding IS DISTINCT FROM p_approver OR c.registry_epoch<>e
            OR t<c.issued_at OR t>=c.issued_at+interval '5 minutes'
            OR EXISTS (SELECT FROM step_up_lab.events ev WHERE ev.id=c.id AND t<ev.recorded_at) THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_OWNER_CHALLENGE';
        END IF;
    END IF;
    INSERT INTO step_up_lab.challenges VALUES (p_id,p_operation,p_context,p_owner,p_approver,
        p_actor,p_nonce,e,t,t+interval '120 seconds');
    RETURN t;
END;
$$;
-- Only the independent verifier credential may call this. SQL does not validate JWT signatures.
CREATE FUNCTION step_up_lab.record_event(p_id uuid,p_subject uuid,p_nonce text,p_token text,p_auth timestamptz)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE c step_up_lab.challenges%ROWTYPE; e bigint; t timestamptz; expected uuid;
BEGIN
    PERFORM step_up_lab.assert_actor();
    PERFORM identity_binding.require_durable_write();
    SELECT * INTO STRICT c FROM step_up_lab.challenges WHERE id=p_id;
    e:=step_up_lab.current_epoch(c.owner_binding,c.approver_binding);
    SELECT subject INTO STRICT expected FROM identity_binding.bindings
        WHERE id=CASE WHEN c.actor='OWNER' THEN c.owner_binding ELSE c.approver_binding END;
    t:=clock_timestamp();
    IF e<>c.registry_epoch OR p_subject IS DISTINCT FROM expected OR p_nonce IS DISTINCT FROM c.nonce_digest
        OR p_auth IS NULL OR NOT isfinite(p_auth) OR p_auth<>date_trunc('second',p_auth)
        OR p_auth<date_trunc('second',c.issued_at) OR p_auth>t
        OR t<c.issued_at OR t>=c.expires_at THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_STEP_UP_EVENT';
    END IF;
    INSERT INTO step_up_lab.events VALUES (p_id,p_token,p_auth,t);
END;
$$;
-- Burn both events before requesting an external signature. Failures require a fresh operation.
CREATE FUNCTION step_up_lab.consume_pair(p_operation uuid,p_context text,p_owner_event uuid,p_approver_event uuid)
RETURNS TABLE(registry_epoch bigint,owner_authenticated_at timestamptz,approver_authenticated_at timestamptz,
    consumed_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE a step_up_lab.challenges%ROWTYPE; b step_up_lab.challenges%ROWTYPE;
    ae step_up_lab.events%ROWTYPE; be step_up_lab.events%ROWTYPE; e bigint; t timestamptz;
BEGIN
    PERFORM step_up_lab.assert_actor();
    PERFORM identity_binding.require_durable_write();
    SELECT * INTO STRICT a FROM step_up_lab.challenges WHERE id=p_owner_event;
    SELECT * INTO STRICT b FROM step_up_lab.challenges WHERE id=p_approver_event;
    e:=step_up_lab.current_epoch(a.owner_binding,a.approver_binding);
    SELECT * INTO STRICT ae FROM step_up_lab.events WHERE id=a.id;
    SELECT * INTO STRICT be FROM step_up_lab.events WHERE id=b.id;
    t:=clock_timestamp();
    IF a.actor<>'OWNER' OR b.actor<>'APPROVER' OR a.operation_id IS DISTINCT FROM p_operation
        OR b.operation_id IS DISTINCT FROM p_operation OR a.context_digest IS DISTINCT FROM p_context
        OR b.context_digest IS DISTINCT FROM p_context OR a.owner_binding<>b.owner_binding
        OR a.approver_binding<>b.approver_binding OR a.registry_epoch<>e OR b.registry_epoch<>e
        OR b.issued_at<ae.recorded_at OR t<be.recorded_at OR t>=a.issued_at+interval '5 minutes'
        OR ae.authenticated_at>be.authenticated_at OR ae.authenticated_at>ae.recorded_at
        OR be.authenticated_at>be.recorded_at OR be.recorded_at<ae.recorded_at THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_STEP_UP_PAIR';
    END IF;
    INSERT INTO step_up_lab.consumptions VALUES (p_operation,a.id,b.id,t);
    RETURN QUERY SELECT e,ae.authenticated_at,be.authenticated_at,t;
END;
$$;
REVOKE ALL ON ALL TABLES IN SCHEMA step_up_lab FROM PUBLIC,safeai_stepup_lab;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA step_up_lab FROM PUBLIC,safeai_stepup_lab;
GRANT USAGE ON SCHEMA step_up_lab TO safeai_stepup_lab;
GRANT EXECUTE ON FUNCTION step_up_lab.start_challenge(uuid,uuid,text,uuid,uuid,text,text,bigint),
    step_up_lab.record_event(uuid,uuid,text,text,timestamptz),step_up_lab.consume_pair(uuid,text,uuid,uuid)
    TO safeai_stepup_lab;
RESET ROLE;
