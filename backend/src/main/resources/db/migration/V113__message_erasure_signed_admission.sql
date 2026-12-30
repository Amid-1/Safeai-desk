-- V113 — signed message admission schema; no issuer or executor is enabled.
-- Never rewrite V112 or manufacture signatures for previously stored rows.
SET LOCAL lock_timeout='5s';
SET LOCAL statement_timeout='120s';
SET LOCAL search_path=pg_catalog,pg_temp;
DO $preflight113$
BEGIN
    -- A snapshot taken before the lock must not hide a transaction committed
    -- while we wait. Subsequent reads must use a fresh READ COMMITTED snapshot.
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'V113 requires READ COMMITTED';
    END IF;
    IF current_user<>'safeai_migrator' OR session_user<>current_user
       OR current_setting('server_version_num')::int / 10000 <> 16
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=current_user::regrole AND rolcanlogin
                      AND NOT (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolreplication OR rolinherit))
       OR EXISTS (SELECT FROM pg_auth_members
                  WHERE roleid=current_user::regrole OR member=current_user::regrole)
       OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='112' AND success
                     AND installed_by='safeai_migrator' AND checksum=-944589346)
       OR EXISTS (SELECT FROM public.flyway_schema_history WHERE version='113')
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace
                  AND proname IN ('apply_message_r3b','confirm_message_mask_lab','reject_message_insert_r3b'))
    THEN RAISE EXCEPTION 'V113 requires isolated migrator, reviewed V112 and sealed executor'; END IF;
END $preflight113$;

-- Prevent concurrent inserts while validating prior schema and data.
LOCK TABLE public.message_admission_r3b, public.message_journal_r3b IN ACCESS EXCLUSIVE MODE;
DO $empty113$
BEGIN
    IF EXISTS (SELECT FROM public.message_admission_r3b)
       OR EXISTS (SELECT FROM public.message_journal_r3b) THEN
        RAISE EXCEPTION 'V113 refuses existing unsigned message admission or journal rows';
    END IF;
END $empty113$;

-- Exact prior V112 catalog/ACL checks (owner, constraints, indexes, triggers).
DO $v112_acl$
DECLARE
    t regclass;
    f record;
    g record;
BEGIN
    IF current_user <> 'safeai_migrator' OR session_user <> current_user
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace
                  AND proname='apply_message_r3b') THEN
        RAISE EXCEPTION 'V112 unexpected execution path';
    END IF;
    FOREACH t IN ARRAY ARRAY['public.message_admission_r3b'::regclass,'public.message_journal_r3b'::regclass] LOOP
        IF NOT EXISTS (SELECT FROM pg_class WHERE oid=t AND relowner=current_user::regrole
                       AND relkind='r' AND relpersistence='p' AND NOT relrowsecurity
                       AND NOT relforcerowsecurity AND NOT relispartition)
           OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL
                      aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) x
                      WHERE c.oid=t AND x.grantee<>c.relowner)
           OR EXISTS (SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) x
                      WHERE a.attrelid=t AND x.grantee<>current_user::regrole)
           OR EXISTS (SELECT FROM pg_inherits WHERE inhparent=t OR inhrelid=t)
           -- Do not let unrelated tables acquire a dependency on sealed history.
           OR EXISTS (SELECT FROM pg_constraint WHERE confrelid=t AND contype='f'
                      AND conrelid NOT IN ('public.message_admission_r3b'::regclass,
                                           'public.message_journal_r3b'::regclass))
           OR EXISTS (SELECT FROM pg_rewrite WHERE ev_class=t)
           OR EXISTS (SELECT FROM pg_trigger WHERE tgrelid=t AND tgenabled<>'O')
           OR EXISTS (SELECT FROM pg_constraint WHERE conrelid=t AND (NOT convalidated OR condeferrable))
        THEN RAISE EXCEPTION 'V112 private table drift: %',t; END IF;
    END LOOP;
    -- Defense in depth: recheck the migrator on the ACL connection, not only
    -- on the separate migration preflight connection.
    IF NOT EXISTS (SELECT FROM pg_roles WHERE oid=current_user::regrole
                   AND rolcanlogin AND NOT (rolsuper OR rolbypassrls OR rolcreatedb
                                           OR rolcreaterole OR rolreplication OR rolinherit))
       OR EXISTS (SELECT FROM pg_auth_members
                  WHERE roleid=current_user::regrole OR member=current_user::regrole)
       OR (SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal AND tgrelid IN
            ('public.message_admission_r3b'::regclass,'public.message_journal_r3b'::regclass))<>3
       OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid='public.message_journal_r3b'::regclass
            AND confrelid='public.message_admission_r3b'::regclass AND contype='f'
            AND conname='journal_admission_r3b' AND confupdtype='r' AND confdeltype='r'
            AND conkey=ARRAY[1,2,3,4,5,6]::smallint[] AND confkey=ARRAY[1,2,3,5,6,7]::smallint[])
    THEN RAISE EXCEPTION 'V112 ownership or journal binding drift'; END IF;
    FOR f IN SELECT * FROM (VALUES
        ('guard_message_admission_r3b','db9e4dc3ce1947585afdd24570f112d411b6cecd4aa604839df6afa7707df20a'),
        ('reject_message_journal_change_r3b','f93536b5f755f0178d831f29e486f7980fb55d8e68254d0df4aac3b0e49aa340')
    ) v(fn,digest) LOOP
        IF (SELECT count(*) FROM pg_proc WHERE pronamespace='public'::regnamespace AND proname=f.fn)<>1
           OR NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=format('public.%I()',f.fn)::regprocedure
                AND p.proowner=current_user::regrole AND NOT p.prosecdef AND p.prorettype='trigger'::regtype
                AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
                AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
                AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=f.digest
                AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
                                WHERE x.grantee<>p.proowner))
        THEN RAISE EXCEPTION 'V112 private function drift: %',f.fn; END IF;
    END LOOP;
    FOR g IN SELECT * FROM (VALUES
        ('immutable_message_admission_r3b','message_admission_r3b','guard_message_admission_r3b',27),
        ('no_truncate_message_admission_r3b','message_admission_r3b','guard_message_admission_r3b',34),
        ('immutable_message_journal_r3b','message_journal_r3b','reject_message_journal_change_r3b',58)
    ) v(trg,rel,fn,kind) LOOP
        IF NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid=format('public.%I',g.rel)::regclass
                AND tgname=g.trg AND tgfoid=format('public.%I()',g.fn)::regprocedure
                AND tgtype=g.kind AND NOT tgisinternal AND tgqual IS NULL AND tgnargs=0 AND tgattr=''::int2vector)
        THEN RAISE EXCEPTION 'V112 trigger drift: %',g.trg; END IF;
    END LOOP;
