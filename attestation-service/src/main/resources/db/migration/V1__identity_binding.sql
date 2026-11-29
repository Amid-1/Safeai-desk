-- SafeAI-Desk/attestation-service/src/main/resources/db/migration/V1__identity_binding.sql
-- Purpose: Independent identity binding registry, enrollment, approval and revocation.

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
            WHERE n.nspname='identity_binding' AND r.rolname='safeai_idbind_owner')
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
    IF to_regclass('identity_binding.registry_state') IS NOT NULL
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNEXPECTED_MIGRATION_SCHEMA_STATE';
    END IF;
END;
$owner$;
ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
CREATE TABLE identity_binding.registry_state (
    singleton boolean PRIMARY KEY CHECK (singleton),
    epoch bigint NOT NULL CHECK (epoch>=0)
);
INSERT INTO identity_binding.registry_state VALUES (true,0);
CREATE TABLE identity_binding.audit_refs (
    ref uuid PRIMARY KEY CHECK (ref<>'00000000-0000-0000-0000-000000000000')
);
CREATE TABLE identity_binding.proposals (
    id uuid PRIMARY KEY CHECK (id<>'00000000-0000-0000-0000-000000000000'),
    issuer text COLLATE "C" NOT NULL CHECK (issuer='http://localhost:18881/realms/safeai-erasure-lab'),
    subject uuid NOT NULL CHECK (subject<>'00000000-0000-0000-0000-000000000000'),
    organization_id uuid NOT NULL CHECK (organization_id<>'00000000-0000-0000-0000-000000000000'),
    user_id uuid NOT NULL CHECK (user_id<>'00000000-0000-0000-0000-000000000000'),
    change_ref uuid NOT NULL UNIQUE REFERENCES identity_binding.audit_refs(ref),
    expected_epoch bigint NOT NULL CHECK (expected_epoch>=0),
    proposed_at timestamptz NOT NULL,
    proposed_by name NOT NULL CHECK (proposed_by='safeai_idbind_proposer')
);
CREATE TABLE identity_binding.bindings (
    id uuid PRIMARY KEY REFERENCES identity_binding.proposals(id),
    issuer text COLLATE "C" NOT NULL,
    subject uuid NOT NULL,
    organization_id uuid NOT NULL,
    user_id uuid NOT NULL,
    enrolled_epoch bigint NOT NULL UNIQUE CHECK (enrolled_epoch>0),
    approval_ref uuid NOT NULL UNIQUE REFERENCES identity_binding.audit_refs(ref),
    approved_at timestamptz NOT NULL,
    approved_by name NOT NULL CHECK (approved_by='safeai_idbind_approver'),
    UNIQUE (issuer,subject)
);
CREATE INDEX binding_actor ON identity_binding.bindings(user_id,organization_id);
CREATE TABLE identity_binding.revocations (
    binding_id uuid PRIMARY KEY REFERENCES identity_binding.bindings(id),
    revoked_epoch bigint NOT NULL UNIQUE CHECK (revoked_epoch>0),
    change_ref uuid NOT NULL UNIQUE REFERENCES identity_binding.audit_refs(ref),
    revoked_at timestamptz NOT NULL,
    revoked_by name NOT NULL CHECK (revoked_by IN ('safeai_idbind_proposer','safeai_idbind_approver'))
);
CREATE FUNCTION identity_binding.reject_mutation() RETURNS trigger LANGUAGE plpgsql
SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='APPEND_ONLY_IDENTITY_HISTORY';
END;
$$;
CREATE TRIGGER append_only_proposals BEFORE UPDATE OR DELETE OR TRUNCATE ON identity_binding.proposals
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
CREATE TRIGGER append_only_bindings BEFORE UPDATE OR DELETE OR TRUNCATE ON identity_binding.bindings
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
CREATE TRIGGER append_only_revocations BEFORE UPDATE OR DELETE OR TRUNCATE ON identity_binding.revocations
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
CREATE TRIGGER append_only_audit BEFORE UPDATE OR DELETE OR TRUNCATE ON identity_binding.audit_refs
    FOR EACH STATEMENT EXECUTE FUNCTION identity_binding.reject_mutation();
