-- R3b.5g.2. Dedicated PostgreSQL 16 cluster, outside both journal restore domains.
-- Install once as DBA in one transaction (psql -X -v ON_ERROR_STOP=1 -1).
-- This is NOT a Flyway migration. No login, identity or initial head is supplied.
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='60s';
DO $$
BEGIN
    IF current_database()<>'safeai_message_authority' OR current_user<>session_user
        OR current_setting('server_version_num')::int NOT BETWEEN 160000 AND 169999
        OR pg_is_in_recovery() OR current_setting('fsync')<>'on'
        OR current_setting('full_page_writes')<>'on' OR current_setting('synchronous_commit')<>'on'
        OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname=session_user AND rolsuper)
        OR EXISTS (SELECT FROM pg_roles WHERE rolname LIKE 'safeai\_%')
        OR EXISTS (SELECT FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname NOT IN ('information_schema','public'))
        OR EXISTS (SELECT FROM pg_class WHERE relnamespace='public'::regnamespace)
    THEN RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='EXPECTED_FRESH_AUTHORITY_CLUSTER'; END IF;
END $$;

CREATE ROLE safeai_message_authority_owner NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_message_authority_ledger NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_message_authority_reader NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
REVOKE ALL ON DATABASE safeai_message_authority FROM PUBLIC;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT CONNECT ON DATABASE safeai_message_authority TO safeai_message_authority_ledger,safeai_message_authority_reader;
CREATE SCHEMA message_authority AUTHORIZATION safeai_message_authority_owner;
SET LOCAL ROLE safeai_message_authority_owner;
REVOKE ALL ON SCHEMA message_authority FROM PUBLIC;
GRANT USAGE ON SCHEMA message_authority TO safeai_message_authority_ledger,safeai_message_authority_reader;
ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

CREATE TABLE message_authority.heads (
    seq bigint PRIMARY KEY CHECK (seq>0),
    revision bigint NOT NULL CHECK (revision>0),
    snapshot text COLLATE "C" NOT NULL CHECK (snapshot~'^[0-9a-f]{64}$'),
    backend text COLLATE "C" NOT NULL CHECK (backend~'^[0-9a-f]{64}$'),
    issuer text COLLATE "C" NOT NULL CHECK (issuer~'^[0-9a-f]{64}$')
);
CREATE TABLE message_authority.installation (
    singleton boolean PRIMARY KEY CHECK (singleton),
    deployment uuid NOT NULL CHECK (deployment<>'00000000-0000-0000-0000-000000000000'),
    root_key text COLLATE "C" NOT NULL CHECK (root_key~'^302a300506032b6570032100[0-9a-f]{64}$'),
    genesis bigint NOT NULL REFERENCES message_authority.heads(seq)
);
CREATE TABLE message_authority.burns (
    commitment text COLLATE "C" PRIMARY KEY CHECK (commitment~'^[0-9a-f]{64}$'),
    at_seq bigint NOT NULL REFERENCES message_authority.heads(seq)
);
CREATE TABLE message_authority.used_refs (
    ref uuid PRIMARY KEY CHECK (ref<>'00000000-0000-0000-0000-000000000000'),
    commitment text COLLATE "C" NOT NULL REFERENCES message_authority.burns(commitment),
    ordinal smallint NOT NULL CHECK (ordinal BETWEEN 1 AND 8),
    UNIQUE (commitment,ordinal)
);
CREATE TABLE message_authority.confirmations (
    commitment text COLLATE "C" PRIMARY KEY REFERENCES message_authority.burns(commitment),
    at_seq bigint NOT NULL REFERENCES message_authority.heads(seq)
);