END
$v112_acl$;


DO $shape112$
DECLARE
    actual text;
BEGIN
    WITH relations AS (
        SELECT oid, relname FROM pg_class WHERE oid IN
            ('public.message_admission_r3b'::regclass,'public.message_journal_r3b'::regclass)
    ), items AS (
        SELECT jsonb_build_array('column',r.relname,a.attnum,a.attname,format_type(a.atttypid,a.atttypmod),
            a.attnotnull,a.attidentity,a.attgenerated,a.attisdropped,co.collname,
            pg_get_expr(d.adbin,d.adrelid))::text AS item
        FROM relations r JOIN pg_attribute a ON a.attrelid=r.oid
        LEFT JOIN pg_attrdef d ON d.adrelid=r.oid AND d.adnum=a.attnum
        LEFT JOIN pg_collation co ON co.oid=a.attcollation WHERE a.attnum>0
        UNION ALL
        SELECT jsonb_build_array('constraint',r.relname,c.conname,c.contype,c.conkey,c.convalidated,
            c.condeferrable,c.condeferred,c.connoinherit,
            -- pg_dump expands NOT IN into comparisons. Reparse flattens only this exact AND tree.
            CASE WHEN r.relname='message_admission_r3b' AND c.contype='c'
                      AND c.conname='message_admission_r3b_check1'
                      AND pg_get_expr(c.conbin,c.conrelid)=$flat$(('00000000-0000-0000-0000-000000000000'::uuid <> operation_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> permit_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> tenant_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> owner_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> chat_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> message_id))$flat$
                 THEN $nested$(((((('00000000-0000-0000-0000-000000000000'::uuid <> operation_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> permit_id)) AND ('00000000-0000-0000-0000-000000000000'::uuid <> tenant_id)) AND ('00000000-0000-0000-0000-000000000000'::uuid <> owner_id)) AND ('00000000-0000-0000-0000-000000000000'::uuid <> chat_id)) AND ('00000000-0000-0000-0000-000000000000'::uuid <> message_id))$nested$
                 ELSE pg_get_expr(c.conbin,c.conrelid) END)::text
        FROM relations r JOIN pg_constraint c ON c.conrelid=r.oid
        UNION ALL
        SELECT jsonb_build_array('index',r.relname,k.relname,am.amname,i.indisunique,i.indisprimary,
            i.indisvalid,i.indisready,i.indislive,i.indimmediate,i.indnullsnotdistinct,i.indkey::text,
            i.indoption::text,i.indnkeyatts,i.indpred IS NULL,i.indexprs IS NULL,
            (SELECT array_agg(n.nspname||'.'||o.opcname ORDER BY u.pos)
             FROM unnest(i.indclass) WITH ORDINALITY u(op,pos)
             JOIN pg_opclass o ON o.oid=u.op JOIN pg_namespace n ON n.oid=o.opcnamespace))::text
        FROM relations r JOIN pg_index i ON i.indrelid=r.oid
        JOIN pg_class k ON k.oid=i.indexrelid JOIN pg_am am ON am.oid=k.relam
        UNION ALL
        SELECT jsonb_build_array('internal',r.relname,c.conname,t.tgtype,t.tgenabled,t.tgdeferrable,
            t.tginitdeferred,n.nspname,p.proname,t.tgqual IS NULL,t.tgnargs)::text
        FROM relations r JOIN pg_trigger t ON t.tgrelid=r.oid
        JOIN pg_proc p ON p.oid=t.tgfoid JOIN pg_namespace n ON n.oid=p.pronamespace
        LEFT JOIN pg_constraint c ON c.oid=t.tgconstraint WHERE t.tgisinternal
    )
    SELECT encode(sha256(convert_to(string_agg(item,E'\n' ORDER BY item COLLATE "C"),'UTF8')),'hex')
    INTO actual FROM items;
    IF actual IS DISTINCT FROM 'bdb646c4674967df7d37ed88e62baa40528c3422765a297291a3ecf587dd1691' THEN
        RAISE EXCEPTION 'V112 catalog mismatch: %',actual;
    END IF;
