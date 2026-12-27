-- SafeAI-Desk/attestation-service/sql/bootstrap/bootstrap-roles.sql
-- Purpose: One-time privileged bootstrap of dedicated PostgreSQL roles and schemas; no application tables.

-- Dedicated disposable PostgreSQL 16 cluster only. Execute once as bootstrap admin:
-- psql -X -v ON_ERROR_STOP=1 -1 -d safeai_attestation_lab -f bootstrap-roles.sql
-- No application DB, no login passwords, no production issuer.
DO $bootstrap$
BEGIN
    IF current_database() <> 'safeai_attestation_lab' OR current_user <> session_user
        OR current_setting('server_version_num')::integer NOT BETWEEN 160000 AND 169999
        OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname=session_user AND rolsuper)
        OR EXISTS (SELECT FROM pg_roles WHERE rolname IN
            ('safeai_idbind_owner','safeai_idbind_proposer','safeai_idbind_approver','safeai_idbind_reader','safeai_stepup_lab','safeai_permit_reserver','safeai_permit_outcome_writer','safeai_permit_outcome_verifier','safeai_permit_reconciler','safeai_intent_lab','safeai_receipt_reader','safeai_mfa_event_reader','safeai_attestation_migrator','safeai_app','safeai_migrator'))
        OR EXISTS (SELECT FROM pg_namespace WHERE nspname IN ('identity_binding','step_up_lab','permit_issuance_lab','persistent_intent_lab','attestation_history')) THEN
        RAISE EXCEPTION 'Expected fresh dedicated attestation lab database and cluster';
    END IF;
END;
$bootstrap$;
CREATE ROLE safeai_idbind_owner NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_idbind_proposer NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_idbind_approver NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_idbind_reader NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_stepup_lab NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_permit_reserver NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_permit_outcome_writer NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_permit_outcome_verifier NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_permit_reconciler NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_intent_lab NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_receipt_reader NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_mfa_event_reader NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_attestation_migrator NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
REVOKE ALL ON DATABASE safeai_attestation_lab FROM PUBLIC;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT CONNECT ON DATABASE safeai_attestation_lab TO safeai_idbind_proposer,safeai_idbind_approver,safeai_idbind_reader,safeai_stepup_lab,safeai_permit_reserver,safeai_permit_outcome_writer,safeai_permit_outcome_verifier,safeai_permit_reconciler,safeai_intent_lab,safeai_receipt_reader,safeai_mfa_event_reader,safeai_attestation_migrator;
-- Migration operator has explicit SET ROLE only; runtime actors have no memberships.
GRANT safeai_idbind_owner TO safeai_attestation_migrator WITH ADMIN FALSE, INHERIT FALSE, SET TRUE;
CREATE SCHEMA attestation_history AUTHORIZATION safeai_attestation_migrator;
REVOKE ALL ON SCHEMA attestation_history FROM PUBLIC;
CREATE SCHEMA identity_binding AUTHORIZATION safeai_idbind_owner;
REVOKE ALL ON SCHEMA identity_binding FROM PUBLIC;
CREATE SCHEMA step_up_lab AUTHORIZATION safeai_idbind_owner;
REVOKE ALL ON SCHEMA step_up_lab FROM PUBLIC;
CREATE SCHEMA permit_issuance_lab AUTHORIZATION safeai_idbind_owner;
REVOKE ALL ON SCHEMA permit_issuance_lab FROM PUBLIC;
CREATE SCHEMA persistent_intent_lab AUTHORIZATION safeai_idbind_owner;
REVOKE ALL ON SCHEMA persistent_intent_lab FROM PUBLIC;
