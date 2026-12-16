-- SafeAI-Desk/attestation-service/src/main/resources/db/migration/V5__signing_outcome.sql
-- Migration: V5__signing_outcome.sql (Durable Signing Outcome Journal Security Hardening)
-- Purpose: Append-only signing observations, strict bindings, role separation and bounded reconciliation.

-- Independent attestation lab only. Append-only observations, never a PERMIT.
-- V1–V4 are immutable. Requires the reviewed fresh bootstrap roles.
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
        OR (SELECT count(*) FROM pg_roles r WHERE r.rolname IN ('safeai_permit_outcome_writer','safeai_permit_outcome_verifier','safeai_permit_reconciler')
            AND NOT (r.rolcanlogin OR r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid)
            AND has_database_privilege(r.rolname,current_database(),'CONNECT')
            AND NOT has_database_privilege(r.rolname,current_database(),'CREATE,TEMP')
            AND NOT has_schema_privilege(r.rolname,'public','CREATE')
            AND NOT has_schema_privilege(r.rolname,'permit_issuance_lab','CREATE'))<>3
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
    IF to_regclass('permit_issuance_lab.reservations') IS NULL
        OR to_regclass('permit_issuance_lab.used_refs') IS NULL
        OR to_regclass('persistent_intent_lab.receipts') IS NULL
        OR to_regclass('permit_issuance_lab.signing_starts') IS NOT NULL
        OR to_regclass('permit_issuance_lab.signing_outcomes') IS NOT NULL THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNEXPECTED_MIGRATION_SCHEMA_STATE';
    END IF;
END;
$owner$;
-- Reject default ACL drift before creating any new object. Explicit default grants to
-- another principal would survive a REVOKE limited to the known application roles.
DO $defaults$
BEGIN
    IF EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(CASE WHEN cardinality(d.defaclacl)>0 THEN d.defaclacl ELSE NULL::aclitem[] END) x
        WHERE d.defaclrole=current_user::regrole AND (d.defaclnamespace=0
            OR d.defaclnamespace='permit_issuance_lab'::regnamespace)
            AND x.grantee<>d.defaclrole) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_SIGNING_DEFAULT_ACL';
    END IF;
