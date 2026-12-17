-- SafeAI-Desk/attestation-service/src/main/resources/db/migration/V7__signing_confirmation_hardening.sql
-- Purpose: Additive V5 journal hardening: bounded reservation, primary-only observations,
-- exact key semantics, internal FK enforcement, function settings and post-read deadline confirmation.
-- V1-V6 remain immutable. No history rewrite, new grants, signature, or PERMIT.
-- Requires a quiescent dedicated PG16 lab and reviewed V6; no production wiring.
-- Existing privileged owner/administrator and future source drift remain outside this guarantee.

-- PostgreSQL may reorder AND/OR predicates; CASE guards kind-specific ACL functions.
-- Index OIDs must never be passed to sequence or column privilege checks.
DO $guard$
BEGIN
    IF current_database() <> 'safeai_attestation_lab'
        OR current_setting('server_version_num')::integer NOT BETWEEN 160000 AND 169999
        OR pg_is_in_recovery()
        OR current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on'
        OR current_user <> 'safeai_attestation_migrator' OR session_user <> current_user
        OR EXISTS (SELECT FROM pg_roles WHERE rolname IN ('safeai_app','safeai_migrator'))
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname=session_user
            AND r.rolcanlogin AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole
                OR r.rolreplication OR r.rolbypassrls))
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname='safeai_idbind_owner'
            AND NOT (r.rolcanlogin OR r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole
                OR r.rolreplication OR r.rolbypassrls))
        OR NOT EXISTS (SELECT FROM pg_auth_members m JOIN pg_roles a ON a.oid=m.roleid
            JOIN pg_roles b ON b.oid=m.member WHERE a.rolname='safeai_idbind_owner' AND b.rolname=session_user
            AND m.set_option AND NOT m.inherit_option AND NOT m.admin_option)
        OR (SELECT count(*) FROM pg_auth_members m
            JOIN pg_roles a ON a.oid=m.roleid JOIN pg_roles b ON b.oid=m.member
            WHERE a.rolname IN ('safeai_attestation_migrator','safeai_idbind_owner')
               OR b.rolname IN ('safeai_attestation_migrator','safeai_idbind_owner'))<>1
        OR has_database_privilege(session_user,current_database(),'CREATE,TEMP')
        OR has_schema_privilege(session_user,'public','CREATE')
        OR (SELECT count(*) FROM pg_roles r WHERE r.rolname IN ('safeai_permit_reserver','safeai_permit_outcome_writer','safeai_permit_outcome_verifier','safeai_permit_reconciler')
            AND NOT (r.rolcanlogin OR r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid)
            AND has_database_privilege(r.rolname,current_database(),'CONNECT')
            AND NOT has_database_privilege(r.rolname,current_database(),'CREATE,TEMP')
            AND NOT has_schema_privilege(r.rolname,'public','CREATE')
            AND NOT has_schema_privilege(r.rolname,'permit_issuance_lab','CREATE'))<>4
        OR EXISTS (SELECT FROM pg_stat_activity WHERE usename IN
            ('safeai_permit_reserver','safeai_permit_outcome_writer','safeai_permit_outcome_verifier','safeai_permit_reconciler'))
        OR NOT EXISTS (SELECT FROM pg_namespace n JOIN pg_roles r ON r.oid=n.nspowner
            WHERE n.nspname='permit_issuance_lab' AND r.rolname='safeai_idbind_owner')
        OR NOT EXISTS (SELECT FROM pg_namespace n JOIN pg_roles r ON r.oid=n.nspowner
            WHERE n.nspname='attestation_history' AND r.rolname='safeai_attestation_migrator')
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_ATTESTATION_MIGRATION_TARGET';
    END IF;
