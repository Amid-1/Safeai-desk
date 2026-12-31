-- SafeAI-Desk/tools/ide/account-v118-guard.sql
-- Только модель IntelliJ для PostgreSQL 16. Не выполнять в БД. Функции заменены заглушками.
CREATE SCHEMA account_guard;
CREATE TABLE account_guard.activation (
    singleton boolean DEFAULT true NOT NULL,
    deployment uuid NOT NULL,
    issuer text NOT NULL,
    key_version integer NOT NULL,
    boot timestamp with time zone DEFAULT pg_postmaster_start_time() NOT NULL,
    database_oid oid NOT NULL
);
CREATE TABLE account_guard.consent (
    plan_id uuid NOT NULL,
    actor uuid NOT NULL,
    recorded_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    tx xid8 DEFAULT pg_current_xact_id() NOT NULL,
    proof bytea NOT NULL,
    jti text NOT NULL,
    payload text NOT NULL
);
CREATE TABLE account_guard.identity_map (
    tenant uuid NOT NULL,
    actor uuid NOT NULL,
    issuer text NOT NULL,
    sub uuid NOT NULL
);
CREATE TABLE account_guard.logout_ack (
    plan_id uuid NOT NULL,
    done_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL
);
CREATE TABLE account_guard.logout_job (
    plan_id uuid NOT NULL,
    issuer text NOT NULL,
    sub uuid NOT NULL,
    lease uuid,
    retry_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    attempts integer DEFAULT 0 NOT NULL
);
CREATE TABLE account_guard.plan (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    request_id uuid NOT NULL,
    tenant uuid NOT NULL,
    subject uuid NOT NULL,
    successor uuid NOT NULL,
    reviewer uuid NOT NULL,
    inventory jsonb NOT NULL,
    created_tx xid8 DEFAULT pg_current_xact_id() NOT NULL,
    expires_at timestamp with time zone DEFAULT (clock_timestamp() + '00:05:00'::interval) NOT NULL
);
CREATE TABLE account_guard.receipt (
    request_id uuid NOT NULL,
    plan_id uuid NOT NULL,
    owners_transferred integer NOT NULL,
    memberships_removed integer NOT NULL,
    tokens_revoked integer NOT NULL,
    prepared_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    result text DEFAULT 'LOCAL_ACCESS_DISABLED'::text NOT NULL
);
CREATE TABLE account_guard.seal (
    singleton boolean DEFAULT true NOT NULL,
    digest bytea NOT NULL
);
CREATE FUNCTION account_guard.accept(p uuid, org uuid, u uuid, body text, j text, sig bytea) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p, org, u, body, j, sig;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_guard.ack_logout(p uuid, l uuid) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p, l;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_guard.active() RETURNS boolean
LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'IDE model only'; END $$;
CREATE FUNCTION account_guard.catalog_digest() RETURNS bytea
LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'IDE model only'; END $$;
CREATE FUNCTION account_guard.catalog_ok() RETURNS boolean
LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'IDE model only'; END $$;
CREATE FUNCTION account_guard.challenge(p uuid, org uuid, u uuid) RETURNS TABLE(issuer text, sub uuid, body text, key_version integer)
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p, org, u;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_guard.claim_logout() RETURNS TABLE(plan_id uuid, issuer text, sub uuid, lease uuid)
LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'IDE model only'; END $$;
CREATE FUNCTION account_guard.guard_job() RETURNS trigger
LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'IDE model only'; END $$;
CREATE FUNCTION account_guard.immutable() RETURNS trigger
LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'IDE model only'; END $$;
CREATE FUNCTION account_guard.inspect(p uuid, org uuid, u uuid) RETURNS jsonb
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p, org, u;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_guard.local_oid() RETURNS oid
LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'IDE model only'; END $$;
CREATE FUNCTION account_guard.prepare_access(p uuid) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_guard.proofs(p uuid) RETURNS TABLE(payload text, jti text, proof bytea, key_version integer)
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_guard.propose(q uuid, org uuid, u uuid, s uuid, r uuid) RETURNS uuid
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM q, org, u, s, r;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_guard.snapshot(q uuid, org uuid, u uuid, s uuid, r uuid) RETURNS jsonb
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM q, org, u, s, r;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_guard.validate_plan(p uuid) RETURNS account_guard.plan
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE TRIGGER freeze_ack BEFORE DELETE OR UPDATE OR TRUNCATE ON account_guard.logout_ack FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_activation BEFORE DELETE OR UPDATE OR TRUNCATE ON account_guard.activation FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_binding BEFORE DELETE OR UPDATE OR TRUNCATE ON account_guard.identity_map FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_consent BEFORE DELETE OR UPDATE OR TRUNCATE ON account_guard.consent FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_job BEFORE DELETE OR TRUNCATE ON account_guard.logout_job FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_plan BEFORE DELETE OR UPDATE OR TRUNCATE ON account_guard.plan FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_receipt BEFORE DELETE OR UPDATE OR TRUNCATE ON account_guard.receipt FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER freeze_seal BEFORE DELETE OR UPDATE OR TRUNCATE ON account_guard.seal FOR EACH STATEMENT EXECUTE FUNCTION account_guard.immutable();
CREATE TRIGGER guard_job BEFORE UPDATE ON account_guard.logout_job FOR EACH ROW EXECUTE FUNCTION account_guard.guard_job();