END;
$defaults$;
-- Additive constraints on the V3 tables; no historical migration is edited.
ALTER TABLE permit_issuance_lab.reservations ADD CONSTRAINT reservations_permit_digest_uq UNIQUE (permit_id,digest);
ALTER TABLE permit_issuance_lab.used_refs ADD CONSTRAINT used_refs_permit_ref_uq UNIQUE (permit_id,ref);
CREATE INDEX reservations_deadline_permit_idx ON permit_issuance_lab.reservations(deadline,permit_id);
CREATE TABLE permit_issuance_lab.signing_starts (
    permit_id uuid PRIMARY KEY REFERENCES permit_issuance_lab.reservations(permit_id),
    reservation_digest text COLLATE "C" NOT NULL CHECK (reservation_digest ~ '^[0-9a-f]{64}$'),
    request_nonce uuid NOT NULL UNIQUE REFERENCES permit_issuance_lab.used_refs(ref),
    request_digest text COLLATE "C" NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    started_at timestamptz NOT NULL CHECK (isfinite(started_at)),
    CHECK (request_nonce<>permit_id),
    CONSTRAINT signing_start_reservation_binding_fk FOREIGN KEY (permit_id,reservation_digest)
        REFERENCES permit_issuance_lab.reservations(permit_id,digest),
    CONSTRAINT signing_start_nonce_binding_fk FOREIGN KEY (permit_id,request_nonce)
        REFERENCES permit_issuance_lab.used_refs(permit_id,ref),
    CONSTRAINT signing_start_request_uq UNIQUE (permit_id,request_digest)
);
CREATE TABLE permit_issuance_lab.signing_outcomes (
    permit_id uuid PRIMARY KEY REFERENCES permit_issuance_lab.reservations(permit_id),
    outcome text COLLATE "C" NOT NULL CHECK (outcome IN ('VERIFIED','DENIED','UNKNOWN')),
    reason text COLLATE "C" NOT NULL,
    observed_at timestamptz NOT NULL CHECK (isfinite(observed_at)),
    signature_digest text COLLATE "C" CHECK (signature_digest ~ '^[0-9a-f]{64}$'),
    recorded_by name NOT NULL,
    request_digest text COLLATE "C" CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT signing_outcome_request_binding_fk FOREIGN KEY (permit_id,request_digest)
        REFERENCES permit_issuance_lab.signing_starts(permit_id,request_digest),
    CHECK ((reason='EXPIRED_WITHOUT_START') = (request_digest IS NULL)),
    CHECK ((outcome='VERIFIED' AND reason='VERIFIED_TEST_ENVELOPE' AND signature_digest IS NOT NULL
                AND recorded_by='safeai_permit_outcome_verifier')
        OR (outcome='DENIED' AND reason='POST_SIGN_REJECTED' AND signature_digest IS NULL
                AND recorded_by='safeai_permit_outcome_writer')
        OR (outcome='UNKNOWN' AND signature_digest IS NULL AND
            ((reason='SIGNING_RESULT_UNKNOWN' AND recorded_by='safeai_permit_outcome_writer')
            OR (reason IN ('EXPIRED_WITHOUT_START','EXPIRED_WITHOUT_OUTCOME')
                AND recorded_by='safeai_permit_reconciler'))))
);
CREATE TRIGGER immutable_signing_starts BEFORE UPDATE OR DELETE OR TRUNCATE ON permit_issuance_lab.signing_starts
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
CREATE TRIGGER immutable_signing_outcomes BEFORE UPDATE OR DELETE OR TRUNCATE ON permit_issuance_lab.signing_outcomes
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
ALTER TABLE permit_issuance_lab.signing_starts ENABLE ALWAYS TRIGGER immutable_signing_starts;
ALTER TABLE permit_issuance_lab.signing_outcomes ENABLE ALWAYS TRIGGER immutable_signing_outcomes;
-- Catalog audit is fail-closed for V5 operations. The trusted database owner and
-- cluster administrator remain outside the protection boundary (not a DBA-proof log).
CREATE FUNCTION permit_issuance_lab.assert_signing_acl()
RETURNS void LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
DECLARE owner_oid oid := 'safeai_idbind_owner'::regrole;
    schema_oid oid := 'permit_issuance_lab'::regnamespace;
