-- SafeAI-Desk/attestation-service/src/main/resources/db/migration/V3__permit_issuance.sql
-- Purpose: Durable permit reservations and globally unique reservation references.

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
            WHERE n.nspname='permit_issuance_lab' AND r.rolname='safeai_idbind_owner')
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
    IF to_regclass('permit_issuance_lab.reservations') IS NOT NULL
        OR to_regclass('identity_binding.registry_state') IS NULL
        OR to_regclass('step_up_lab.consumptions') IS NULL
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNEXPECTED_MIGRATION_SCHEMA_STATE';
    END IF;
END;
$owner$;
CREATE TABLE permit_issuance_lab.reservations (
    permit_id uuid PRIMARY KEY CHECK (permit_id<>'00000000-0000-0000-0000-000000000000'),
    digest text COLLATE "C" NOT NULL UNIQUE CHECK (digest ~ '^[0-9a-f]{64}$'),
    reserved_at timestamptz NOT NULL,
    deadline timestamptz NOT NULL,
    CHECK (deadline>reserved_at AND deadline<=reserved_at+interval '15 seconds')
);
CREATE TABLE permit_issuance_lab.used_refs (
    ref uuid PRIMARY KEY CHECK (ref<>'00000000-0000-0000-0000-000000000000'),
    permit_id uuid NOT NULL REFERENCES permit_issuance_lab.reservations(permit_id)
);
CREATE TRIGGER immutable_reservations BEFORE UPDATE OR DELETE OR TRUNCATE ON permit_issuance_lab.reservations
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
CREATE TRIGGER immutable_refs BEFORE UPDATE OR DELETE OR TRUNCATE ON permit_issuance_lab.used_refs
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
ALTER TABLE permit_issuance_lab.reservations ENABLE ALWAYS TRIGGER immutable_reservations;
ALTER TABLE permit_issuance_lab.used_refs ENABLE ALWAYS TRIGGER immutable_refs;
CREATE FUNCTION permit_issuance_lab.reserve(p_permit uuid,p_digest text,p_refs uuid[],p_deadline timestamptz)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE started timestamptz := clock_timestamp(); finished timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_reserver']::name[]);
    IF has_schema_privilege(session_user,'permit_issuance_lab','CREATE')
        OR has_schema_privilege(session_user,'step_up_lab','CREATE') THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_PERMIT_RESERVER';
    END IF;
    IF p_permit IS NULL OR p_digest IS NULL OR p_digest !~ '^[0-9a-f]{64}$'
        OR p_refs IS NULL OR array_ndims(p_refs) IS DISTINCT FROM 1 OR cardinality(p_refs)<>11
        OR array_position(p_refs,NULL::uuid) IS NOT NULL
        OR array_position(p_refs,'00000000-0000-0000-0000-000000000000'::uuid) IS NOT NULL
        OR NOT p_permit=ANY(p_refs) OR (SELECT count(DISTINCT x) FROM unnest(p_refs) x)<>11
        OR p_deadline IS NULL OR NOT isfinite(p_deadline) OR p_deadline<=started
        OR p_deadline>started+interval '15 seconds' THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_PERMIT_RESERVATION';
    END IF;
    PERFORM identity_binding.require_durable_write();
    -- Unique keys serialize concurrent attempts. A collision rolls back the ENTIRE reservation.
    INSERT INTO permit_issuance_lab.reservations VALUES (p_permit,p_digest,started,p_deadline);
    INSERT INTO permit_issuance_lab.used_refs(ref,permit_id)
        SELECT x,p_permit FROM unnest(p_refs) x ORDER BY x;
    finished:=clock_timestamp();
    IF finished>=p_deadline OR finished<started THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='PERMIT_RESERVATION_DEADLINE';
    END IF;
    RETURN true;
END;
$$;
REVOKE ALL ON ALL TABLES IN SCHEMA permit_issuance_lab FROM PUBLIC,safeai_permit_reserver;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA permit_issuance_lab FROM PUBLIC,safeai_permit_reserver;
GRANT USAGE ON SCHEMA permit_issuance_lab TO safeai_permit_reserver;
GRANT EXECUTE ON FUNCTION permit_issuance_lab.reserve(uuid,text,uuid[],timestamptz) TO safeai_permit_reserver;
RESET ROLE;
