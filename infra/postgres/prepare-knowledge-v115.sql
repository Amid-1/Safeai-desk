-- SafeAI-Desk/infra/postgres/prepare-knowledge-v115.sql
-- Подготовка существующей V114 администратором перед штатным Flyway.
BEGIN;
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='5s';
DO $version$
BEGIN
    IF NOT EXISTS (SELECT FROM public.flyway_schema_history
        WHERE version='114' AND success AND checksum=575987256 AND installed_by='safeai_migrator')
        OR (SELECT version FROM public.flyway_schema_history WHERE version IS NOT NULL
            ORDER BY installed_rank DESC LIMIT 1) IS DISTINCT FROM '114'
        OR EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success)
    THEN RAISE EXCEPTION 'Expected reviewed V114'; END IF;
END $version$;
DO $knowledge_bootstrap$
BEGIN
    PERFORM pg_advisory_xact_lock(115,729);
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='safeai_knowledge_verifier') THEN
        CREATE ROLE safeai_knowledge_verifier NOLOGIN NOINHERIT NOSUPERUSER
            NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
    END IF;
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='safeai_knowledge_verifier'
               AND (rolcanlogin OR rolinherit OR rolsuper OR rolcreatedb OR rolcreaterole
                    OR rolreplication OR rolbypassrls OR rolconfig IS NOT NULL))
        OR EXISTS (SELECT FROM pg_auth_members WHERE 'safeai_knowledge_verifier'::regrole IN (roleid,member))
    THEN RAISE EXCEPTION 'Unsafe Knowledge verifier'; END IF;
    IF NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='knowledge_guard') THEN
        CREATE SCHEMA knowledge_guard AUTHORIZATION safeai_migrator;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='knowledge_guard'
                   AND nspowner='safeai_migrator'::regrole)
    THEN RAISE EXCEPTION 'Unexpected Knowledge schema owner'; END IF;
END $knowledge_bootstrap$;
DO $empty$
BEGIN
    IF EXISTS (SELECT FROM pg_class WHERE relnamespace='knowledge_guard'::regnamespace)
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='knowledge_guard'::regnamespace)
       OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) x
                  WHERE nspname='knowledge_guard' AND x.grantee<>n.nspowner)
    THEN RAISE EXCEPTION 'Expected empty private Knowledge schema'; END IF;
END $empty$;
COMMIT;