CREATE FUNCTION message_authority.reject_change() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='AUTHORITY_RECORDS_APPEND_ONLY';
END $$;
DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['heads','installation','burns','used_refs','confirmations'] LOOP
        EXECUTE format('CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON message_authority.%I
            FOR EACH STATEMENT EXECUTE FUNCTION message_authority.reject_change()',t);
        EXECUTE format('ALTER TABLE message_authority.%I ENABLE ALWAYS TRIGGER immutable',t);
    END LOOP;
END $$;

-- Owner-only ceremony. A second call always fails, even with a different sequence.
CREATE FUNCTION message_authority.initialize(p_deployment uuid,p_root text,p_seq bigint,p_revision bigint,
    p_snapshot text,p_backend text,p_issuer text) RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF current_user<>'safeai_message_authority_owner' OR current_setting('synchronous_commit')<>'on'
        OR EXISTS (SELECT FROM message_authority.heads)
    THEN RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='AUTHORITY_INITIALIZATION_DENIED'; END IF;
    INSERT INTO message_authority.heads VALUES(p_seq,p_revision,p_snapshot,p_backend,p_issuer);
    INSERT INTO message_authority.installation VALUES(true,p_deployment,p_root,p_seq);
END $$;

CREATE FUNCTION message_authority.check_session(p_action text) RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
DECLARE ns oid := 'message_authority'::regnamespace;
    own oid := 'safeai_message_authority_owner'::regrole;
    writer oid := 'safeai_message_authority_ledger'::regrole;
    reader oid := 'safeai_message_authority_reader'::regrole;
    actor oid := session_user::regrole;
BEGIN
    IF actor NOT IN (writer,reader) OR (actor=reader AND p_action IS DISTINCT FROM 'matches')
        OR current_user<>'safeai_message_authority_owner'
        OR current_database()<>'safeai_message_authority' OR pg_is_in_recovery()
        OR current_setting('server_version_num')::int NOT BETWEEN 160000 AND 169999
        OR current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on'
        OR current_setting('synchronous_commit')<>'on' OR current_setting('transaction_isolation')<>'read committed'
        OR (current_setting('transaction_read_only')='on') IS DISTINCT FROM (p_action IN ('reserved','matches'))
        OR (SELECT count(*) FROM pg_roles r WHERE r.oid IN (own,writer,reader) AND r.rolcanlogin=(r.oid<>own)
            AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.roleid=r.oid OR m.member=r.oid))<>3
        OR EXISTS (SELECT FROM pg_shdepend d WHERE d.refclassid='pg_authid'::regclass
            AND d.refobjid IN (writer,reader) AND d.deptype='o')
        OR has_database_privilege(actor,current_database(),'CREATE,TEMP,CONNECT WITH GRANT OPTION')
        OR has_schema_privilege(actor,'public','CREATE,USAGE')
        OR has_schema_privilege(actor,ns,'CREATE,USAGE WITH GRANT OPTION')
        OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=own)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_trigger t ON t.tgrelid=c.oid WHERE c.relnamespace=ns
            AND ((t.tgisinternal AND t.tgenabled NOT IN ('O','A')) OR (NOT t.tgisinternal AND t.tgname<>'immutable')))
        OR EXISTS (SELECT FROM pg_index i JOIN pg_class c ON c.oid=i.indrelid
            WHERE c.relnamespace=ns AND (NOT i.indisvalid OR NOT i.indisready OR NOT i.indislive))
        OR (SELECT count(*) FROM pg_class c JOIN pg_trigger t ON t.tgrelid=c.oid WHERE c.relnamespace=ns
            AND c.relname IN ('heads','installation','burns','used_refs','confirmations')
            AND c.relowner=own AND c.relkind='r' AND c.relpersistence='p'
            AND NOT (c.relrowsecurity OR c.relforcerowsecurity OR c.relispartition OR c.relhassubclass)
            AND t.tgname='immutable' AND t.tgenabled='A' AND t.tgtype=58
            AND t.tgfoid='message_authority.reject_change()'::regprocedure)<>5
        OR EXISTS (SELECT FROM pg_class c WHERE c.relnamespace=ns AND c.relkind='r' AND
            (c.relacl IS NOT NULL AND EXISTS (SELECT FROM aclexplode(c.relacl) a WHERE a.grantee<>own)
            OR EXISTS (SELECT FROM pg_attribute a WHERE a.attrelid=c.oid AND a.attacl IS NOT NULL)))
        OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL
            aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a WHERE p.pronamespace=ns
            AND (p.proowner<>own OR (a.grantee<>own AND
                (a.grantee NOT IN (writer,reader) OR a.is_grantable OR p.proname<>'transition'))))
    THEN RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_AUTHORITY_SESSION'; END IF;
