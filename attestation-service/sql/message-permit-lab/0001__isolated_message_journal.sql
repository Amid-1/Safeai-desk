-- R3b.5f.2a. Separate, disposable PostgreSQL 16 journal.
-- Provision once with psql -X -v ON_ERROR_STOP=1 -1 as lab administrator.
-- NOT a Backend/Attestation V1-V8 migration. No production bootstrap.
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='60s';
DO $bootstrap$
BEGIN
    IF current_database()<>'safeai_message_permit_lab' OR current_user<>session_user
        OR current_setting('server_version_num')::int NOT BETWEEN 160000 AND 169999
        OR pg_is_in_recovery() OR current_setting('fsync')<>'on'
        OR current_setting('full_page_writes')<>'on' OR current_setting('synchronous_commit')<>'on'
        OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname=session_user AND rolsuper)
        OR EXISTS (SELECT FROM pg_roles WHERE rolname IN
            ('safeai_app','safeai_migrator','safeai_idbind_owner','safeai_message_lab_owner',
             'safeai_message_source_publisher','safeai_message_source_reader','safeai_message_reserver',
             'safeai_message_outcome_writer','safeai_message_outcome_verifier','safeai_message_journal_reader'))
        OR EXISTS (SELECT FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname NOT IN ('information_schema','public'))
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public')
    THEN RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='EXPECTED_FRESH_MESSAGE_JOURNAL_LAB'; END IF;
END $bootstrap$;
CREATE ROLE safeai_message_lab_owner NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_message_source_publisher NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_message_source_reader NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_message_reserver NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_message_outcome_writer NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_message_outcome_verifier NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
CREATE ROLE safeai_message_journal_reader NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
REVOKE ALL ON DATABASE safeai_message_permit_lab FROM PUBLIC;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT CONNECT ON DATABASE safeai_message_permit_lab TO safeai_message_source_publisher,
    safeai_message_source_reader,safeai_message_reserver,safeai_message_outcome_writer,
    safeai_message_outcome_verifier,safeai_message_journal_reader;
CREATE SCHEMA message_permit_lab AUTHORIZATION safeai_message_lab_owner;
REVOKE ALL ON SCHEMA message_permit_lab FROM PUBLIC;
SET LOCAL ROLE safeai_message_lab_owner;
ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