BEGIN
    IF EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL
            aclexplode(CASE WHEN n.nspacl IS NULL THEN acldefault('n',n.nspowner)
                WHEN cardinality(n.nspacl)>0 THEN n.nspacl ELSE NULL::aclitem[] END) x
        WHERE n.oid=schema_oid AND (n.nspowner<>owner_oid OR x.grantor<>owner_oid
            OR (x.grantee<>owner_oid AND (x.is_grantable OR x.privilege_type<>'USAGE'
                OR x.grantee NOT IN ('safeai_permit_reserver'::regrole,'safeai_permit_outcome_writer'::regrole,
                    'safeai_permit_outcome_verifier'::regrole,'safeai_permit_reconciler'::regrole)))))
        OR EXISTS (SELECT FROM pg_namespace n WHERE n.oid=schema_oid AND n.nspowner<>owner_oid)
        OR (SELECT count(*) FROM pg_class c WHERE c.relnamespace=schema_oid AND c.relkind='r')<>4
        OR EXISTS (SELECT FROM pg_class c WHERE c.relnamespace=schema_oid AND c.relkind NOT IN ('r','i'))
        OR (SELECT count(*) FROM pg_class c WHERE c.relnamespace=schema_oid AND c.relkind='r'
            AND c.relname IN ('reservations','used_refs','signing_starts','signing_outcomes')
            AND c.relowner=owner_oid AND c.relpersistence='p')<>4
        OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL
            aclexplode(CASE WHEN c.relacl IS NULL THEN acldefault('r',c.relowner)
                WHEN cardinality(c.relacl)>0 THEN c.relacl ELSE NULL::aclitem[] END) x
            WHERE c.relnamespace=schema_oid AND c.relkind='r'
                AND (c.relowner<>owner_oid OR x.grantee<>owner_oid OR x.grantor<>owner_oid))
        OR EXISTS (SELECT FROM pg_attribute a JOIN pg_class c ON c.oid=a.attrelid
            WHERE c.relnamespace=schema_oid AND cardinality(a.attacl)>0)
        OR EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(CASE WHEN cardinality(d.defaclacl)>0 THEN d.defaclacl ELSE NULL::aclitem[] END) x
            WHERE d.defaclrole=owner_oid AND d.defaclnamespace IN (0,schema_oid) AND x.grantee<>owner_oid)
        OR (SELECT count(*) FROM pg_roles r WHERE r.rolname IN ('safeai_permit_reserver',
                'safeai_permit_outcome_writer','safeai_permit_outcome_verifier','safeai_permit_reconciler')
            AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid)
            AND has_schema_privilege(r.oid,schema_oid,'USAGE') AND NOT has_schema_privilege(r.oid,schema_oid,'CREATE')
            AND NOT has_database_privilege(r.oid,current_database(),'CREATE,TEMP'))<>4
        OR (SELECT count(*) FROM pg_proc p WHERE p.oid IN (
            'identity_binding.assert_actor(name[])'::regprocedure,
            'identity_binding.require_durable_write()'::regprocedure,
            'identity_binding.reject_mutation()'::regprocedure)
            AND p.proowner=owner_oid AND NOT p.prosecdef
            AND EXISTS (SELECT FROM unnest(p.proconfig) cfg WHERE replace(cfg,' ','')='search_path=pg_catalog,pg_temp'))<>3
        OR (SELECT count(*) FROM pg_proc p WHERE p.pronamespace=schema_oid)<>8
        OR EXISTS (SELECT FROM (VALUES
            ('safeai_permit_reserver','permit_issuance_lab.reserve(uuid,text,uuid[],timestamptz)'),
            ('safeai_permit_outcome_writer','permit_issuance_lab.begin_signing(uuid,text,uuid,text)'),
            ('safeai_permit_outcome_writer','permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text)'),
            ('safeai_permit_outcome_writer','permit_issuance_lab.finish_signing(uuid,text,uuid,text,text,text)'),
            ('safeai_permit_outcome_verifier','permit_issuance_lab.finish_signing(uuid,text,uuid,text,text,text)'),
            ('safeai_permit_outcome_verifier','permit_issuance_lab.confirm_verified_outcome(uuid,text,uuid,text,text)'),
            ('safeai_permit_reconciler','permit_issuance_lab.reconcile_signing(uuid)'),
            ('safeai_permit_reconciler','permit_issuance_lab.find_expired_signing_attempts(integer)')) expected(role_name,signature)
            WHERE to_regprocedure(expected.signature) IS NULL
                OR NOT COALESCE(has_function_privilege(expected.role_name::name,to_regprocedure(expected.signature)::oid,'EXECUTE'),false))
        OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL
            aclexplode(CASE WHEN p.proacl IS NULL THEN acldefault('f',p.proowner)
                WHEN cardinality(p.proacl)>0 THEN p.proacl ELSE NULL::aclitem[] END) x
            WHERE p.pronamespace=schema_oid AND (p.proowner<>owner_oid OR x.grantor<>owner_oid
                OR (x.grantee<>owner_oid AND (x.is_grantable OR x.privilege_type<>'EXECUTE' OR NOT (
                    (p.proname='reserve' AND x.grantee='safeai_permit_reserver'::regrole)
                    OR (p.proname IN ('begin_signing','confirm_signing_start') AND x.grantee='safeai_permit_outcome_writer'::regrole)
                    OR (p.proname='finish_signing' AND x.grantee IN ('safeai_permit_outcome_writer'::regrole,'safeai_permit_outcome_verifier'::regrole))
                    OR (p.proname='confirm_verified_outcome' AND x.grantee='safeai_permit_outcome_verifier'::regrole)
                    OR (p.proname IN ('reconcile_signing','find_expired_signing_attempts') AND x.grantee='safeai_permit_reconciler'::regrole)
                )))))
        OR EXISTS (SELECT FROM pg_proc p WHERE p.pronamespace=schema_oid
            AND (p.proowner<>owner_oid OR (p.proname<>'assert_signing_acl' AND NOT p.prosecdef)
                OR NOT EXISTS (SELECT FROM unnest(p.proconfig) cfg WHERE replace(cfg,' ','')='search_path=pg_catalog,pg_temp')))
        OR (SELECT count(*) FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid
            WHERE c.relnamespace=schema_oid AND k.convalidated AND (c.relname,k.conname,k.contype) IN (
                ('reservations','reservations_permit_digest_uq','u'),('used_refs','used_refs_permit_ref_uq','u'),
                ('signing_starts','signing_start_reservation_binding_fk','f'),('signing_starts','signing_start_nonce_binding_fk','f'),
                ('signing_starts','signing_start_request_uq','u'),('signing_outcomes','signing_outcome_request_binding_fk','f')))<>6
        OR (SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid
            WHERE c.relnamespace=schema_oid AND c.relkind='r'  AND NOT t.tgisinternal)<>4
        OR (SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid
            WHERE c.relnamespace=schema_oid AND NOT t.tgisinternal AND t.tgenabled='A'
                AND t.tgtype=58 AND t.tgfoid='identity_binding.reject_mutation()'::regprocedure
                AND (c.relname,t.tgname) IN (('reservations','immutable_reservations'),('used_refs','immutable_refs'),
                    ('signing_starts','immutable_signing_starts'),('signing_outcomes','immutable_signing_outcomes')))<>4
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_SIGNING_JOURNAL_ACL';
    END IF;
