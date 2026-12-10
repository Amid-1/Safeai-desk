-- Offline bootstrap for an existing V110 database. Run under the trusted bootstrap superuser.
-- Does not enable LOGIN, set passwords, modify Flyway or grant access to tables.
DO $prepare$
BEGIN
    IF current_user<>session_user OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname=session_user AND rolsuper)
        OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='110' AND success AND installed_by='safeai_migrator' AND checksum=1419249503)
        OR EXISTS (SELECT FROM public.flyway_schema_history WHERE version='111') THEN
        RAISE EXCEPTION 'Expected bootstrap login and V110 before V111';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='safeai_erasure_inventory_source') THEN
        CREATE ROLE safeai_erasure_inventory_source NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT;
    END IF;
    IF EXISTS (SELECT FROM pg_roles p WHERE p.rolname='safeai_erasure_inventory_source'
        AND (p.rolcanlogin OR p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit
          OR EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid))) THEN
        RAISE EXCEPTION 'Unsafe or enabled inventory source; DBA review required';
    END IF;
    IF has_schema_privilege('safeai_erasure_inventory_source','public','CREATE')
        OR has_database_privilege('safeai_erasure_inventory_source',current_database(),'TEMP,CREATE') THEN
        RAISE EXCEPTION 'Unsafe default capabilities; DBA review required';
    END IF;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO safeai_erasure_inventory_source',current_database());
END;
$prepare$;
GRANT USAGE ON SCHEMA public TO safeai_erasure_inventory_source;
