-- SafeAI-Desk/attestation-service/src/main/resources/db/migration/V4__persistent_intent.sql
-- Purpose: Immutable pre-authentication intent and atomic consumption receipt.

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
            WHERE n.nspname='persistent_intent_lab' AND r.rolname='safeai_idbind_owner')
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
    IF to_regclass('persistent_intent_lab.intents') IS NOT NULL
        OR to_regclass('identity_binding.registry_state') IS NULL
        OR to_regclass('step_up_lab.consumptions') IS NULL
        OR to_regclass('permit_issuance_lab.reservations') IS NULL
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNEXPECTED_MIGRATION_SCHEMA_STATE';
    END IF;
END;
$owner$;
CREATE TABLE persistent_intent_lab.intents (
    operation_id uuid PRIMARY KEY,
    permit_id uuid NOT NULL UNIQUE,
    digest text COLLATE "C" NOT NULL UNIQUE CHECK (digest ~ '^[0-9a-f]{64}$'),
    canonical_intent bytea NOT NULL CHECK (octet_length(canonical_intent) BETWEEN 1 AND 4096),
    canonical_context bytea NOT NULL CHECK (octet_length(canonical_context) BETWEEN 1 AND 4096),
    owner_binding uuid NOT NULL REFERENCES identity_binding.bindings(id),
    approver_binding uuid NOT NULL REFERENCES identity_binding.bindings(id),
    registry_epoch bigint NOT NULL CHECK (registry_epoch>0),
    created_at timestamptz NOT NULL,
    registered_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    CHECK (operation_id<>permit_id AND operation_id<>'00000000-0000-0000-0000-000000000000'
        AND permit_id<>'00000000-0000-0000-0000-000000000000'),
    CHECK (owner_binding<>approver_binding),
    CHECK (isfinite(created_at) AND isfinite(registered_at) AND isfinite(expires_at)
        AND created_at<=registered_at AND registered_at<expires_at
        AND registered_at<=created_at+interval '15 seconds'
        AND expires_at<=created_at+interval '300 seconds'),
    CHECK (digest=encode(sha256(canonical_intent),'hex'))
);
CREATE TABLE persistent_intent_lab.receipts (
    operation_id uuid PRIMARY KEY REFERENCES persistent_intent_lab.intents(operation_id),
    owner_event uuid NOT NULL UNIQUE REFERENCES step_up_lab.events(id),
    approver_event uuid NOT NULL UNIQUE REFERENCES step_up_lab.events(id),
    consumed_at timestamptz NOT NULL,
    CHECK (owner_event<>approver_event AND isfinite(consumed_at))
);
CREATE TRIGGER immutable_intents BEFORE UPDATE OR DELETE OR TRUNCATE ON persistent_intent_lab.intents
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
CREATE TRIGGER immutable_receipts BEFORE UPDATE OR DELETE OR TRUNCATE ON persistent_intent_lab.receipts
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
ALTER TABLE persistent_intent_lab.intents ENABLE ALWAYS TRIGGER immutable_intents;
ALTER TABLE persistent_intent_lab.receipts ENABLE ALWAYS TRIGGER immutable_receipts;
CREATE FUNCTION persistent_intent_lab.assert_actor(p_role name) RETURNS void LANGUAGE plpgsql
SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY[p_role]::name[]);
    IF has_schema_privilege(session_user,'persistent_intent_lab','CREATE')
        OR has_schema_privilege(session_user,'step_up_lab','CREATE') THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_PERSISTENT_INTENT_ACTOR';
    END IF;
    PERFORM identity_binding.require_durable_write();
END;
$$;
-- The author is independent of the step-up verifier. It supplies canonical bytes and metadata;
-- SQL checks hashes, fixed V1 layout, and actual registry actor bytes; it does not attest V110 or trust pins.
CREATE FUNCTION persistent_intent_lab.register_intent(p_operation uuid,p_permit uuid,p_digest text,
    p_intent bytea,p_context bytea,p_owner uuid,p_approver uuid,p_epoch bigint,
    p_created timestamptz,p_expires timestamptz)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE e bigint; t timestamptz; prefix bytea; context_prefix bytea; time_bytes bytea;
    pair_bytes bytea := ''::bytea; actor_row identity_binding.bindings%ROWTYPE;
    finished timestamptz;