-- Only an independent test publisher may install or revoke an exact observation
-- commitment; not a user API, root of trust, or assertion of real business authority.
CREATE TABLE message_permit_lab.sources (
    operation_id uuid PRIMARY KEY CHECK (operation_id<>'00000000-0000-0000-0000-000000000000'),
    permit_id uuid NOT NULL UNIQUE CHECK (permit_id<>'00000000-0000-0000-0000-000000000000'),
    source_digest text COLLATE "C" NOT NULL CHECK (source_digest~'^[0-9a-f]{64}$'),
    published_at timestamptz NOT NULL,
    deadline timestamptz NOT NULL,
    UNIQUE (operation_id,permit_id,source_digest),
    CHECK (operation_id<>permit_id AND isfinite(published_at) AND isfinite(deadline)
        AND published_at<deadline AND deadline<=published_at+interval '5 minutes')
);
CREATE TABLE message_permit_lab.revocations (
    operation_id uuid PRIMARY KEY REFERENCES message_permit_lab.sources(operation_id),
    revoked_at timestamptz NOT NULL CHECK (isfinite(revoked_at))
);
CREATE TABLE message_permit_lab.starts (
    permit_id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    source_digest text COLLATE "C" NOT NULL CHECK (source_digest~'^[0-9a-f]{64}$'),
    frame_digest text COLLATE "C" NOT NULL CHECK (frame_digest~'^[0-9a-f]{64}$'),
    refs uuid[] NOT NULL,
    reserved_at timestamptz NOT NULL,
    deadline timestamptz NOT NULL,
    FOREIGN KEY (operation_id,permit_id,source_digest)
        REFERENCES message_permit_lab.sources(operation_id,permit_id,source_digest),
    UNIQUE (permit_id,frame_digest),
    CHECK (array_ndims(refs)=1 AND array_lower(refs,1)=1 AND cardinality(refs)=7
        AND array_position(refs,NULL::uuid) IS NULL
        AND array_position(refs,'00000000-0000-0000-0000-000000000000'::uuid) IS NULL
        AND refs[1]=permit_id AND refs[2]=operation_id),
    CHECK (isfinite(reserved_at) AND isfinite(deadline) AND reserved_at<deadline
        AND deadline<=reserved_at+interval '15 seconds')
);
CREATE TABLE message_permit_lab.used_refs (
    ref uuid PRIMARY KEY,
    permit_id uuid NOT NULL REFERENCES message_permit_lab.starts(permit_id),
    CHECK (ref<>'00000000-0000-0000-0000-000000000000')
);
CREATE TABLE message_permit_lab.outcomes (
    permit_id uuid PRIMARY KEY,
    frame_digest text COLLATE "C" NOT NULL,
    outcome text COLLATE "C" NOT NULL CHECK (outcome IN ('VERIFIED','DENIED','UNKNOWN')),
    commitment text COLLATE "C",
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    FOREIGN KEY (permit_id,frame_digest) REFERENCES message_permit_lab.starts(permit_id,frame_digest),
    CHECK ((outcome='VERIFIED' AND commitment IS NOT NULL AND commitment~'^[0-9a-f]{64}$')
        OR (outcome IN ('DENIED','UNKNOWN') AND commitment IS NULL))
);
CREATE FUNCTION message_permit_lab.reject_change()
RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='MESSAGE_JOURNAL_APPEND_ONLY';
END $$;
DO $triggers$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['sources','revocations','starts','used_refs','outcomes'] LOOP
        EXECUTE format('CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON message_permit_lab.%I
            FOR EACH STATEMENT EXECUTE FUNCTION message_permit_lab.reject_change()',t);
        EXECUTE format('ALTER TABLE message_permit_lab.%I ENABLE ALWAYS TRIGGER immutable',t);
    END LOOP;
END $triggers$;

-- Roles have no raw access; expected function grants are checked at each entry.
CREATE FUNCTION message_permit_lab.assert_actor(p_actor name,p_read boolean)
RETURNS void LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
DECLARE ns oid := 'message_permit_lab'::regnamespace;
    own oid := 'safeai_message_lab_owner'::regrole;
BEGIN
    IF session_user IS DISTINCT FROM p_actor
        OR current_user<>'safeai_message_lab_owner' OR current_database()<>'safeai_message_permit_lab'
        OR pg_is_in_recovery() OR current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on'
        OR current_setting('synchronous_commit')<>'on' OR current_setting('transaction_isolation')<>'read committed'
        OR (current_setting('transaction_read_only')='on') IS DISTINCT FROM p_read
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname=session_user AND r.rolcanlogin
            AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.roleid=r.oid OR m.member=r.oid))
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.oid=own
            AND NOT (r.rolcanlogin OR r.rolsuper OR r.rolinherit OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.roleid=r.oid OR m.member=r.oid))
        OR (SELECT count(*) FROM pg_roles r WHERE r.rolname IN
            ('safeai_message_source_publisher','safeai_message_source_reader','safeai_message_reserver',
             'safeai_message_outcome_writer','safeai_message_outcome_verifier','safeai_message_journal_reader')
            AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.roleid=r.oid OR m.member=r.oid))<>6
        OR EXISTS (SELECT FROM pg_database d CROSS JOIN LATERAL
            aclexplode(coalesce(d.datacl,acldefault('d',d.datdba))) x
            WHERE d.datname=current_database() AND (x.grantor<>d.datdba OR (x.grantee<>d.datdba AND
                (x.privilege_type<>'CONNECT' OR x.is_grantable OR x.grantee NOT IN
                    ('safeai_message_source_publisher'::regrole,'safeai_message_source_reader'::regrole,
                     'safeai_message_reserver'::regrole,'safeai_message_outcome_writer'::regrole,
                     'safeai_message_outcome_verifier'::regrole,'safeai_message_journal_reader'::regrole)))))
        OR has_database_privilege(session_user,current_database(),'CREATE,TEMP')
        OR has_schema_privilege(session_user,'public','CREATE')
        OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=own)
        OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL
            aclexplode(coalesce(n.nspacl,acldefault('n',n.nspowner))) x
            WHERE n.oid=ns AND (x.grantor<>own OR (x.grantee<>own AND
                (x.privilege_type<>'USAGE' OR x.is_grantable OR x.grantee NOT IN
                    ('safeai_message_source_publisher'::regrole,'safeai_message_source_reader'::regrole,
                     'safeai_message_reserver'::regrole,'safeai_message_outcome_writer'::regrole,
                     'safeai_message_outcome_verifier'::regrole,'safeai_message_journal_reader'::regrole)))))
        OR (SELECT count(*) FROM pg_class WHERE relnamespace=ns AND relkind='r')<>5
        OR EXISTS (SELECT FROM pg_class c WHERE c.relnamespace=ns AND
            (c.relkind NOT IN ('r','i') OR c.relowner<>own OR c.relpersistence<>'p'
             OR c.relrowsecurity OR c.relforcerowsecurity OR c.relispartition))
        OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL
            aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) x
            WHERE c.relnamespace=ns AND c.relkind='r' AND (x.grantee<>own OR x.grantor<>own))
        OR EXISTS (SELECT FROM pg_attribute a JOIN pg_class c ON c.oid=a.attrelid
            WHERE c.relnamespace=ns AND a.attacl IS NOT NULL)
        OR EXISTS (SELECT FROM pg_inherits i JOIN pg_class c ON c.oid=i.inhrelid OR c.oid=i.inhparent WHERE c.relnamespace=ns)
        OR EXISTS (SELECT FROM pg_rewrite w JOIN pg_class c ON c.oid=w.ev_class WHERE c.relnamespace=ns)
        OR EXISTS (SELECT FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid
            WHERE c.relnamespace=ns AND (NOT k.convalidated OR k.condeferrable))
        OR EXISTS (SELECT FROM (VALUES ('sources',7),('revocations',3),('starts',8),('used_refs',3),('outcomes',5)) v(rel,n)
            WHERE (SELECT count(*) FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid
                WHERE c.relnamespace=ns AND c.relname=v.rel)<>v.n)
        OR (SELECT count(*) FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid
            JOIN pg_class target ON target.oid=k.confrelid WHERE c.relnamespace=ns AND target.relnamespace=ns
                AND k.contype='f' AND k.confupdtype='a' AND k.confdeltype='a' AND k.confmatchtype='s'
                AND (c.relname,target.relname) IN (('revocations','sources'),('starts','sources'),
                    ('used_refs','starts'),('outcomes','starts')))<>4
        OR EXISTS (SELECT FROM pg_index i JOIN pg_class c ON c.oid=i.indrelid
            WHERE c.relnamespace=ns AND (NOT i.indisvalid OR NOT i.indisready OR NOT i.indislive))
        OR (SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid
            WHERE c.relnamespace=ns AND NOT t.tgisinternal AND t.tgname='immutable'
            AND t.tgenabled='A' AND t.tgtype=58 AND t.tgqual IS NULL AND t.tgnargs=0
            AND t.tgfoid='message_permit_lab.reject_change()'::regprocedure)<>5
        OR EXISTS (SELECT FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid
            WHERE c.relnamespace=ns AND
            ((t.tgisinternal AND t.tgenabled NOT IN ('O','A')) OR (NOT t.tgisinternal AND t.tgname<>'immutable')))
        OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL
            aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
            WHERE p.pronamespace=ns AND (p.proowner<>own OR a.grantor<>own
                OR (a.grantee<>own AND (a.is_grantable OR a.privilege_type<>'EXECUTE'
                    OR NOT CASE p.proname
                        WHEN 'publish_source' THEN a.grantee='safeai_message_source_publisher'::regrole
                        WHEN 'revoke_source' THEN a.grantee='safeai_message_source_publisher'::regrole
                        WHEN 'check_source' THEN a.grantee='safeai_message_source_reader'::regrole
                        WHEN 'reserve_start' THEN a.grantee='safeai_message_reserver'::regrole
                        WHEN 'finish_start' THEN a.grantee IN ('safeai_message_outcome_writer'::regrole,'safeai_message_outcome_verifier'::regrole)
                        WHEN 'confirm_start' THEN a.grantee='safeai_message_journal_reader'::regrole
                        WHEN 'confirm_outcome' THEN a.grantee='safeai_message_journal_reader'::regrole
                        ELSE false END))))
    THEN RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_MESSAGE_JOURNAL_BOUNDARY'; END IF;