-- Fire even when a privileged maintenance session selects replica mode.
ALTER TABLE identity_binding.proposals ENABLE ALWAYS TRIGGER append_only_proposals;
ALTER TABLE identity_binding.bindings ENABLE ALWAYS TRIGGER append_only_bindings;
ALTER TABLE identity_binding.revocations ENABLE ALWAYS TRIGGER append_only_revocations;
ALTER TABLE identity_binding.audit_refs ENABLE ALWAYS TRIGGER append_only_audit;
CREATE FUNCTION identity_binding.assert_actor(p_allowed name[]) RETURNS void LANGUAGE plpgsql
SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF NOT (session_user=ANY(p_allowed)) OR current_setting('transaction_isolation')<>'read committed'
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname=session_user
            AND r.rolcanlogin AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole
                OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid))
        OR has_database_privilege(session_user,current_database(),'CREATE,TEMP')
        OR has_schema_privilege(session_user,'public','CREATE')
        OR current_setting('session_replication_role')<>'origin'
        OR EXISTS (SELECT FROM pg_namespace n
            WHERE n.nspname IN ('identity_binding','step_up_lab','permit_issuance_lab','persistent_intent_lab')
            AND has_schema_privilege(session_user,n.oid,'CREATE')) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_IDENTITY_REGISTRY_ACTOR';
    END IF;
END;
$$;
-- Only for write paths, never for STABLE read functions. The trusted caller must
-- commit in autocommit and must not reset synchronous_commit before commit.
CREATE FUNCTION identity_binding.require_durable_write() RETURNS void LANGUAGE plpgsql
SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='DURABLE_STORAGE_REQUIRED';
    END IF;
    PERFORM set_config('synchronous_commit','on',true);
END;
$$;
CREATE FUNCTION identity_binding.propose(p_id uuid,p_issuer text,p_subject uuid,p_org uuid,p_user uuid,p_ref uuid)
RETURNS bigint LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE e bigint;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_idbind_proposer']::name[]);
    PERFORM identity_binding.require_durable_write();
    SELECT epoch INTO STRICT e FROM identity_binding.registry_state WHERE singleton FOR UPDATE;
    IF EXISTS (SELECT FROM identity_binding.bindings b WHERE b.issuer=p_issuer AND b.subject=p_subject)
        OR EXISTS (SELECT FROM identity_binding.bindings b WHERE b.user_id=p_user AND
            (b.organization_id<>p_org OR NOT EXISTS (SELECT FROM identity_binding.revocations r WHERE r.binding_id=b.id))) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='IDENTITY_COLLISION_OR_RETIRED_SUBJECT';
    END IF;
    INSERT INTO identity_binding.audit_refs VALUES (p_ref);
    INSERT INTO identity_binding.proposals VALUES (p_id,p_issuer,p_subject,p_org,p_user,p_ref,e,clock_timestamp(),session_user);
    RETURN e;
END;
$$;
CREATE FUNCTION identity_binding.approve(p_id uuid,p_ref uuid)
RETURNS bigint LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE e bigint; p identity_binding.proposals%ROWTYPE;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_idbind_approver']::name[]);
    PERFORM identity_binding.require_durable_write();
    SELECT epoch INTO STRICT e FROM identity_binding.registry_state WHERE singleton FOR UPDATE;
    SELECT * INTO STRICT p FROM identity_binding.proposals WHERE id=p_id;
    IF p.expected_epoch<>e OR p.proposed_at<clock_timestamp()-interval '24 hours'
        OR p.proposed_at>clock_timestamp() THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='STALE_IDENTITY_PROPOSAL';
    END IF;
    IF EXISTS (SELECT FROM identity_binding.bindings b WHERE b.issuer=p.issuer AND b.subject=p.subject)
        OR EXISTS (SELECT FROM identity_binding.bindings b WHERE b.user_id=p.user_id AND
            (b.organization_id<>p.organization_id OR NOT EXISTS (SELECT FROM identity_binding.revocations r WHERE r.binding_id=b.id))) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='IDENTITY_COLLISION_OR_RETIRED_SUBJECT';
    END IF;
    INSERT INTO identity_binding.audit_refs VALUES (p_ref);
    UPDATE identity_binding.registry_state SET epoch=epoch+1 WHERE singleton RETURNING epoch INTO STRICT e;
    INSERT INTO identity_binding.bindings VALUES (p.id,p.issuer,p.subject,p.organization_id,p.user_id,e,p_ref,clock_timestamp(),session_user);
    RETURN e;