END
$shape112$;

-- Empty under ACCESS EXCLUSIVE; do not fabricate DEFAULT values.
-- noinspection SqlAddNotNullColumn
ALTER TABLE public.message_admission_r3b
    ADD COLUMN deployment_id uuid NOT NULL,
    ADD COLUMN request_id uuid NOT NULL UNIQUE,
    ADD COLUMN case_id uuid NOT NULL,
    ADD COLUMN reviewer_id uuid NOT NULL,
    ADD COLUMN approver_id uuid NOT NULL,
    ADD COLUMN case_version bigint NOT NULL,
    ADD COLUMN review_version bigint NOT NULL,
    ADD COLUMN reviewer_token_version bigint NOT NULL,
    ADD COLUMN approver_token_version bigint NOT NULL,
    ADD COLUMN intake_digest bytea NOT NULL,
    ADD COLUMN manifest_digest bytea NOT NULL,
    ADD COLUMN evidence_digest bytea NOT NULL,
    ADD COLUMN trust_revision bigint NOT NULL,
    ADD COLUMN trust_digest bytea NOT NULL,
    ADD COLUMN signing_key_id text NOT NULL,
    ADD COLUMN identity_nonce uuid NOT NULL UNIQUE,
    ADD COLUMN manifest_nonce uuid NOT NULL UNIQUE,
    ADD COLUMN decision_nonce uuid NOT NULL UNIQUE,
    ADD COLUMN permit_nonce uuid NOT NULL UNIQUE,
    ADD COLUMN permit_signature bytea NOT NULL,
    ADD COLUMN permit_digest bytea NOT NULL UNIQUE,
    ADD CONSTRAINT message_signed_ids_r3b CHECK (
        array_position(ARRAY[deployment_id,request_id,case_id,reviewer_id,approver_id,
            identity_nonce,manifest_nonce,decision_nonce,permit_nonce],
            '00000000-0000-0000-0000-000000000000'::uuid) IS NULL),
    ADD CONSTRAINT message_signed_actors_r3b CHECK (
        owner_id<>reviewer_id AND owner_id<>approver_id AND reviewer_id<>approver_id),
    ADD CONSTRAINT message_signed_versions_r3b CHECK (
        LEAST(case_version,review_version,reviewer_token_version,approver_token_version)>=0
        AND trust_revision>0),
    ADD CONSTRAINT message_signed_digests_r3b CHECK (
        ARRAY[octet_length(intake_digest),octet_length(manifest_digest),octet_length(evidence_digest),
              octet_length(trust_digest),octet_length(permit_digest),octet_length(permit_signature)]
        =ARRAY[32,32,32,32,32,64]),
    ADD CONSTRAINT message_signing_key_id_r3b CHECK (
        signing_key_id COLLATE "C" ~ '^[A-Za-z0-9._-]{1,64}$'),
    ADD CONSTRAINT message_proof_nonces_r3b CHECK (
        identity_nonce<>manifest_nonce AND identity_nonce<>decision_nonce AND identity_nonce<>permit_nonce
        AND manifest_nonce<>decision_nonce AND manifest_nonce<>permit_nonce AND decision_nonce<>permit_nonce),
    ADD CONSTRAINT message_signed_binding_r3b UNIQUE
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest);