END;
$guard$;
SET LOCAL ROLE safeai_idbind_owner;
DO $owner$
BEGIN
    IF current_user <> 'safeai_idbind_owner' OR session_user <> 'safeai_attestation_migrator' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='EXPECTED_TRANSACTIONAL_OWNER_ROLE';
    END IF;
    IF to_regclass('permit_issuance_lab.signing_starts') IS NULL
        OR to_regclass('permit_issuance_lab.signing_outcomes') IS NULL
        OR to_regprocedure('persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid)') IS NULL THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNEXPECTED_MIGRATION_SCHEMA_STATE';
    END IF;
    -- Refuse existing V5 catalog drift before changing function definitions.
    PERFORM permit_issuance_lab.assert_signing_acl();
END;
$owner$;

CREATE OR REPLACE FUNCTION permit_issuance_lab.assert_signing_acl()
RETURNS void LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
DECLARE owner_oid oid := 'safeai_idbind_owner'::regrole;
    schema_oid oid := 'permit_issuance_lab'::regnamespace;
BEGIN
    IF current_database()<>'safeai_attestation_lab' OR pg_is_in_recovery()
        OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL
            aclexplode(CASE WHEN n.nspacl IS NULL THEN acldefault('n',n.nspowner)
                WHEN cardinality(n.nspacl)>0 THEN n.nspacl ELSE NULL::aclitem[] END) x
        WHERE n.oid=schema_oid AND (n.nspowner<>owner_oid OR x.grantor<>owner_oid
            OR (x.grantee<>owner_oid AND (x.is_grantable OR x.privilege_type<>'USAGE'
                OR x.grantee NOT IN ('safeai_permit_reserver'::regrole,'safeai_permit_outcome_writer'::regrole,
                    'safeai_permit_outcome_verifier'::regrole,'safeai_permit_reconciler'::regrole)))))
        OR EXISTS (SELECT FROM pg_namespace n WHERE n.oid=schema_oid AND n.nspowner<>owner_oid)
        OR (SELECT count(*) FROM pg_class c WHERE c.relnamespace=schema_oid AND c.relkind='r')<>4
        OR EXISTS (SELECT FROM pg_class c WHERE c.relnamespace=schema_oid AND c.relkind NOT IN ('r','i'))
        OR (SELECT count(*) FROM pg_class c WHERE c.relnamespace=schema_oid AND c.relkind='r'
            AND c.relname IN ('reservations','used_refs','signing_starts','signing_outcomes')
            AND c.relowner=owner_oid AND c.relpersistence='p')<>4
        OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL
            aclexplode(CASE WHEN c.relacl IS NULL THEN acldefault('r',c.relowner)
                WHEN cardinality(c.relacl)>0 THEN c.relacl ELSE NULL::aclitem[] END) x
            WHERE c.relnamespace=schema_oid AND c.relkind='r'
                AND (c.relowner<>owner_oid OR x.grantee<>owner_oid OR x.grantor<>owner_oid))
        OR EXISTS (SELECT FROM pg_attribute a JOIN pg_class c ON c.oid=a.attrelid
            WHERE c.relnamespace=schema_oid AND cardinality(a.attacl)>0)
        OR EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(CASE WHEN cardinality(d.defaclacl)>0 THEN d.defaclacl ELSE NULL::aclitem[] END) x
            WHERE d.defaclrole=owner_oid AND d.defaclnamespace IN (0,schema_oid) AND x.grantee<>owner_oid)
        OR (SELECT count(*) FROM pg_roles r WHERE r.rolname IN ('safeai_permit_reserver',
                'safeai_permit_outcome_writer','safeai_permit_outcome_verifier','safeai_permit_reconciler')
            AND NOT (r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid)
            AND has_database_privilege(r.oid,current_database(),'CONNECT')
            AND has_schema_privilege(r.oid,schema_oid,'USAGE') AND NOT has_schema_privilege(r.oid,schema_oid,'CREATE')
            AND NOT has_database_privilege(r.oid,current_database(),'CREATE,TEMP'))<>4
        OR EXISTS (SELECT FROM pg_roles r CROSS JOIN pg_namespace n
            WHERE r.rolname IN ('safeai_permit_reserver','safeai_permit_outcome_writer',
                'safeai_permit_outcome_verifier','safeai_permit_reconciler')
            AND n.nspname !~ '^pg_' AND n.nspname NOT IN ('information_schema','permit_issuance_lab')
            AND has_schema_privilege(r.oid,n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_roles r CROSS JOIN pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE r.rolname IN ('safeai_permit_reserver','safeai_permit_outcome_writer',
                'safeai_permit_outcome_verifier','safeai_permit_reconciler')
            AND n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                (has_table_privilege(r.oid,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
             OR has_any_column_privilege(r.oid,c.oid,'SELECT,INSERT,UPDATE,REFERENCES'))
                ELSE false END)
        OR EXISTS (SELECT FROM pg_roles r CROSS JOIN pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE r.rolname IN ('safeai_permit_reserver','safeai_permit_outcome_writer',
                'safeai_permit_outcome_verifier','safeai_permit_reconciler')
            AND n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind='S' THEN has_sequence_privilege(r.oid,c.oid,'USAGE,SELECT,UPDATE')
                ELSE false END)
        OR EXISTS (SELECT FROM pg_roles r CROSS JOIN pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE r.rolname IN ('safeai_permit_reserver','safeai_permit_outcome_writer',
                'safeai_permit_outcome_verifier','safeai_permit_reconciler')
            AND n.nspname !~ '^pg_' AND n.nspname NOT IN ('information_schema','permit_issuance_lab')
            AND has_function_privilege(r.oid,p.oid,'EXECUTE'))
        OR (SELECT count(*) FROM pg_proc p WHERE p.oid IN (
            'identity_binding.assert_actor(name[])'::regprocedure,
            'identity_binding.require_durable_write()'::regprocedure,
            'identity_binding.reject_mutation()'::regprocedure)
            AND p.proowner=owner_oid AND NOT p.prosecdef
            AND EXISTS (SELECT FROM unnest(p.proconfig) cfg WHERE replace(cfg,' ','')='search_path=pg_catalog,pg_temp'))<>3
        OR (SELECT count(*) FROM pg_proc p WHERE p.pronamespace=schema_oid)<>8
        OR EXISTS (SELECT FROM (VALUES
            ('safeai_permit_reserver','permit_issuance_lab.reserve(uuid,text,uuid[],timestamptz)'),
            ('safeai_permit_outcome_writer','permit_issuance_lab.begin_signing(uuid,text,uuid,text)'),
            ('safeai_permit_outcome_writer','permit_issuance_lab.confirm_signing_start(uuid,text,uuid,text)'),
            ('safeai_permit_outcome_writer','permit_issuance_lab.finish_signing(uuid,text,uuid,text,text,text)'),
            ('safeai_permit_outcome_verifier','permit_issuance_lab.finish_signing(uuid,text,uuid,text,text,text)'),
            ('safeai_permit_outcome_verifier','permit_issuance_lab.confirm_verified_outcome(uuid,text,uuid,text,text)'),
            ('safeai_permit_reconciler','permit_issuance_lab.reconcile_signing(uuid)'),
            ('safeai_permit_reconciler','permit_issuance_lab.find_expired_signing_attempts(integer)')) expected(role_name,signature)
            WHERE to_regprocedure(expected.signature) IS NULL
                OR NOT COALESCE(has_function_privilege(expected.role_name::name,to_regprocedure(expected.signature)::oid,'EXECUTE'),false))
        OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL
            aclexplode(CASE WHEN p.proacl IS NULL THEN acldefault('f',p.proowner)
                WHEN cardinality(p.proacl)>0 THEN p.proacl ELSE NULL::aclitem[] END) x
            WHERE p.pronamespace=schema_oid AND (p.proowner<>owner_oid OR x.grantor<>owner_oid
                OR (x.grantee<>owner_oid AND (x.is_grantable OR x.privilege_type<>'EXECUTE' OR NOT (
                    (p.proname='reserve' AND x.grantee='safeai_permit_reserver'::regrole)
                    OR (p.proname IN ('begin_signing','confirm_signing_start') AND x.grantee='safeai_permit_outcome_writer'::regrole)
                    OR (p.proname='finish_signing' AND x.grantee IN ('safeai_permit_outcome_writer'::regrole,'safeai_permit_outcome_verifier'::regrole))
                    OR (p.proname='confirm_verified_outcome' AND x.grantee='safeai_permit_outcome_verifier'::regrole)
                    OR (p.proname IN ('reconcile_signing','find_expired_signing_attempts') AND x.grantee='safeai_permit_reconciler'::regrole)
                )))))
        OR EXISTS (SELECT FROM pg_proc p WHERE p.pronamespace=schema_oid
            AND (p.proowner<>owner_oid OR p.prokind<>'f' OR p.provolatile<>'v'
                OR p.prosecdef IS DISTINCT FROM (p.proname<>'assert_signing_acl')
                OR cardinality(p.proconfig) IS DISTINCT FROM CASE WHEN p.proname='assert_signing_acl' THEN 1 ELSE 2 END
                OR NOT EXISTS (SELECT FROM unnest(p.proconfig) cfg WHERE replace(cfg,' ','')='search_path=pg_catalog,pg_temp')
                OR (p.proname<>'assert_signing_acl' AND NOT EXISTS
                    (SELECT FROM unnest(p.proconfig) cfg WHERE cfg='lock_timeout=2s'))))
        -- A familiar constraint name is not proof of its semantics. Check all
        -- V3/V5 primary, unique and foreign keys, including their ordered columns,
        -- referenced relation/columns, immediate enforcement and backing index.
        OR EXISTS (SELECT FROM (VALUES
            ('reservations','reservations_pkey','p',ARRAY['permit_id'],NULL::text,ARRAY[]::text[]),
            ('reservations','reservations_digest_key','u',ARRAY['digest'],NULL,ARRAY[]::text[]),
            ('reservations','reservations_permit_digest_uq','u',ARRAY['permit_id','digest'],NULL,ARRAY[]::text[]),
            ('used_refs','used_refs_pkey','p',ARRAY['ref'],NULL,ARRAY[]::text[]),
            ('used_refs','used_refs_permit_ref_uq','u',ARRAY['permit_id','ref'],NULL,ARRAY[]::text[]),
            ('used_refs','used_refs_permit_id_fkey','f',ARRAY['permit_id'],'reservations',ARRAY['permit_id']),
            ('signing_starts','signing_starts_pkey','p',ARRAY['permit_id'],NULL,ARRAY[]::text[]),
            ('signing_starts','signing_starts_request_nonce_key','u',ARRAY['request_nonce'],NULL,ARRAY[]::text[]),
            ('signing_starts','signing_start_request_uq','u',ARRAY['permit_id','request_digest'],NULL,ARRAY[]::text[]),
            ('signing_starts','signing_starts_permit_id_fkey','f',ARRAY['permit_id'],'reservations',ARRAY['permit_id']),
            ('signing_starts','signing_starts_request_nonce_fkey','f',ARRAY['request_nonce'],'used_refs',ARRAY['ref']),
            ('signing_starts','signing_start_reservation_binding_fk','f',ARRAY['permit_id','reservation_digest'],'reservations',ARRAY['permit_id','digest']),
            ('signing_starts','signing_start_nonce_binding_fk','f',ARRAY['permit_id','request_nonce'],'used_refs',ARRAY['permit_id','ref']),
            ('signing_outcomes','signing_outcomes_pkey','p',ARRAY['permit_id'],NULL,ARRAY[]::text[]),
            ('signing_outcomes','signing_outcomes_permit_id_fkey','f',ARRAY['permit_id'],'reservations',ARRAY['permit_id']),
            ('signing_outcomes','signing_outcome_request_binding_fk','f',ARRAY['permit_id','request_digest'],'signing_starts',ARRAY['permit_id','request_digest'])
        ) e(table_name,constraint_name,kind,key_columns,referenced_table,referenced_columns)
        WHERE NOT EXISTS (
            SELECT FROM pg_constraint k JOIN pg_index idx ON idx.indexrelid=k.conindid
            WHERE k.connamespace=schema_oid
                AND k.conrelid=to_regclass('permit_issuance_lab.'||e.table_name)
                AND k.conname=e.constraint_name AND k.contype::text=e.kind
                AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                AND k.conparentid=0 AND k.conislocal AND k.coninhcount=0
                AND ARRAY(SELECT a.attname::text FROM unnest(k.conkey) WITH ORDINALITY u(attnum,ord)
                    JOIN pg_attribute a ON a.attrelid=k.conrelid AND a.attnum=u.attnum AND NOT a.attisdropped
                    ORDER BY u.ord)=e.key_columns
                AND idx.indisunique AND idx.indimmediate AND idx.indisvalid AND idx.indisready AND idx.indislive
                AND NOT idx.indisexclusion AND idx.indpred IS NULL AND idx.indexprs IS NULL
                AND idx.indnkeyatts=cardinality(e.key_columns)
                AND ((e.kind IN ('p','u') AND k.confrelid=0 AND idx.indrelid=k.conrelid
                    AND idx.indisprimary=(e.kind='p'))
                  OR (e.kind='f' AND k.confrelid=to_regclass('permit_issuance_lab.'||e.referenced_table)
                    AND idx.indrelid=k.confrelid AND k.confmatchtype='s' AND k.confupdtype='a' AND k.confdeltype='a'
                    AND ARRAY(SELECT a.attname::text FROM unnest(k.confkey) WITH ORDINALITY u(attnum,ord)
                        JOIN pg_attribute a ON a.attrelid=k.confrelid AND a.attnum=u.attnum AND NOT a.attisdropped
                        ORDER BY u.ord)=e.referenced_columns
                    -- Each non-partitioned FK has two internal triggers per side.
                    -- Refuse disabled, deferred or missing enforcement triggers.
                    AND (SELECT count(*) FROM pg_trigger t WHERE t.tgconstraint=k.oid)=4
                    AND (SELECT count(*) FROM pg_trigger t WHERE t.tgconstraint=k.oid
                        AND t.tgrelid=k.conrelid AND t.tgisinternal AND t.tgenabled='O'
                        AND NOT t.tgdeferrable AND NOT t.tginitdeferred)=2
                    AND (SELECT count(*) FROM pg_trigger t WHERE t.tgconstraint=k.oid
                        AND t.tgrelid=k.confrelid AND t.tgisinternal AND t.tgenabled='O'
                        AND NOT t.tgdeferrable AND NOT t.tginitdeferred)=2))))
        OR (SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid
            WHERE c.relnamespace=schema_oid AND c.relkind='r'  AND NOT t.tgisinternal)<>4
        OR (SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid
            WHERE c.relnamespace=schema_oid AND NOT t.tgisinternal AND t.tgenabled='A'
                AND t.tgtype=58 AND t.tgfoid='identity_binding.reject_mutation()'::regprocedure
                AND (c.relname,t.tgname) IN (('reservations','immutable_reservations'),('used_refs','immutable_refs'),
                    ('signing_starts','immutable_signing_starts'),('signing_outcomes','immutable_signing_outcomes')))<>4
    THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_SIGNING_JOURNAL_ACL';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION permit_issuance_lab.reserve(p_permit uuid,p_digest text,p_refs uuid[],p_deadline timestamptz)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE started timestamptz := clock_timestamp(); finished timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_reserver']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    IF has_schema_privilege(session_user,'permit_issuance_lab','CREATE')
        OR has_schema_privilege(session_user,'step_up_lab','CREATE') THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_PERMIT_RESERVER';
    END IF;
    IF p_permit IS NULL OR p_digest IS NULL OR p_digest !~ '^[0-9a-f]{64}$'
        OR p_refs IS NULL OR array_ndims(p_refs) IS DISTINCT FROM 1 OR cardinality(p_refs)<>11
        OR array_position(p_refs,NULL::uuid) IS NOT NULL
        OR array_position(p_refs,'00000000-0000-0000-0000-000000000000'::uuid) IS NOT NULL
        OR NOT p_permit=ANY(p_refs) OR (SELECT count(DISTINCT x) FROM unnest(p_refs) x)<>11
        OR p_deadline IS NULL OR NOT isfinite(p_deadline) OR p_deadline<=started
        OR p_deadline>started+interval '15 seconds' THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_PERMIT_RESERVATION';
    END IF;
    PERFORM identity_binding.require_durable_write();
    -- Unique keys serialize concurrent attempts. A collision rolls back the ENTIRE reservation.
    INSERT INTO permit_issuance_lab.reservations VALUES (p_permit,p_digest,started,p_deadline);
    INSERT INTO permit_issuance_lab.used_refs(ref,permit_id)
        SELECT x,p_permit FROM unnest(p_refs) x ORDER BY x;
    finished:=clock_timestamp();
    IF finished>=p_deadline OR finished<started THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='PERMIT_RESERVATION_DEADLINE';
    END IF;
    RETURN true;