END;
$$;
-- Lock the existing reservation row to serialize start, finalization and reconciliation.
-- No operation can release, rewrite, or re-reserve a reference.
CREATE FUNCTION permit_issuance_lab.begin_signing(p_permit uuid,p_reservation text,p_nonce uuid,p_request text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE r permit_issuance_lab.reservations%ROWTYPE; t timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_writer']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    PERFORM identity_binding.require_durable_write();
    SELECT * INTO r FROM permit_issuance_lab.reservations WHERE permit_id=p_permit FOR UPDATE;
    t:=clock_timestamp();
    IF r.permit_id IS NULL OR r.digest IS DISTINCT FROM p_reservation OR p_nonce IS NULL OR p_nonce=p_permit
        OR p_request IS NULL OR p_request !~ '^[0-9a-f]{64}$'
        OR t<r.reserved_at OR t>=r.deadline
        OR NOT EXISTS (SELECT FROM permit_issuance_lab.used_refs WHERE permit_id=p_permit AND ref=p_nonce)
        OR (SELECT count(*) FROM permit_issuance_lab.used_refs WHERE permit_id=p_permit)<>11
        OR EXISTS (SELECT FROM permit_issuance_lab.signing_outcomes WHERE permit_id=p_permit) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_SIGNING_START';
    END IF;
    INSERT INTO permit_issuance_lab.signing_starts VALUES (p_permit,p_reservation,p_nonce,p_request,t);
    IF clock_timestamp()>=r.deadline OR clock_timestamp()<t THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='SIGNING_START_DEADLINE';
    END IF;
    RETURN true;
END;
$$;
CREATE FUNCTION permit_issuance_lab.finish_signing(p_permit uuid,p_reservation text,p_nonce uuid,p_request text,
    p_outcome text,p_signature text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE r permit_issuance_lab.reservations%ROWTYPE; s permit_issuance_lab.signing_starts%ROWTYPE; t timestamptz;
BEGIN
    -- A writer can report failure, never VERIFIED. A distinct trusted verifier
    -- observes a verified test envelope; SQL itself does not verify Ed25519.
    IF p_outcome='VERIFIED' THEN
        PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_verifier']::name[]);
    ELSE
        PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_writer']::name[]);
    END IF;
    PERFORM permit_issuance_lab.assert_signing_acl();
    PERFORM identity_binding.require_durable_write();
    SELECT * INTO r FROM permit_issuance_lab.reservations WHERE permit_id=p_permit FOR UPDATE;
    IF r.permit_id IS NULL OR r.digest IS DISTINCT FROM p_reservation THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_SIGNING_RESERVATION';
    END IF;
    SELECT * INTO s FROM permit_issuance_lab.signing_starts WHERE permit_id=p_permit;
    t:=clock_timestamp();
    IF s.permit_id IS NULL OR s.reservation_digest IS DISTINCT FROM p_reservation
        OR s.request_nonce IS DISTINCT FROM p_nonce OR s.request_digest IS DISTINCT FROM p_request
        OR p_outcome IS NULL OR p_outcome NOT IN ('VERIFIED','DENIED','UNKNOWN') OR t<s.started_at
        OR (p_outcome='VERIFIED' AND (t>=r.deadline OR p_signature IS NULL OR p_signature !~ '^[0-9a-f]{64}$'))
        OR (p_outcome<>'VERIFIED' AND p_signature IS NOT NULL) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_SIGNING_OUTCOME';
    END IF;
    INSERT INTO permit_issuance_lab.signing_outcomes VALUES (p_permit,p_outcome,
        CASE p_outcome WHEN 'VERIFIED' THEN 'VERIFIED_TEST_ENVELOPE' WHEN 'DENIED' THEN 'POST_SIGN_REJECTED'
            ELSE 'SIGNING_RESULT_UNKNOWN' END,t,p_signature,session_user,s.request_digest);
    IF p_outcome='VERIFIED' AND (clock_timestamp()>=r.deadline OR clock_timestamp()<t) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='SIGNING_OUTCOME_DEADLINE';
    END IF;
    RETURN true;
END;
$$;
CREATE FUNCTION permit_issuance_lab.reconcile_signing(p_permit uuid)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE r permit_issuance_lab.reservations%ROWTYPE; t timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_reconciler']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    PERFORM identity_binding.require_durable_write();
    SELECT * INTO r FROM permit_issuance_lab.reservations WHERE permit_id=p_permit FOR UPDATE;
    t:=clock_timestamp();
    IF r.permit_id IS NULL OR t<r.deadline THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='SIGNING_RECONCILIATION_TOO_EARLY_OR_UNKNOWN';
    END IF;
    IF EXISTS (SELECT FROM permit_issuance_lab.signing_outcomes WHERE permit_id=p_permit) THEN RETURN false; END IF;
    INSERT INTO permit_issuance_lab.signing_outcomes VALUES (p_permit,'UNKNOWN',
        CASE WHEN EXISTS (SELECT FROM permit_issuance_lab.signing_starts WHERE permit_id=p_permit)
            THEN 'EXPIRED_WITHOUT_OUTCOME' ELSE 'EXPIRED_WITHOUT_START' END,t,NULL,session_user,
        (SELECT request_digest FROM permit_issuance_lab.signing_starts WHERE permit_id=p_permit));
    RETURN true;
END;
$$;
-- These reads are used on a fresh autocommit connection AFTER the write returned.
-- They do not prove that an arbitrary SQL client committed or that an owner is honest.
CREATE FUNCTION permit_issuance_lab.confirm_signing_start(p_permit uuid,p_reservation text,p_nonce uuid,p_request text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_writer']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    IF current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='DURABLE_STORAGE_REQUIRED';
    END IF;
    t:=clock_timestamp();
    RETURN EXISTS (SELECT FROM permit_issuance_lab.reservations r JOIN permit_issuance_lab.signing_starts s USING(permit_id)
        WHERE r.permit_id=p_permit AND r.digest=p_reservation AND s.request_nonce=p_nonce AND s.request_digest=p_request
            AND t>=s.started_at AND t<r.deadline
            AND NOT EXISTS (SELECT FROM permit_issuance_lab.signing_outcomes o WHERE o.permit_id=r.permit_id));
END;
$$;
CREATE FUNCTION permit_issuance_lab.confirm_verified_outcome(p_permit uuid,p_reservation text,p_nonce uuid,p_request text,p_signature text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_verifier']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    IF current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='DURABLE_STORAGE_REQUIRED';
    END IF;
    t:=clock_timestamp();
    RETURN EXISTS (SELECT FROM permit_issuance_lab.reservations r JOIN permit_issuance_lab.signing_starts s USING(permit_id)
        JOIN permit_issuance_lab.signing_outcomes o USING(permit_id)
        WHERE r.permit_id=p_permit AND r.digest=p_reservation AND s.request_nonce=p_nonce AND s.request_digest=p_request
            AND o.outcome='VERIFIED' AND o.signature_digest=p_signature AND o.request_digest=p_request
            AND t>=o.observed_at AND t<r.deadline);
END;
$$;
-- Discovery returns only opaque IDs, not payloads, and never authorizes signing.
CREATE FUNCTION permit_issuance_lab.find_expired_signing_attempts(p_limit integer)
RETURNS TABLE(permit_id uuid) LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_reconciler']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    IF p_limit IS NULL OR p_limit NOT BETWEEN 1 AND 100 THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_RECONCILIATION_LIMIT';
    END IF;
    t:=clock_timestamp();
    RETURN QUERY SELECT r.permit_id FROM permit_issuance_lab.reservations r
        WHERE r.deadline<=t AND NOT EXISTS (SELECT FROM permit_issuance_lab.signing_outcomes o WHERE o.permit_id=r.permit_id)
        ORDER BY r.deadline,r.permit_id LIMIT p_limit;
END;
$$;
REVOKE ALL ON permit_issuance_lab.signing_starts,permit_issuance_lab.signing_outcomes FROM PUBLIC,
    safeai_permit_reserver,safeai_permit_outcome_writer,safeai_permit_outcome_verifier,safeai_permit_reconciler;
REVOKE ALL ON FUNCTION permit_issuance_lab.assert_signing_acl(),
    permit_issuance_lab.begin_signing(uuid,text,uuid,text),
    permit_issuance_lab.finish_signing(uuid,text,uuid,text,text,text),
    permit_issuance_lab.reconcile_signing(uuid),
    permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text),
    permit_issuance_lab.confirm_verified_outcome(uuid,text,uuid,text,text),
    permit_issuance_lab.find_expired_signing_attempts(integer) FROM PUBLIC,safeai_permit_reserver,
    safeai_permit_outcome_writer,safeai_permit_outcome_verifier,safeai_permit_reconciler;
GRANT USAGE ON SCHEMA permit_issuance_lab TO safeai_permit_outcome_writer,safeai_permit_outcome_verifier,safeai_permit_reconciler;
GRANT EXECUTE ON FUNCTION permit_issuance_lab.begin_signing(uuid,text,uuid,text),
    permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text) TO safeai_permit_outcome_writer;
GRANT EXECUTE ON FUNCTION permit_issuance_lab.finish_signing(uuid,text,uuid,text,text,text)
    TO safeai_permit_outcome_writer,safeai_permit_outcome_verifier;
GRANT EXECUTE ON FUNCTION permit_issuance_lab.confirm_verified_outcome(uuid,text,uuid,text,text) TO safeai_permit_outcome_verifier;
GRANT EXECUTE ON FUNCTION permit_issuance_lab.reconcile_signing(uuid),
    permit_issuance_lab.find_expired_signing_attempts(integer) TO safeai_permit_reconciler;
DO $acl$ BEGIN PERFORM permit_issuance_lab.assert_signing_acl(); END; $acl$;
RESET ROLE;