-- Empty under ACCESS EXCLUSIVE; do not fabricate DEFAULT values.
-- noinspection SqlAddNotNullColumn
ALTER TABLE public.message_journal_r3b
    ADD COLUMN owner_id uuid NOT NULL,
    ADD COLUMN request_id uuid NOT NULL UNIQUE,
    ADD COLUMN permit_digest bytea NOT NULL UNIQUE,
    ADD CONSTRAINT message_journal_finite_time_r3b CHECK (isfinite(recorded_at)),
    ADD CONSTRAINT journal_signed_admission_r3b FOREIGN KEY
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
        REFERENCES public.message_admission_r3b
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
        ON UPDATE RESTRICT ON DELETE RESTRICT;

CREATE FUNCTION public.reject_message_insert_r3b() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='MESSAGE_R3B_SEALED';
END $$;
REVOKE ALL ON FUNCTION public.reject_message_insert_r3b() FROM PUBLIC,safeai_app,
    safeai_chat_erasure_worker,safeai_knowledge_erasure_worker;
CREATE TRIGGER sealed_message_admission_r3b BEFORE INSERT ON public.message_admission_r3b
FOR EACH STATEMENT EXECUTE FUNCTION public.reject_message_insert_r3b();
CREATE TRIGGER sealed_message_journal_r3b BEFORE INSERT ON public.message_journal_r3b
FOR EACH STATEMENT EXECUTE FUNCTION public.reject_message_insert_r3b();

-- Neither the presence of a signature nor a digest is authorization to execute.
COMMENT ON TABLE public.message_admission_r3b IS 'SEALED. Signed message admission schema; no issuer or runtime writer.';
COMMENT ON TABLE public.message_journal_r3b IS 'SEALED. Local masking journal; not evidence of provider or backup deletion.';
COMMENT ON COLUMN public.message_admission_r3b.operation_id IS 'Stable operation identifier.';
COMMENT ON COLUMN public.message_admission_r3b.permit_id IS 'Unique signed permit identifier.';
COMMENT ON COLUMN public.message_admission_r3b.request_id IS 'Independent request identifier, reserved once.';
COMMENT ON COLUMN public.message_admission_r3b.deployment_id IS 'Namespace bound to independently provisioned trust.';
COMMENT ON COLUMN public.message_admission_r3b.case_id IS 'Reviewed erasure case identifier.';
COMMENT ON COLUMN public.message_admission_r3b.token_version IS 'Owner token version, distinct from reviewer and approver versions.';
COMMENT ON COLUMN public.message_admission_r3b.authority_epoch IS 'Monotonic observed authority epoch.';
COMMENT ON COLUMN public.message_admission_r3b.holds_epoch IS 'Monotonic observed holds epoch.';
COMMENT ON COLUMN public.message_admission_r3b.intake_digest IS 'SHA-256 of exact canonical intake.';
COMMENT ON COLUMN public.message_admission_r3b.manifest_digest IS 'SHA-256 of exact message-specific frozen manifest.';
COMMENT ON COLUMN public.message_admission_r3b.evidence_digest IS 'SHA-256 of independent message-specific evidence.';
COMMENT ON COLUMN public.message_admission_r3b.trust_revision IS 'Externally witnessed current trust revision.';
COMMENT ON COLUMN public.message_admission_r3b.trust_digest IS 'Exact signed trust snapshot commitment.';
COMMENT ON COLUMN public.message_admission_r3b.signing_key_id IS 'Identifier of PERMIT-purpose Ed25519 verification key.';
COMMENT ON COLUMN public.message_admission_r3b.permit_signature IS 'Raw 64-byte Ed25519 signature; not independently verified by SQL.';
COMMENT ON COLUMN public.message_admission_r3b.permit_digest IS 'SHA-256 of canonical final proof frame followed by raw signature.';
COMMENT ON COLUMN public.message_journal_r3b.execution_tx IS 'Transaction ID of local result; not evidence of independent commit acknowledgement.';
COMMENT ON COLUMN public.message_journal_r3b.permit_digest IS 'Exact admission commitment bound by composite FK.';
COMMENT ON CONSTRAINT journal_signed_admission_r3b ON public.message_journal_r3b IS
    'Journal must bind the admitted request, owner, resource and signed permit digest.';