BEGIN
    PERFORM persistent_intent_lab.assert_actor('safeai_intent_lab');
    e:=step_up_lab.current_epoch(p_owner,p_approver);
    t:=clock_timestamp();
    IF p_intent IS NULL OR p_context IS NULL OR octet_length(p_intent) NOT BETWEEN 1 AND 4096
        OR octet_length(p_context) NOT BETWEEN 1 AND 4096 THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_CANONICAL_SIZE';
    END IF;
    -- Java DataOutputStream.writeUTF uses a two-byte length for these ASCII fields.
    prefix:=int2send(length('SAFEAI_LAB_PREAUTH_INTENT_V1')::smallint)
        ||convert_to('SAFEAI_LAB_PREAUTH_INTENT_V1','UTF8')
        ||int2send(64::smallint)||convert_to(encode(sha256(p_context),'hex'),'UTF8')
        ||int2send(36::smallint)||convert_to(p_permit::text,'UTF8');
    context_prefix:=int2send(length('SAFEAI_LAB_SYNTHETIC_OPERATION_V1')::smallint)
        ||convert_to('SAFEAI_LAB_SYNTHETIC_OPERATION_V1','UTF8')
        ||int2send(36::smallint)||convert_to(p_operation::text,'UTF8')||int8send(e);
    IF p_epoch IS DISTINCT FROM e OR p_created IS NULL OR p_expires IS NULL
        OR NOT isfinite(p_created) OR NOT isfinite(p_expires)
        OR p_created<>date_trunc('second',p_created) OR p_expires<>date_trunc('second',p_expires) OR t<p_created
        OR t>p_created+interval '15 seconds' OR t>=p_expires
        OR p_expires>p_created+interval '300 seconds'
        OR p_operation IS NULL OR p_permit IS NULL OR p_digest IS NULL OR p_intent IS NULL OR p_context IS NULL
        OR substring(p_intent FROM 1 FOR octet_length(prefix)) IS DISTINCT FROM prefix
        OR substring(p_context FROM 1 FOR octet_length(context_prefix)) IS DISTINCT FROM context_prefix
        OR p_digest IS DISTINCT FROM encode(sha256(p_intent),'hex')
        OR EXISTS (SELECT FROM step_up_lab.challenges WHERE operation_id=p_operation) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_OR_LATE_INTENT';
    END IF;
    -- Compare the exact two actor records with the locked, current registry.
    -- The fixed-width V1 fields before these records are not independently
    -- authoritative; the V110 binding and trust/grant still need verification.
    FOR actor_row IN SELECT b.* FROM identity_binding.bindings b
        WHERE b.id IN (p_owner,p_approver) ORDER BY CASE WHEN b.id=p_owner THEN 0 ELSE 1 END
    LOOP
        IF substring(p_context FROM octet_length(context_prefix)+8+38+1 FOR 38)
                IS DISTINCT FROM (int2send(36::smallint)||convert_to(actor_row.organization_id::text,'UTF8'))
            OR substring(p_context FROM octet_length(context_prefix)+8
                +(CASE WHEN actor_row.id=p_owner THEN 2 ELSE 5 END)*38+1 FOR 38)
                IS DISTINCT FROM (int2send(36::smallint)||convert_to(actor_row.user_id::text,'UTF8')) THEN
            RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INTENT_BINDING_ACTOR_MISMATCH';
        END IF;
        pair_bytes:=pair_bytes||int2send(36::smallint)||convert_to(actor_row.id::text,'UTF8')
            ||int2send(octet_length(actor_row.issuer)::smallint)||convert_to(actor_row.issuer,'UTF8')
            ||int2send(36::smallint)||convert_to(actor_row.subject::text,'UTF8')
            ||int8send(actor_row.enrolled_epoch)
            ||int2send(36::smallint)||convert_to(actor_row.organization_id::text,'UTF8')
            ||int2send(36::smallint)||convert_to(actor_row.user_id::text,'UTF8');
    END LOOP;
    -- hold revision (8), nine UUID fields (9*38), ten versions (10*8),
    -- two hex digests (2*66); Intent suffix: grant/deployment UUIDs and revisions,
    -- trust digest and three timestamp pairs (8+4 each).
    IF octet_length(p_context)<>octet_length(context_prefix)+8+9*38+10*8+2*66+octet_length(pair_bytes)
        OR substring(p_context FROM octet_length(p_context)-octet_length(pair_bytes)+1) IS DISTINCT FROM pair_bytes
        OR octet_length(p_intent)<>octet_length(prefix)+38+8+38+8+66+36 THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INTENT_CANONICAL_ACTOR_MISMATCH';
    END IF;
    time_bytes:=int8send(extract(epoch FROM p_created)::bigint)||int4send(0)
        ||int8send(extract(epoch FROM p_expires)::bigint)||int4send(0);
    IF substring(p_intent FROM octet_length(p_intent)-35 FOR 24) IS DISTINCT FROM time_bytes THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INTENT_CANONICAL_TIME_MISMATCH';
    END IF;
    -- The same epoch row lock serializes registration with challenge creation and revocation.
    IF EXISTS (SELECT FROM persistent_intent_lab.intents i
        WHERE i.operation_id IN (p_operation,p_permit) OR i.permit_id IN (p_operation,p_permit)) THEN
        RAISE EXCEPTION USING ERRCODE='23505', MESSAGE='INTENT_REFERENCE_REPLAY';
    END IF;
    finished:=clock_timestamp();
    IF finished<t OR finished>=p_expires OR finished>p_created+interval '15 seconds' THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INTENT_REGISTRATION_WINDOW';
    END IF;
    INSERT INTO persistent_intent_lab.intents VALUES (p_operation,p_permit,p_digest,p_intent,p_context,
        p_owner,p_approver,e,p_created,t,p_expires);
    RETURN true;