END;
$$;
CREATE FUNCTION identity_binding.revoke(p_id uuid,p_ref uuid)
RETURNS bigint LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
DECLARE e bigint;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_idbind_proposer','safeai_idbind_approver']::name[]);
    PERFORM identity_binding.require_durable_write();
    SELECT epoch INTO STRICT e FROM identity_binding.registry_state WHERE singleton FOR UPDATE;
    IF NOT EXISTS (SELECT FROM identity_binding.bindings b WHERE b.id=p_id)
        OR EXISTS (SELECT FROM identity_binding.revocations r WHERE r.binding_id=p_id) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='IDENTITY_NOT_ACTIVE';
    END IF;
    INSERT INTO identity_binding.audit_refs VALUES (p_ref);
    UPDATE identity_binding.registry_state SET epoch=epoch+1 WHERE singleton RETURNING epoch INTO STRICT e;
    INSERT INTO identity_binding.revocations VALUES (p_id,e,p_ref,clock_timestamp(),session_user);
    RETURN e;
END;
$$;
-- The second operator must see the immutable proposal before approving it.
CREATE FUNCTION identity_binding.inspect_proposal(p_id uuid)
RETURNS TABLE(id uuid,issuer text,subject uuid,organization_id uuid,user_id uuid,change_ref uuid,
    expected_epoch bigint,proposed_at timestamptz,proposed_by name)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_idbind_approver']::name[]);
    RETURN QUERY SELECT p.id,p.issuer,p.subject,p.organization_id,p.user_id,p.change_ref,
        p.expected_epoch,p.proposed_at,p.proposed_by FROM identity_binding.proposals p WHERE p.id=p_id;
END;
$$;
CREATE FUNCTION identity_binding.read_pair(p_owner uuid,p_approver uuid)
RETURNS TABLE(binding_id uuid,issuer text,subject uuid,organization_id uuid,user_id uuid,
    enrolled_epoch bigint,registry_epoch bigint)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_idbind_reader']::name[]);
    IF p_owner IS NULL OR p_approver IS NULL OR p_owner=p_approver THEN RETURN; END IF;
    RETURN QUERY SELECT b.id,b.issuer,b.subject,b.organization_id,b.user_id,b.enrolled_epoch,s.epoch
        FROM identity_binding.bindings b CROSS JOIN identity_binding.registry_state s
        WHERE s.singleton AND b.id IN (p_owner,p_approver)
        AND NOT EXISTS (SELECT FROM identity_binding.revocations r WHERE r.binding_id=b.id);
END;
$$;
REVOKE ALL ON ALL TABLES IN SCHEMA identity_binding FROM PUBLIC,safeai_idbind_proposer,safeai_idbind_approver,safeai_idbind_reader;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA identity_binding FROM PUBLIC,safeai_idbind_proposer,safeai_idbind_approver,safeai_idbind_reader;
GRANT USAGE ON SCHEMA identity_binding TO safeai_idbind_proposer,safeai_idbind_approver,safeai_idbind_reader;
GRANT EXECUTE ON FUNCTION identity_binding.propose(uuid,text,uuid,uuid,uuid,uuid) TO safeai_idbind_proposer;
GRANT EXECUTE ON FUNCTION identity_binding.inspect_proposal(uuid),identity_binding.approve(uuid,uuid) TO safeai_idbind_approver;
GRANT EXECUTE ON FUNCTION identity_binding.revoke(uuid,uuid) TO safeai_idbind_proposer,safeai_idbind_approver;
GRANT EXECUTE ON FUNCTION identity_binding.read_pair(uuid,uuid) TO safeai_idbind_reader;
RESET ROLE;