COMMENT ON TRIGGER sealed_message_admission_r3b ON public.message_admission_r3b IS
    'All INSERT statements rejected until independently reviewed issuer migration.';
COMMENT ON TRIGGER sealed_message_journal_r3b ON public.message_journal_r3b IS
    'All INSERT statements rejected until reviewed atomic executor migration.';

DO $v113_acl$
DECLARE
    t regclass;
    f record;
    g record;
BEGIN
    SET LOCAL search_path=pg_catalog,pg_temp;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'V113 ACL requires READ COMMITTED';
    END IF;
    -- SHARE conflicts with writes and schema changes. The migration itself
    -- already holds stronger ACCESS EXCLUSIVE locks until COMMIT.
    LOCK TABLE public.message_admission_r3b, public.message_journal_r3b IN SHARE MODE;
    IF current_user <> 'safeai_migrator' OR session_user <> current_user
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace
                  AND proname IN ('apply_message_r3b','confirm_message_mask_lab')) THEN
        RAISE EXCEPTION 'V113 unexpected execution path';
    END IF;
    IF EXISTS (SELECT FROM public.message_admission_r3b)
       OR EXISTS (SELECT FROM public.message_journal_r3b) THEN
        RAISE EXCEPTION 'V113 sealed tables must remain empty';
    END IF;
    FOREACH t IN ARRAY ARRAY['public.message_admission_r3b'::regclass,'public.message_journal_r3b'::regclass] LOOP
        IF NOT EXISTS (SELECT FROM pg_class WHERE oid=t AND relowner=current_user::regrole
                       AND relkind='r' AND relpersistence='p' AND NOT relrowsecurity
                       AND NOT relforcerowsecurity AND NOT relispartition)
           OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL
                      aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) x
                      WHERE c.oid=t AND x.grantee<>c.relowner)
           OR EXISTS (SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) x
                      WHERE a.attrelid=t AND x.grantee<>current_user::regrole)
           OR EXISTS (SELECT FROM pg_inherits WHERE inhparent=t OR inhrelid=t)
           -- Do not let unrelated tables acquire a dependency on sealed history.
           OR EXISTS (SELECT FROM pg_constraint WHERE confrelid=t AND contype='f'
                      AND conrelid NOT IN ('public.message_admission_r3b'::regclass,
                                           'public.message_journal_r3b'::regclass))
           OR EXISTS (SELECT FROM pg_rewrite WHERE ev_class=t)
           OR EXISTS (SELECT FROM pg_trigger WHERE tgrelid=t AND tgenabled<>'O')
           OR EXISTS (SELECT FROM pg_constraint WHERE conrelid=t AND (NOT convalidated OR condeferrable))
        THEN RAISE EXCEPTION 'V113 private table drift: %',t; END IF;
    END LOOP;
    -- Defense in depth: recheck the migrator on the ACL connection, not only
    -- on the separate migration preflight connection.
    IF NOT EXISTS (SELECT FROM pg_roles WHERE oid=current_user::regrole
                   AND rolcanlogin AND NOT (rolsuper OR rolbypassrls OR rolcreatedb
                                           OR rolcreaterole OR rolreplication OR rolinherit))
       OR EXISTS (SELECT FROM pg_auth_members
                  WHERE roleid=current_user::regrole OR member=current_user::regrole)
       OR (SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal AND tgrelid IN
            ('public.message_admission_r3b'::regclass,'public.message_journal_r3b'::regclass))<>5
       OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid='public.message_journal_r3b'::regclass
            AND confrelid='public.message_admission_r3b'::regclass AND contype='f'
            AND conname='journal_admission_r3b' AND confupdtype='r' AND confdeltype='r'
            AND conkey=ARRAY[1,2,3,4,5,6]::smallint[] AND confkey=ARRAY[1,2,3,5,6,7]::smallint[])
    THEN RAISE EXCEPTION 'V113 ownership or journal binding drift'; END IF;
    FOR f IN SELECT * FROM (VALUES
        ('guard_message_admission_r3b','db9e4dc3ce1947585afdd24570f112d411b6cecd4aa604839df6afa7707df20a'),
        ('reject_message_journal_change_r3b','f93536b5f755f0178d831f29e486f7980fb55d8e68254d0df4aac3b0e49aa340'),
        ('reject_message_insert_r3b','5ae6e86fd70e94aa8340da2777af1e3a5a36e882a968fb51610eea19c79bb573')
    ) v(fn,digest) LOOP
        IF (SELECT count(*) FROM pg_proc WHERE pronamespace='public'::regnamespace AND proname=f.fn)<>1
           OR NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=format('public.%I()',f.fn)::regprocedure
                AND p.proowner=current_user::regrole AND NOT p.prosecdef AND p.prorettype='trigger'::regtype
                AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
                AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
                AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=f.digest
                AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
                                WHERE x.grantee<>p.proowner))
        THEN RAISE EXCEPTION 'V113 private function drift: %',f.fn; END IF;
    END LOOP;
    FOR g IN SELECT * FROM (VALUES
        ('immutable_message_admission_r3b','message_admission_r3b','guard_message_admission_r3b',27),
        ('no_truncate_message_admission_r3b','message_admission_r3b','guard_message_admission_r3b',34),
        ('immutable_message_journal_r3b','message_journal_r3b','reject_message_journal_change_r3b',58),
        ('sealed_message_admission_r3b','message_admission_r3b','reject_message_insert_r3b',6),
        ('sealed_message_journal_r3b','message_journal_r3b','reject_message_insert_r3b',6)
    ) v(trg,rel,fn,kind) LOOP
        IF NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid=format('public.%I',g.rel)::regclass
                AND tgname=g.trg AND tgfoid=format('public.%I()',g.fn)::regprocedure
                AND tgtype=g.kind AND NOT tgisinternal AND tgqual IS NULL AND tgnargs=0 AND tgattr=''::int2vector)
        THEN RAISE EXCEPTION 'V113 trigger drift: %',g.trg; END IF;
    END LOOP;