END $$;

-- The only runtime entry. The witness reader may only compare a head (matches).
-- The floor is independently pinned and must already be
-- present, never inserted by a read. Only a verified witness may supply p_head.
CREATE FUNCTION message_authority.transition(p_action text,p_deployment uuid,p_root text,
    p_floor message_authority.heads,p_head message_authority.heads,p_refs uuid[],p_commitment text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE prior message_authority.heads;
BEGIN
    PERFORM message_authority.check_session(p_action);
    IF p_action IS NULL OR p_action NOT IN ('retain','reserve','reserved','confirm','matches')
        OR NOT (p_floor IS NOT NULL AND p_head IS NOT NULL)
    THEN RETURN false; END IF;
    IF p_action IN ('reserved','matches') THEN
        PERFORM FROM message_authority.installation WHERE deployment=p_deployment AND root_key=p_root;
    ELSE
        -- All writers serialize here. The next statement obtains a fresh READ COMMITTED snapshot.
        PERFORM FROM message_authority.installation WHERE deployment=p_deployment AND root_key=p_root FOR UPDATE;
    END IF;
    IF NOT FOUND OR NOT EXISTS (SELECT FROM message_authority.heads h WHERE h.seq=p_floor.seq AND h=p_floor)
    THEN RETURN false; END IF;
    SELECT * INTO STRICT prior FROM message_authority.heads ORDER BY seq DESC LIMIT 1;
    IF p_action='matches' THEN
        RETURN p_refs IS NULL AND p_commitment IS NULL AND prior=p_head;
    END IF;
    IF p_action='retain' THEN
        IF p_refs IS NOT NULL OR p_commitment IS NOT NULL THEN RETURN false; END IF;
        IF prior=p_head THEN RETURN true; END IF;
        IF p_head.seq-prior.seq<>1 OR p_head.revision-prior.revision NOT IN (0,1)
            OR (p_head.revision=prior.revision AND p_head.snapshot<>prior.snapshot)
        THEN RETURN false; END IF;
        INSERT INTO message_authority.heads SELECT (p_head).*;
        RETURN true;
    END IF;
    IF (p_action<>'reserved' AND p_head<>prior) OR p_refs IS NULL OR p_commitment IS NULL
        OR array_ndims(p_refs)<>1 OR array_lower(p_refs,1)<>1 OR cardinality(p_refs)<>8
        OR (SELECT count(DISTINCT r) FROM unnest(p_refs) r)<>8
    THEN RETURN false; END IF;
    IF p_action='reserve' THEN
        IF EXISTS (SELECT FROM message_authority.burns WHERE commitment=p_commitment)
            OR EXISTS (SELECT FROM message_authority.used_refs WHERE ref=ANY(p_refs))
        THEN RETURN false; END IF;
        INSERT INTO message_authority.burns VALUES(p_commitment,prior.seq);
        INSERT INTO message_authority.used_refs
            SELECT ref,p_commitment,ord FROM unnest(p_refs) WITH ORDINALITY AS u(ref,ord);
        RETURN true;
    END IF;
    IF NOT EXISTS (SELECT FROM message_authority.burns WHERE commitment=p_commitment)
        OR p_refs IS DISTINCT FROM (SELECT array_agg(ref ORDER BY ordinal)
            FROM message_authority.used_refs WHERE commitment=p_commitment)
    THEN RETURN false; END IF;
    IF p_action='confirm' THEN
        INSERT INTO message_authority.confirmations VALUES(p_commitment,prior.seq) ON CONFLICT DO NOTHING;
    END IF;
    RETURN true;
END $$;
GRANT EXECUTE ON FUNCTION message_authority.transition(text,uuid,text,message_authority.heads,
    message_authority.heads,uuid[],text) TO safeai_message_authority_ledger,safeai_message_authority_reader;
RESET ROLE;
