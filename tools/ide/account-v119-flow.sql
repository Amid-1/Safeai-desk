-- SafeAI-Desk/tools/ide/account-v119-flow.sql
-- Только для DDL-модели IntelliJ вместе с account-v118-guard.sql. В БД не запускать.
CREATE SCHEMA account_flow;
CREATE TABLE account_guard.seal_v118 (singleton boolean DEFAULT true NOT NULL,digest bytea NOT NULL);
CREATE FUNCTION account_flow.options(org uuid, u uuid) RETURNS jsonb
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM org, u;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_flow.details(p uuid, org uuid, u uuid) RETURNS jsonb
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p, org, u;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_flow.open_plan(q uuid, org uuid, u uuid, s uuid) RETURNS uuid
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM q, org, u, s;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_flow.evidence(p uuid) RETURNS TABLE(deployment uuid,binding text)
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_flow.dispatch_binding(p uuid, l uuid) RETURNS TABLE(deployment uuid,binding text)
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p, l;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_flow.completed(p uuid, d uuid) RETURNS boolean
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p, d;
    RAISE EXCEPTION 'IDE model only';
END $$;
CREATE FUNCTION account_flow.confirm_logout(p uuid, l uuid, expected text) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p, l, expected;
    RAISE EXCEPTION 'IDE model only';
END $$;
