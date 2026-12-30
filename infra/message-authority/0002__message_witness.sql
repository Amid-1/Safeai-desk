-- PostgreSQL 16, dedicated independent cluster. Install once in a single DBA transaction.
-- No seed row, login credential, runtime membership, or execution authority is granted here.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '60s';
DO $$
BEGIN
    IF current_database() <> 'safeai_message_witness' OR current_user <> session_user
       OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname = session_user AND rolsuper)
       OR EXISTS (SELECT FROM pg_roles WHERE starts_with(rolname::text, 'safeai_'))
       OR EXISTS (SELECT FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname NOT IN ('information_schema','public'))
       OR EXISTS (SELECT FROM pg_class WHERE relnamespace = 'public'::regnamespace)
       OR current_setting('server_version_num')::integer / 10000 <> 16
       OR current_setting('fsync') <> 'on' OR current_setting('full_page_writes') <> 'on'
       OR current_setting('synchronous_commit') <> 'on' OR pg_is_in_recovery() THEN
        RAISE EXCEPTION 'Invalid witness target';
    END IF;
END $$;
CREATE ROLE safeai_message_witness_owner NOLOGIN NOINHERIT;
CREATE ROLE safeai_message_witness_reader NOLOGIN NOINHERIT;
CREATE ROLE safeai_message_witness_publisher NOLOGIN NOINHERIT;
REVOKE ALL ON DATABASE safeai_message_witness FROM PUBLIC;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT CONNECT ON DATABASE safeai_message_witness TO safeai_message_witness_reader, safeai_message_witness_publisher;
CREATE SCHEMA message_witness AUTHORIZATION safeai_message_witness_owner;
SET LOCAL ROLE safeai_message_witness_owner;
SET LOCAL search_path = pg_catalog, pg_temp;
ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

CREATE TABLE message_witness.history (
    sequence bigint PRIMARY KEY CHECK (sequence BETWEEN 1 AND 4096),
    accepted_at timestamptz NOT NULL CHECK (isfinite(accepted_at)),
    payload bytea NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 4096),
    cursor_hash bytea NOT NULL UNIQUE CHECK (octet_length(cursor_hash) = 32)
);

CREATE FUNCTION message_witness.reject_change() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'WITNESS_HISTORY_APPEND_ONLY';
END $$;
CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON message_witness.history
    FOR EACH STATEMENT EXECUTE FUNCTION message_witness.reject_change();
ALTER TABLE message_witness.history ENABLE ALWAYS TRIGGER immutable;

-- Genesis is an offline digest of the pinned head and governance keys.
CREATE FUNCTION message_witness.initialize(anchor bytea) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF current_user <> 'safeai_message_witness_owner' OR current_setting('synchronous_commit') <> 'on'
       OR EXISTS (SELECT FROM message_witness.history)
       OR octet_length(anchor) IS DISTINCT FROM 32 THEN RAISE EXCEPTION 'Invalid witness anchor'; END IF;
    INSERT INTO message_witness.history VALUES (1, clock_timestamp(), anchor, anchor);
END $$;

-- Validate both runtime roles and the append-only storage before relying on any history.
CREATE FUNCTION message_witness.check_session() RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    own oid := 'safeai_message_witness_owner'::regrole;
    rd oid := 'safeai_message_witness_reader'::regrole;
    pub oid := 'safeai_message_witness_publisher'::regrole;
    ns oid := 'message_witness'::regnamespace;
    hist oid := 'message_witness.history'::regclass;
