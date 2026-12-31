-- SafeAI-Desk/infra/postgres/prepare-account-v118.sql
-- Однократная подготовка DBA. Пароли, LOGIN и активация не выдаются.
DO $bootstrap$
DECLARE n text;
BEGIN
 FOREACH n IN ARRAY ARRAY['safeai_account_api','safeai_account_verifier','safeai_account_worker','safeai_account_dispatch'] LOOP
  IF NOT EXISTS(SELECT FROM pg_roles WHERE rolname=n) THEN
   EXECUTE format('CREATE ROLE %I NOLOGIN NOINHERIT',n);
  END IF;
  IF EXISTS(SELECT FROM pg_roles r WHERE rolname=n AND (rolcanlogin OR rolinherit OR rolsuper OR rolcreatedb
    OR rolcreaterole OR rolreplication OR rolbypassrls OR rolconfig IS NOT NULL
    OR EXISTS(SELECT FROM pg_auth_members WHERE r.oid IN(roleid,member))))
  THEN RAISE EXCEPTION 'Unsafe account role %',n; END IF;
 END LOOP;
 IF NOT EXISTS(SELECT FROM pg_namespace WHERE nspname='account_guard') THEN
  CREATE SCHEMA account_guard AUTHORIZATION safeai_migrator;
 END IF;
 IF NOT EXISTS(SELECT FROM pg_namespace WHERE nspname='account_guard' AND nspowner='safeai_migrator'::regrole)
 THEN RAISE EXCEPTION 'Unsafe account schema'; END IF;
END $bootstrap$;