END;
$$;

CREATE OR REPLACE FUNCTION permit_issuance_lab.begin_signing(p_permit uuid,p_reservation text,p_nonce uuid,p_request text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE r permit_issuance_lab.reservations%ROWTYPE; t timestamptz; finished timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_writer']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    PERFORM identity_binding.require_durable_write();
    SELECT * INTO r FROM permit_issuance_lab.reservations WHERE permit_id=p_permit FOR UPDATE;
    t:=clock_timestamp();
    IF r.permit_id IS NULL OR r.digest IS DISTINCT FROM p_reservation OR p_nonce IS NULL OR p_nonce=p_permit
        OR p_request IS NULL OR p_request !~ '^[0-9a-f]{64}$'
        OR t<r.reserved_at OR t>=r.deadline
        OR NOT EXISTS (SELECT FROM permit_issuance_lab.used_refs WHERE permit_id=p_permit AND ref=p_nonce)
        OR (SELECT count(*) FROM permit_issuance_lab.used_refs WHERE permit_id=p_permit)<>11
        OR EXISTS (SELECT FROM permit_issuance_lab.signing_outcomes WHERE permit_id=p_permit) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_SIGNING_START';
    END IF;
    INSERT INTO permit_issuance_lab.signing_starts VALUES (p_permit,p_reservation,p_nonce,p_request,t);
    finished:=clock_timestamp();
    IF finished>=r.deadline OR finished<t THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='SIGNING_START_DEADLINE';
    END IF;
    RETURN true;
END;
$$;

CREATE OR REPLACE FUNCTION permit_issuance_lab.finish_signing(p_permit uuid,p_reservation text,p_nonce uuid,p_request text,
    p_outcome text,p_signature text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE r permit_issuance_lab.reservations%ROWTYPE; s permit_issuance_lab.signing_starts%ROWTYPE; t timestamptz; finished timestamptz;
BEGIN
    -- A writer can report failure, never VERIFIED. A distinct trusted verifier
    -- observes a verified test envelope; SQL itself does not verify Ed25519.
    IF p_outcome='VERIFIED' THEN
        PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_verifier']::name[]);
    ELSE
        PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_writer']::name[]);
    END IF;
    PERFORM permit_issuance_lab.assert_signing_acl();
    PERFORM identity_binding.require_durable_write();
    SELECT * INTO r FROM permit_issuance_lab.reservations WHERE permit_id=p_permit FOR UPDATE;
    IF r.permit_id IS NULL OR r.digest IS DISTINCT FROM p_reservation THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_SIGNING_RESERVATION';
    END IF;
    SELECT * INTO s FROM permit_issuance_lab.signing_starts WHERE permit_id=p_permit;
    t:=clock_timestamp();
    IF s.permit_id IS NULL OR s.reservation_digest IS DISTINCT FROM p_reservation
        OR s.request_nonce IS DISTINCT FROM p_nonce OR s.request_digest IS DISTINCT FROM p_request
        OR p_outcome IS NULL OR p_outcome NOT IN ('VERIFIED','DENIED','UNKNOWN') OR t<s.started_at
        OR (p_outcome='VERIFIED' AND (t>=r.deadline OR p_signature IS NULL OR p_signature !~ '^[0-9a-f]{64}$'))
        OR (p_outcome<>'VERIFIED' AND p_signature IS NOT NULL) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='INVALID_SIGNING_OUTCOME';
    END IF;
    INSERT INTO permit_issuance_lab.signing_outcomes VALUES (p_permit,p_outcome,
        CASE p_outcome WHEN 'VERIFIED' THEN 'VERIFIED_TEST_ENVELOPE' WHEN 'DENIED' THEN 'POST_SIGN_REJECTED'
            ELSE 'SIGNING_RESULT_UNKNOWN' END,t,p_signature,session_user,s.request_digest);
    finished:=clock_timestamp();
    IF finished<t OR (p_outcome='VERIFIED' AND finished>=r.deadline) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='SIGNING_OUTCOME_DEADLINE';
    END IF;
    RETURN true;
END;
$$;

CREATE OR REPLACE FUNCTION permit_issuance_lab.confirm_signing_start(p_permit uuid,p_reservation text,p_nonce uuid,p_request text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz; finished timestamptz; admitted_deadline timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_writer']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    IF current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='DURABLE_STORAGE_REQUIRED';
    END IF;
    -- A transaction with its own writes may see uncommitted journal rows.
    -- Refuse any assigned top-level XID; this is not proof of JDBC autocommit.
    IF pg_current_xact_id_if_assigned() IS NOT NULL THEN RETURN false; END IF;
    t:=clock_timestamp();
    SELECT r.deadline INTO admitted_deadline
        FROM permit_issuance_lab.reservations r JOIN permit_issuance_lab.signing_starts s USING(permit_id)
        WHERE r.permit_id=p_permit AND r.digest=p_reservation AND s.request_nonce=p_nonce AND s.request_digest=p_request
            AND r.reserved_at<=s.started_at AND s.started_at<r.deadline
            AND t>=s.started_at AND t<r.deadline
            AND NOT EXISTS (SELECT FROM permit_issuance_lab.signing_outcomes o WHERE o.permit_id=r.permit_id);
    IF NOT FOUND THEN RETURN false; END IF;
    -- A relation lock or slow query must not turn a stale observation into a confirmation.
    finished:=clock_timestamp();
    RETURN finished>=t AND finished<admitted_deadline;
END;
$$;

CREATE OR REPLACE FUNCTION permit_issuance_lab.confirm_verified_outcome(p_permit uuid,p_reservation text,p_nonce uuid,p_request text,p_signature text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz; finished timestamptz; admitted_deadline timestamptz;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_permit_outcome_verifier']::name[]);
    PERFORM permit_issuance_lab.assert_signing_acl();
    IF current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on' THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='DURABLE_STORAGE_REQUIRED';
    END IF;
    -- A transaction with its own writes may see uncommitted journal rows.
    -- Refuse any assigned top-level XID; this is not proof of JDBC autocommit.
    IF pg_current_xact_id_if_assigned() IS NOT NULL THEN RETURN false; END IF;
    t:=clock_timestamp();
    SELECT r.deadline INTO admitted_deadline
        FROM permit_issuance_lab.reservations r JOIN permit_issuance_lab.signing_starts s USING(permit_id)
        JOIN permit_issuance_lab.signing_outcomes o USING(permit_id)
        WHERE r.permit_id=p_permit AND r.digest=p_reservation AND s.request_nonce=p_nonce AND s.request_digest=p_request
            AND o.outcome='VERIFIED' AND o.signature_digest=p_signature AND o.request_digest=p_request
            AND r.reserved_at<=s.started_at AND s.started_at<=o.observed_at AND o.observed_at<r.deadline
            AND t>=o.observed_at AND t<r.deadline;
    IF NOT FOUND THEN RETURN false; END IF;
    finished:=clock_timestamp();
    RETURN finished>=t AND finished<admitted_deadline;
END;
$$;

DO $acl$ BEGIN PERFORM permit_issuance_lab.assert_signing_acl(); END; $acl$;
RESET ROLE;
