-- SafeAI-Desk/attestation-service/sql/bootstrap/upgrade-v7-mfa-event-reader.sql
-- Purpose: Provision ONLY the new NOLOGIN MFA event reader in an existing dedicated V7 lab.
-- Privileged maintenance, not a Flyway migration. Run once in a transaction only after
-- a verified backup and Flyway validation of existing V1-V7. Never run on production.
DO $guard$
BEGIN
    IF current_database()<>'safeai_attestation_lab' OR pg_is_in_recovery()
        OR current_setting('server_version_num')::integer NOT BETWEEN 160000 AND 169999
        OR current_user<>session_user
        OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname=session_user AND rolsuper)
        OR EXISTS (SELECT FROM pg_roles WHERE rolname IN ('safeai_app','safeai_migrator','safeai_mfa_event_reader'))
        OR to_regclass('attestation_history.flyway_schema_history') IS NULL
        OR to_regclass('persistent_intent_lab.receipts') IS NULL
        OR to_regclass('permit_issuance_lab.signing_outcomes') IS NULL
        OR to_regprocedure('persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid)') IS NULL
        OR to_regprocedure('persistent_intent_lab.read_committed_mfa_events(uuid,text,uuid,uuid)') IS NOT NULL
        OR NOT EXISTS (SELECT FROM pg_namespace n WHERE n.nspname='attestation_history'
            AND n.nspowner='safeai_attestation_migrator'::regrole)
        OR NOT EXISTS (SELECT FROM pg_namespace n WHERE n.nspname='persistent_intent_lab'
            AND n.nspowner='safeai_idbind_owner'::regrole)
        OR EXISTS (SELECT FROM pg_database d CROSS JOIN LATERAL aclexplode(coalesce(d.datacl,acldefault('d',d.datdba))) a
            WHERE d.datname=current_database() AND a.grantee=0)
        OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(coalesce(n.nspacl,acldefault('n',n.nspowner))) a
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema' AND a.grantee=0)
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_V7_MFA_EVENT_READER_UPGRADE';
    END IF;
    IF (SELECT string_agg(version,',' ORDER BY installed_rank)
            FROM attestation_history.flyway_schema_history WHERE version IS NOT NULL)
                IS DISTINCT FROM '1,2,3,4,5,6,7'
        OR EXISTS (SELECT FROM attestation_history.flyway_schema_history WHERE NOT success) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNEXPECTED_V7_FLYWAY_HISTORY';
    END IF;
    -- Both statements run atomically even if a caller forgot psql -1.
    -- No schema/table/function grants; V8 provides the sole reviewed function grant.
    CREATE ROLE safeai_mfa_event_reader NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
    GRANT CONNECT ON DATABASE safeai_attestation_lab TO safeai_mfa_event_reader;
END;
$guard$;