END $$;

CREATE FUNCTION message_permit_lab.publish_source(p_operation uuid,p_permit uuid,p_digest text,p_deadline timestamptz)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz := clock_timestamp();
BEGIN
    PERFORM message_permit_lab.assert_actor('safeai_message_source_publisher',false);
    INSERT INTO message_permit_lab.sources VALUES(p_operation,p_permit,p_digest,t,p_deadline);
    RETURN true;
END $$;
CREATE FUNCTION message_permit_lab.revoke_source(p_operation uuid)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
BEGIN
    PERFORM message_permit_lab.assert_actor('safeai_message_source_publisher',false);
    PERFORM FROM message_permit_lab.sources WHERE operation_id=p_operation FOR UPDATE;
    IF NOT FOUND THEN RETURN false; END IF;
    INSERT INTO message_permit_lab.revocations VALUES(p_operation,clock_timestamp()) ON CONFLICT DO NOTHING;
    RETURN FOUND;
END $$;
CREATE FUNCTION message_permit_lab.check_source(p_operation uuid,p_permit uuid,p_digest text,p_deadline timestamptz)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz := clock_timestamp();
BEGIN
    PERFORM message_permit_lab.assert_actor('safeai_message_source_reader',true);
    RETURN EXISTS (SELECT FROM message_permit_lab.sources s
        WHERE s.operation_id=p_operation AND s.permit_id=p_permit AND s.source_digest=p_digest
          AND s.deadline=p_deadline AND s.published_at<=t AND t<s.deadline
          AND clock_timestamp()>=t AND clock_timestamp()<s.deadline
          AND NOT EXISTS (SELECT FROM message_permit_lab.revocations r WHERE r.operation_id=s.operation_id));