END;
$$;
-- Only this wrapper can create a receipt. The existing legacy lab consume may burn events but
-- cannot create one. Both consumption and receipt are committed together or neither is written.
CREATE FUNCTION persistent_intent_lab.consume(p_operation uuid,p_permit uuid,p_digest text,
    p_owner_event uuid,p_approver_event uuid)
RETURNS TABLE(operation_id uuid,permit_id uuid,intent_digest text,owner_event uuid,approver_event uuid,
    registry_epoch bigint,owner_authenticated_at timestamptz,approver_authenticated_at timestamptz,
    consumed_at timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE i persistent_intent_lab.intents%ROWTYPE; a step_up_lab.challenges%ROWTYPE;
    b step_up_lab.challenges%ROWTYPE; e bigint; t timestamptz; finished timestamptz; c record;
BEGIN
    PERFORM persistent_intent_lab.assert_actor('safeai_stepup_lab');
    SELECT * INTO i FROM persistent_intent_lab.intents x WHERE x.operation_id=p_operation;
    IF NOT FOUND THEN RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INTENT_NOT_REGISTERED'; END IF;
    e:=step_up_lab.current_epoch(i.owner_binding,i.approver_binding);
    t:=clock_timestamp();
    IF i.permit_id IS DISTINCT FROM p_permit OR i.digest IS DISTINCT FROM p_digest
        OR i.registry_epoch<>e OR t<i.registered_at OR t>=i.expires_at THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INTENT_NOT_CURRENT';
    END IF;
    SELECT * INTO a FROM step_up_lab.challenges x WHERE x.id=p_owner_event;
    IF NOT FOUND THEN RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='OWNER_CHALLENGE_MISSING'; END IF;
    SELECT * INTO b FROM step_up_lab.challenges x WHERE x.id=p_approver_event;
    IF NOT FOUND THEN RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='APPROVER_CHALLENGE_MISSING'; END IF;
    IF a.operation_id<>i.operation_id OR b.operation_id<>i.operation_id
        OR a.actor<>'OWNER' OR b.actor<>'APPROVER' OR a.context_digest<>i.digest OR b.context_digest<>i.digest
        OR a.owner_binding<>i.owner_binding OR b.owner_binding<>i.owner_binding
        OR a.approver_binding<>i.approver_binding OR b.approver_binding<>i.approver_binding
        OR a.registry_epoch<>e OR b.registry_epoch<>e
        OR a.issued_at<i.registered_at OR b.issued_at<a.issued_at OR b.issued_at>=i.expires_at THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INTENT_CHALLENGE_MISMATCH';
    END IF;
    SELECT * INTO STRICT c FROM step_up_lab.consume_pair(p_operation,p_digest,p_owner_event,p_approver_event);
    finished:=clock_timestamp();
    IF c.registry_epoch<>e OR c.owner_authenticated_at<i.created_at
        OR c.approver_authenticated_at<c.owner_authenticated_at OR c.consumed_at<c.approver_authenticated_at
        OR c.consumed_at<t OR c.consumed_at>=i.expires_at OR finished<c.consumed_at
        OR finished>=i.expires_at THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INTENT_CONSUMPTION_WINDOW';
    END IF;
    INSERT INTO persistent_intent_lab.receipts VALUES (i.operation_id,p_owner_event,p_approver_event,c.consumed_at);
    RETURN QUERY SELECT i.operation_id,i.permit_id,i.digest,p_owner_event,p_approver_event,e,
        c.owner_authenticated_at,c.approver_authenticated_at,c.consumed_at;
END;
$$;
REVOKE ALL ON ALL TABLES IN SCHEMA persistent_intent_lab FROM PUBLIC,safeai_intent_lab,safeai_stepup_lab;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA persistent_intent_lab FROM PUBLIC,safeai_intent_lab,safeai_stepup_lab;
GRANT USAGE ON SCHEMA persistent_intent_lab TO safeai_intent_lab,safeai_stepup_lab;
GRANT EXECUTE ON FUNCTION persistent_intent_lab.register_intent(uuid,uuid,text,bytea,bytea,uuid,uuid,bigint,
    timestamptz,timestamptz) TO safeai_intent_lab;
GRANT EXECUTE ON FUNCTION persistent_intent_lab.consume(uuid,uuid,text,uuid,uuid) TO safeai_stepup_lab;
RESET ROLE;