END
$v113_acl$;


-- V113: compare actual catalog to a fresh, reviewed reference, not a digest
-- learned from the live database. Reference tables are empty, transaction-local.
DO $shape113$
DECLARE
    drift bigint;
BEGIN
    SET LOCAL search_path=pg_catalog,pg_temp;
    CREATE TEMP TABLE pg_temp.message_admission_r3b (
        operation_id uuid PRIMARY KEY,
        permit_id uuid NOT NULL UNIQUE,
        tenant_id uuid NOT NULL,
        owner_id uuid NOT NULL,
        chat_id uuid NOT NULL,
        message_id uuid NOT NULL,
        scope text NOT NULL CHECK (scope IN ('MESSAGE_CONTENT','AI_RESPONSE_CONTENT')),
        chat_version bigint NOT NULL CHECK (chat_version>=0),
        token_version bigint NOT NULL,
        auth_version bigint NOT NULL,
        policy_version bigint NOT NULL,
        authority_epoch bigint NOT NULL,
        holds_epoch bigint NOT NULL,
        issued_at timestamptz NOT NULL,
        expires_at timestamptz NOT NULL,
        revoked boolean NOT NULL DEFAULT false,
        CONSTRAINT message_identity_r3b UNIQUE (operation_id,permit_id,tenant_id,chat_id,message_id,scope),
        CHECK (token_version>=0 AND auth_version>=0 AND policy_version>=0 AND authority_epoch>=0 AND holds_epoch>=0),
        CHECK ('00000000-0000-0000-0000-000000000000'::uuid NOT IN
            (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id)),
        CHECK (isfinite(issued_at) AND isfinite(expires_at) AND expires_at>issued_at
            AND expires_at<=issued_at+interval '5 minutes')
    ) ON COMMIT DROP;
    CREATE TEMP TABLE pg_temp.message_journal_r3b (
        operation_id uuid PRIMARY KEY,
        permit_id uuid NOT NULL UNIQUE,
        tenant_id uuid NOT NULL,
        chat_id uuid NOT NULL,
        message_id uuid NOT NULL UNIQUE,
        scope text NOT NULL,
        execution_tx xid8 NOT NULL DEFAULT pg_current_xact_id(),
        recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
        outcome text NOT NULL DEFAULT 'LOCAL_CONTENT_MASKED' CHECK (outcome='LOCAL_CONTENT_MASKED'),
        CONSTRAINT journal_admission_r3b FOREIGN KEY (operation_id,permit_id,tenant_id,chat_id,message_id,scope)
            REFERENCES pg_temp.message_admission_r3b(operation_id,permit_id,tenant_id,chat_id,message_id,scope)
            ON UPDATE RESTRICT ON DELETE RESTRICT
    ) ON COMMIT DROP;

    -- Fresh, empty transaction-local reference; no DEFAULT values required.
    -- noinspection SqlAddNotNullColumn
    ALTER TABLE pg_temp.message_admission_r3b
        ADD COLUMN deployment_id uuid NOT NULL,
        ADD COLUMN request_id uuid NOT NULL UNIQUE,
        ADD COLUMN case_id uuid NOT NULL,
        ADD COLUMN reviewer_id uuid NOT NULL,
        ADD COLUMN approver_id uuid NOT NULL,
        ADD COLUMN case_version bigint NOT NULL,
        ADD COLUMN review_version bigint NOT NULL,
        ADD COLUMN reviewer_token_version bigint NOT NULL,
        ADD COLUMN approver_token_version bigint NOT NULL,
        ADD COLUMN intake_digest bytea NOT NULL,
        ADD COLUMN manifest_digest bytea NOT NULL,
        ADD COLUMN evidence_digest bytea NOT NULL,
        ADD COLUMN trust_revision bigint NOT NULL,
        ADD COLUMN trust_digest bytea NOT NULL,
        ADD COLUMN signing_key_id text NOT NULL,
        ADD COLUMN identity_nonce uuid NOT NULL UNIQUE,
        ADD COLUMN manifest_nonce uuid NOT NULL UNIQUE,
        ADD COLUMN decision_nonce uuid NOT NULL UNIQUE,
        ADD COLUMN permit_nonce uuid NOT NULL UNIQUE,
        ADD COLUMN permit_signature bytea NOT NULL,
        ADD COLUMN permit_digest bytea NOT NULL UNIQUE,
        ADD CONSTRAINT message_signed_ids_r3b CHECK (
            array_position(ARRAY[deployment_id,request_id,case_id,reviewer_id,approver_id,
                identity_nonce,manifest_nonce,decision_nonce,permit_nonce],
                '00000000-0000-0000-0000-000000000000'::uuid) IS NULL),
        ADD CONSTRAINT message_signed_actors_r3b CHECK (
            owner_id<>reviewer_id AND owner_id<>approver_id AND reviewer_id<>approver_id),
        ADD CONSTRAINT message_signed_versions_r3b CHECK (
            LEAST(case_version,review_version,reviewer_token_version,approver_token_version)>=0
            AND trust_revision>0),
        ADD CONSTRAINT message_signed_digests_r3b CHECK (
            ARRAY[octet_length(intake_digest),octet_length(manifest_digest),octet_length(evidence_digest),
                  octet_length(trust_digest),octet_length(permit_digest),octet_length(permit_signature)]
            =ARRAY[32,32,32,32,32,64]),
        ADD CONSTRAINT message_signing_key_id_r3b CHECK (
            signing_key_id COLLATE "C" ~ '^[A-Za-z0-9._-]{1,64}$'),
        ADD CONSTRAINT message_proof_nonces_r3b CHECK (
            identity_nonce<>manifest_nonce AND identity_nonce<>decision_nonce AND identity_nonce<>permit_nonce
            AND manifest_nonce<>decision_nonce AND manifest_nonce<>permit_nonce AND decision_nonce<>permit_nonce),
        ADD CONSTRAINT message_signed_binding_r3b UNIQUE
            (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest);

    -- Fresh, empty transaction-local reference; no DEFAULT values required.
    -- noinspection SqlAddNotNullColumn
    ALTER TABLE pg_temp.message_journal_r3b
        ADD COLUMN owner_id uuid NOT NULL,
        ADD COLUMN request_id uuid NOT NULL UNIQUE,
        ADD COLUMN permit_digest bytea NOT NULL UNIQUE,
        ADD CONSTRAINT message_journal_finite_time_r3b CHECK (isfinite(recorded_at)),
        ADD CONSTRAINT journal_signed_admission_r3b FOREIGN KEY
            (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
            REFERENCES pg_temp.message_admission_r3b
            (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
            ON UPDATE RESTRICT ON DELETE RESTRICT;

    WITH relations AS (
        SELECT oid, relname, 'p'::text AS side FROM pg_class WHERE oid IN
            ('public.message_admission_r3b'::regclass,'public.message_journal_r3b'::regclass)
        UNION ALL
        SELECT oid, relname, 'e'::text FROM pg_class WHERE oid IN
            ('pg_temp.message_admission_r3b'::regclass,'pg_temp.message_journal_r3b'::regclass)
    ), items AS (
        SELECT r.side, jsonb_build_array('column',r.relname,a.attnum,a.attname,format_type(a.atttypid,a.atttypmod),
            a.attnotnull,a.attidentity,a.attgenerated,a.attisdropped,collns.nspname,co.collname,
            a.attstorage, a.attcompression, pg_get_expr(d.adbin,d.adrelid))::text AS item
        FROM relations r JOIN pg_attribute a ON a.attrelid=r.oid
        LEFT JOIN pg_attrdef d ON d.adrelid=r.oid AND d.adnum=a.attnum
        LEFT JOIN pg_collation co ON co.oid=a.attcollation
        LEFT JOIN pg_namespace collns ON collns.oid=co.collnamespace WHERE a.attnum>0
        UNION ALL
        SELECT r.side, jsonb_build_array('constraint',r.relname,c.conname,c.contype,c.conkey,c.convalidated,
            c.condeferrable,c.condeferred,c.connoinherit,c.confkey,c.confupdtype,c.confdeltype,c.confmatchtype,
            CASE WHEN c.confrelid=0 THEN NULL
                 WHEN other.side=r.side THEN other.relname::text ELSE 'EXTERNAL_RELATION' END,
            -- pg_dump expands NOT IN into comparisons. Reparse flattens only this exact AND tree.
            CASE WHEN r.relname='message_admission_r3b' AND c.contype='c'
                      AND c.conname='message_admission_r3b_check1'
                      AND pg_get_expr(c.conbin,c.conrelid)=$flat$(('00000000-0000-0000-0000-000000000000'::uuid <> operation_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> permit_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> tenant_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> owner_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> chat_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> message_id))$flat$
                 THEN $nested$(((((('00000000-0000-0000-0000-000000000000'::uuid <> operation_id) AND ('00000000-0000-0000-0000-000000000000'::uuid <> permit_id)) AND ('00000000-0000-0000-0000-000000000000'::uuid <> tenant_id)) AND ('00000000-0000-0000-0000-000000000000'::uuid <> owner_id)) AND ('00000000-0000-0000-0000-000000000000'::uuid <> chat_id)) AND ('00000000-0000-0000-0000-000000000000'::uuid <> message_id))$nested$
                 ELSE pg_get_expr(c.conbin,c.conrelid) END)::text

        FROM relations r JOIN pg_constraint c ON c.conrelid=r.oid
        LEFT JOIN relations other ON other.oid=c.confrelid
        UNION ALL
        SELECT r.side, jsonb_build_array('external_fk',r.relname,c.conname,
            c.conkey,c.confkey)::text
        FROM relations r JOIN pg_constraint c ON c.confrelid=r.oid
        WHERE c.contype='f' AND NOT EXISTS (
            SELECT FROM relations source WHERE source.oid=c.conrelid AND source.side=r.side)
        UNION ALL
        SELECT r.side, jsonb_build_array('index',r.relname,k.relname,am.amname,i.indisunique,i.indisprimary,
            i.indisvalid,i.indisready,i.indislive,i.indimmediate,i.indnullsnotdistinct,i.indkey::text,
            i.indoption::text,i.indnkeyatts,i.indnatts,i.indpred IS NULL,i.indexprs IS NULL,
            (SELECT array_agg(n.nspname||'.'||o.opcname ORDER BY u.pos)
             FROM unnest(i.indclass) WITH ORDINALITY u(op,pos)
             JOIN pg_opclass o ON o.oid=u.op JOIN pg_namespace n ON n.oid=o.opcnamespace),
            (SELECT array_agg(collns.nspname||'.'||co.collname ORDER BY u.pos) FROM unnest(i.indcollation) WITH ORDINALITY u(coll,pos)
             LEFT JOIN pg_collation co ON co.oid=u.coll LEFT JOIN pg_namespace collns ON collns.oid=co.collnamespace))::text
        FROM relations r JOIN pg_index i ON i.indrelid=r.oid
        JOIN pg_class k ON k.oid=i.indexrelid JOIN pg_am am ON am.oid=k.relam
        UNION ALL
        SELECT r.side, jsonb_build_array('internal',r.relname,c.conname,t.tgtype,t.tgenabled,t.tgdeferrable,
            t.tginitdeferred,n.nspname,p.proname,t.tgqual IS NULL,t.tgnargs)::text
        FROM relations r JOIN pg_trigger t ON t.tgrelid=r.oid
        JOIN pg_proc p ON p.oid=t.tgfoid JOIN pg_namespace n ON n.oid=p.pronamespace
        LEFT JOIN pg_constraint c ON c.oid=t.tgconstraint WHERE t.tgisinternal
    ), differences AS (
        (SELECT item FROM items WHERE side='p' EXCEPT ALL SELECT item FROM items WHERE side='e')
        UNION ALL
        (SELECT item FROM items WHERE side='e' EXCEPT ALL SELECT item FROM items WHERE side='p')
    )
    SELECT count(*) INTO drift FROM differences;
    IF drift<>0 THEN RAISE EXCEPTION 'V113 catalog mismatch: % differences',drift; END IF;
END
$shape113$;
