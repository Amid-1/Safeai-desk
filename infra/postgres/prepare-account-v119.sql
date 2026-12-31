-- SafeAI-Desk/infra/postgres/prepare-account-v119.sql
-- Администратор создаёт только закрытую схему. Роли остаются без LOGIN.
DO $r66$
BEGIN
 IF NOT EXISTS(SELECT FROM pg_namespace WHERE nspname='account_flow') THEN
  CREATE SCHEMA account_flow AUTHORIZATION safeai_migrator;
 END IF;
 IF NOT EXISTS(SELECT FROM pg_namespace WHERE nspname='account_flow' AND nspowner='safeai_migrator'::regrole)
 THEN RAISE EXCEPTION 'Unsafe account_flow schema'; END IF;
END $r66$;
