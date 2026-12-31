#!/usr/bin/env bash
# Local Docker only; read-only. Never run against production.
set -Eeuo pipefail
docker exec -i safeai-local-postgres-1 sh -c     'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d safeai -f -' <<'SQL'
BEGIN READ ONLY;
DO $preflight$
DECLARE v text;
BEGIN
    IF current_database()<>'safeai' THEN RAISE EXCEPTION 'Expected local safeai'; END IF;
    SELECT version INTO v FROM public.flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1;
    IF v IS NULL OR v NOT IN ('108','109','110','111','112','113','114','115','116','117','118','119') THEN RAISE EXCEPTION 'Expected V108/V109/V110/V111/V112/V113/V114/V115/V116/V117/V118/V119, got %',v; END IF;
    IF NOT EXISTS (SELECT FROM pg_roles p WHERE p.rolname='safeai_erasure_authority_source'
        AND NOT (p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit)
        AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid)) THEN
        RAISE EXCEPTION 'Missing/unsafe authority source; for V108 run reviewed prepare-execution-authority-v109.sql offline';
    END IF;
    IF has_database_privilege('safeai_erasure_authority_source',current_database(),'CREATE,TEMP')
        OR NOT has_database_privilege('safeai_erasure_authority_source',current_database(),'CONNECT')
        OR has_schema_privilege('safeai_erasure_authority_source','public','CREATE') THEN
        RAISE EXCEPTION 'Unsafe authority source capabilities; DBA review required';
    END IF;
    IF v IN ('109','110','111','112','113','114','115','116','117','118','119') AND NOT EXISTS (SELECT FROM public.flyway_schema_history
        WHERE version='109' AND checksum=-2147206670 AND installed_by='safeai_migrator' AND success) THEN
        RAISE EXCEPTION 'Unexpected V109 history';
    END IF;
    RAISE NOTICE 'Authority preflight PASS, schema V%', v;
END;
$preflight$;
ROLLBACK;
SQL
