-- Existing V108 databases only, offline under the trusted bootstrap superuser.
-- psql -X -v ON_ERROR_STOP=1 -1 -f prepare-execution-authority-v109.sql
-- No LOGIN/password, no app/worker grants, no migration history modification.
DO $prepare$
BEGIN
    IF current_user<>session_user OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname=session_user AND rolsuper)
        OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='108' AND success AND installed_by='safeai_migrator')
        OR EXISTS (SELECT FROM public.flyway_schema_history WHERE version::text='109') THEN
        RAISE EXCEPTION 'Expected bootstrap login and V108 before V109';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='safeai_erasure_authority_source') THEN
        CREATE ROLE safeai_erasure_authority_source NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT;
    END IF;
    IF EXISTS (SELECT FROM pg_roles p WHERE p.rolname='safeai_erasure_authority_source'
        AND (p.rolcanlogin OR p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit
          OR EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid))) THEN
        RAISE EXCEPTION 'Unsafe or already enabled authority source; DBA review required';
    END IF;
    IF has_schema_privilege('safeai_erasure_authority_source','public','CREATE')
        OR has_database_privilege('safeai_erasure_authority_source',current_database(),'TEMP,CREATE') THEN
        RAISE EXCEPTION 'Unsafe public/database default capabilities; run reviewed bootstrap offline';
    END IF;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO safeai_erasure_authority_source',current_database());
END;
$prepare$;
GRANT USAGE ON SCHEMA public TO safeai_erasure_authority_source;