END $$;

CREATE FUNCTION message_permit_lab.reserve_start(p_refs uuid[],p_frame text,p_source text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE s message_permit_lab.sources%ROWTYPE; t timestamptz; admitted_deadline timestamptz;
BEGIN
    PERFORM message_permit_lab.assert_actor('safeai_message_reserver',false);
    IF p_refs IS NULL OR array_ndims(p_refs) IS DISTINCT FROM 1 OR array_lower(p_refs,1) IS DISTINCT FROM 1
        OR cardinality(p_refs)<>7 OR array_position(p_refs,NULL::uuid) IS NOT NULL
        OR array_position(p_refs,'00000000-0000-0000-0000-000000000000'::uuid) IS NOT NULL
        OR (SELECT count(DISTINCT u.ref) FROM unnest(p_refs) AS u(ref))<>7
        OR p_frame IS NULL OR p_frame COLLATE "C" !~ '^[0-9a-f]{64}$'
        OR p_source IS NULL OR p_source COLLATE "C" !~ '^[0-9a-f]{64}$'
    THEN RETURN false; END IF;
    SELECT * INTO s FROM message_permit_lab.sources
        WHERE operation_id=p_refs[2] AND permit_id=p_refs[1] AND source_digest=p_source FOR UPDATE;
    IF NOT FOUND THEN RETURN false; END IF;
    t:=clock_timestamp();
    admitted_deadline:=least(s.deadline,t+interval '15 seconds');
    IF t<s.published_at OR t>=admitted_deadline OR EXISTS
        (SELECT FROM message_permit_lab.revocations WHERE operation_id=s.operation_id)
    THEN RETURN false; END IF;
    BEGIN
        INSERT INTO message_permit_lab.starts VALUES(p_refs[1],p_refs[2],p_source,p_frame,p_refs,t,admitted_deadline);
        -- Global per-domain uniqueness covers every purpose. Stable order avoids cross-reservation lock cycles.
        INSERT INTO message_permit_lab.used_refs SELECT u.ref,p_refs[1] FROM unnest(p_refs) AS u(ref) ORDER BY u.ref;
    EXCEPTION WHEN unique_violation THEN
        RETURN false; -- both inserts rolled back by subtransaction
    END;
    RETURN clock_timestamp()>=t AND clock_timestamp()<admitted_deadline;
END $$;

CREATE FUNCTION message_permit_lab.confirm_start(p_refs uuid[],p_frame text,p_source text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz := clock_timestamp();
BEGIN
    PERFORM message_permit_lab.assert_actor('safeai_message_journal_reader',true);
    RETURN EXISTS (SELECT FROM message_permit_lab.starts a
        WHERE a.permit_id=p_refs[1] AND a.refs=p_refs AND a.frame_digest=p_frame AND a.source_digest=p_source
            AND a.reserved_at<=t AND t<a.deadline AND clock_timestamp()>=t AND clock_timestamp()<a.deadline
            AND (SELECT array_agg(u.ref ORDER BY u.ref) FROM message_permit_lab.used_refs u WHERE u.permit_id=a.permit_id)
                =(SELECT array_agg(u.ref ORDER BY u.ref) FROM unnest(p_refs) AS u(ref))
            AND NOT EXISTS (SELECT FROM message_permit_lab.outcomes o WHERE o.permit_id=a.permit_id)
            AND NOT EXISTS (SELECT FROM message_permit_lab.revocations r WHERE r.operation_id=a.operation_id));
END $$;

CREATE FUNCTION message_permit_lab.finish_start(p_permit uuid,p_frame text,p_outcome text,p_commitment text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE a message_permit_lab.starts%ROWTYPE; t timestamptz;
BEGIN
    IF p_outcome='VERIFIED' THEN
        PERFORM message_permit_lab.assert_actor('safeai_message_outcome_verifier',false);
        IF p_commitment IS NULL OR p_commitment COLLATE "C" !~ '^[0-9a-f]{64}$' THEN RETURN false; END IF;
    ELSIF p_outcome IN ('DENIED','UNKNOWN') THEN
        PERFORM message_permit_lab.assert_actor('safeai_message_outcome_writer',false);
        IF p_commitment IS NOT NULL THEN RETURN false; END IF;
    ELSE RETURN false; END IF;
    SELECT * INTO a FROM message_permit_lab.starts WHERE permit_id=p_permit AND frame_digest=p_frame;
    IF NOT FOUND THEN RETURN false; END IF;
    -- Serialize with source revocation and concurrent terminal attempts.
    PERFORM FROM message_permit_lab.sources WHERE operation_id=a.operation_id FOR UPDATE;
    IF NOT FOUND THEN RETURN false; END IF;
    t:=clock_timestamp();
    IF t<a.reserved_at OR (p_outcome='VERIFIED' AND (t>=a.deadline OR EXISTS
        (SELECT FROM message_permit_lab.revocations r WHERE r.operation_id=a.operation_id)))
    THEN RETURN false; END IF;
    INSERT INTO message_permit_lab.outcomes VALUES(p_permit,p_frame,p_outcome,p_commitment,t)
        ON CONFLICT (permit_id) DO NOTHING;
    RETURN FOUND;
END $$;
CREATE FUNCTION message_permit_lab.confirm_outcome(p_permit uuid,p_frame text,p_outcome text,p_commitment text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz := clock_timestamp();
BEGIN
    PERFORM message_permit_lab.assert_actor('safeai_message_journal_reader',true);
    RETURN EXISTS (SELECT FROM message_permit_lab.starts a JOIN message_permit_lab.outcomes o USING(permit_id,frame_digest)
        WHERE a.permit_id=p_permit AND a.frame_digest=p_frame AND o.outcome=p_outcome
          AND o.commitment IS NOT DISTINCT FROM p_commitment AND a.reserved_at<=o.recorded_at AND o.recorded_at<=t
          AND (p_outcome<>'VERIFIED' OR (t<a.deadline AND clock_timestamp()>=t AND clock_timestamp()<a.deadline
               AND NOT EXISTS (SELECT FROM message_permit_lab.revocations r WHERE r.operation_id=a.operation_id))));
END $$;

REVOKE ALL ON ALL TABLES IN SCHEMA message_permit_lab FROM PUBLIC;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA message_permit_lab FROM PUBLIC;
GRANT USAGE ON SCHEMA message_permit_lab TO safeai_message_source_publisher,safeai_message_source_reader,
    safeai_message_reserver,safeai_message_outcome_writer,safeai_message_outcome_verifier,safeai_message_journal_reader;
GRANT EXECUTE ON FUNCTION message_permit_lab.publish_source(uuid,uuid,text,timestamptz),
    message_permit_lab.revoke_source(uuid) TO safeai_message_source_publisher;
GRANT EXECUTE ON FUNCTION message_permit_lab.check_source(uuid,uuid,text,timestamptz) TO safeai_message_source_reader;
GRANT EXECUTE ON FUNCTION message_permit_lab.reserve_start(uuid[],text,text) TO safeai_message_reserver;
GRANT EXECUTE ON FUNCTION message_permit_lab.finish_start(uuid,text,text,text)
    TO safeai_message_outcome_writer,safeai_message_outcome_verifier;
GRANT EXECUTE ON FUNCTION message_permit_lab.confirm_start(uuid[],text,text),message_permit_lab.confirm_outcome(uuid,text,text,text)
    TO safeai_message_journal_reader;
COMMENT ON TABLE message_permit_lab.outcomes IS 'LAB verification observation only; not admission, authorization, or evidence of deletion.';
RESET ROLE;