BEGIN
    IF current_user <> 'safeai_message_witness_owner'
       OR session_user NOT IN ('safeai_message_witness_reader', 'safeai_message_witness_publisher')
       OR current_database() <> 'safeai_message_witness' OR pg_is_in_recovery()
       OR current_setting('server_version_num')::integer / 10000 <> 16
       OR current_setting('fsync') <> 'on' OR current_setting('full_page_writes') <> 'on'
       OR current_setting('synchronous_commit') <> 'on' OR current_setting('transaction_isolation') <> 'read committed'
       OR (current_setting('transaction_read_only') = 'on') <> (session_user = 'safeai_message_witness_reader')
       OR (SELECT count(*) FROM pg_roles r WHERE r.oid IN (own, rd, pub) AND r.rolcanlogin = (r.oid <> own)
           AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
           AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.roleid = r.oid OR m.member = r.oid)) <> 3
       OR EXISTS (SELECT FROM pg_shdepend WHERE refclassid = 'pg_authid'::regclass AND refobjid IN (rd,pub) AND deptype = 'o')
       OR EXISTS (SELECT FROM pg_roles r WHERE r.oid IN (rd,pub)
           AND (has_database_privilege(r.oid,current_database(),'CREATE,TEMP,CONNECT WITH GRANT OPTION')
             OR has_schema_privilege(r.oid,'public','CREATE,USAGE')
             OR has_schema_privilege(r.oid,ns,'CREATE,USAGE WITH GRANT OPTION')))
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid = ns AND nspowner = own)
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = hist AND relowner = own AND relkind = 'r'
           AND relpersistence = 'p' AND NOT (relrowsecurity OR relforcerowsecurity OR relispartition OR relhassubclass OR relhasrules))
       OR NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid = hist AND tgname = 'immutable' AND tgenabled = 'A'
           AND tgtype = 58 AND tgfoid = 'message_witness.reject_change()'::regprocedure)
       OR EXISTS (SELECT FROM pg_trigger WHERE tgrelid = hist AND tgname <> 'immutable')
       OR (SELECT count(*) FROM pg_index WHERE indrelid = hist AND indisvalid AND indisready AND indislive AND indisunique) <> 2
       OR NOT has_table_privilege(rd, hist, 'SELECT')
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a WHERE c.oid = hist
           AND a.grantee <> own AND (a.grantee <> rd OR a.is_grantable OR a.privilege_type <> 'SELECT'))
       OR EXISTS (SELECT FROM pg_attribute WHERE attrelid = hist AND attacl IS NOT NULL)
       OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
           WHERE p.pronamespace = ns AND (p.proowner <> own OR (a.grantee <> own AND (a.is_grantable
               OR NOT ((a.grantee IN (rd,pub) AND p.oid = 'message_witness.check_session()'::regprocedure)
                 OR (a.grantee = pub AND p.oid =
                    'message_witness.append_next(bigint,bytea,bytea,timestamptz,timestamptz)'::regprocedure))))))
    THEN RAISE EXCEPTION USING ERRCODE = '42501', MESSAGE = 'UNSAFE_WITNESS_SESSION'; END IF;
END $$;

CREATE FUNCTION message_witness.append_next(prior bigint, expected bytea, body bytea,
                                            valid_from timestamptz, valid_until timestamptz)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    tip message_witness.history%ROWTYPE;
    observed timestamptz;
BEGIN
    PERFORM message_witness.check_session();
    IF session_user <> 'safeai_message_witness_publisher' THEN
        RAISE EXCEPTION 'Invalid witness publisher';
    END IF;
    LOCK TABLE message_witness.history IN SHARE ROW EXCLUSIVE MODE;
    SELECT * INTO STRICT tip FROM message_witness.history ORDER BY sequence DESC LIMIT 1;
    observed := clock_timestamp();
    IF tip.sequence IS DISTINCT FROM prior OR tip.cursor_hash IS DISTINCT FROM expected
       OR observed < tip.accepted_at OR valid_from IS NULL OR valid_until IS NULL
       OR observed < valid_from OR observed >= valid_until THEN RETURN false; END IF;
    INSERT INTO message_witness.history VALUES
        (prior + 1, observed, body, sha256(expected || body || timestamptz_send(observed)));
    RETURN true;
END $$;

REVOKE ALL ON ALL FUNCTIONS IN SCHEMA message_witness FROM PUBLIC;
GRANT USAGE ON SCHEMA message_witness TO safeai_message_witness_reader, safeai_message_witness_publisher;
GRANT EXECUTE ON FUNCTION message_witness.check_session() TO safeai_message_witness_reader, safeai_message_witness_publisher;
GRANT SELECT ON message_witness.history TO safeai_message_witness_reader;
GRANT EXECUTE ON FUNCTION message_witness.append_next(bigint,bytea,bytea,timestamptz,timestamptz)
    TO safeai_message_witness_publisher;
RESET ROLE;
