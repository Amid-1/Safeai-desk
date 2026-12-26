-- SafeAI-Desk/attestation-service/src/main/resources/db/migration/V6__persistent_receipt_reader.sql
-- Purpose: Independent read-only observation of the exact committed persistent receipt.
-- V6: additive independent committed receipt observation (3d.2a, lab only).
-- No consumption, signing, release, or production wiring. V1-V5 remain immutable.
-- PostgreSQL may reorder AND/OR predicates; CASE guards kind-specific ACL functions.
-- Index OIDs must never be passed to sequence or column privilege checks.
DO $guard$
BEGIN
    IF current_database() <> 'safeai_attestation_lab'
        OR current_setting('server_version_num')::integer NOT BETWEEN 160000 AND 169999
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
        OR NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname='safeai_receipt_reader'
            AND NOT (r.rolcanlogin OR r.rolsuper OR r.rolinherit OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls)
            AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid)
            AND has_database_privilege(r.rolname,current_database(),'CONNECT')
            AND NOT has_database_privilege(r.rolname,current_database(),'CREATE,TEMP')
            AND NOT has_schema_privilege(r.rolname,'public','CREATE'))
        OR (SELECT count(*) FROM pg_namespace n JOIN pg_roles r ON r.oid=n.nspowner
            WHERE n.nspname IN ('identity_binding','step_up_lab','permit_issuance_lab','persistent_intent_lab')
            AND r.rolname='safeai_idbind_owner')<>4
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
    IF current_user <> 'safeai_idbind_owner' OR session_user <> 'safeai_attestation_migrator'
        OR to_regclass('permit_issuance_lab.signing_outcomes') IS NULL
        OR to_regclass('persistent_intent_lab.receipts') IS NULL THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='EXPECTED_TRANSACTIONAL_OWNER_ROLE';
    END IF;
    IF EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(
        CASE WHEN cardinality(d.defaclacl)>0 THEN d.defaclacl ELSE NULL::aclitem[] END) x
        WHERE d.defaclrole=current_user::regrole AND (d.defaclnamespace=0
            OR d.defaclnamespace='persistent_intent_lab'::regnamespace)
            AND x.grantee<>d.defaclrole) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_RECEIPT_DEFAULT_ACL';
    END IF;
    -- Refuse a pre-provisioned reader with any pre-existing lab object access.
    IF EXISTS (SELECT FROM pg_namespace n WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
        AND has_schema_privilege('safeai_receipt_reader',n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                (has_table_privilege('safeai_receipt_reader',c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
            OR has_any_column_privilege('safeai_receipt_reader',c.oid,'SELECT,INSERT,UPDATE,REFERENCES'))
                ELSE false END)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind='S' THEN has_sequence_privilege('safeai_receipt_reader',c.oid,'USAGE,SELECT,UPDATE')
                ELSE false END)
        OR EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND has_function_privilege('safeai_receipt_reader',p.oid,'EXECUTE')) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_RECEIPT_READER_ACL';
    END IF;
END;
$owner$;
-- STABLE fixes all table reads to the invoking statement snapshot. The function
-- takes no explicit row lock and mutates no row. A fresh reader connection is mandatory.
-- A receipt proves committed visibility, not protection from privileged tampering or rollback.
-- SQL cannot prove JDBC autocommit or future registry freshness.
CREATE FUNCTION persistent_intent_lab.read_committed_receipt(p_operation uuid,p_permit uuid,p_digest text,
    p_owner_event uuid,p_approver_event uuid)
RETURNS TABLE(operation_id uuid,permit_id uuid,intent_digest text,owner_event uuid,approver_event uuid,
    registry_epoch bigint,owner_authenticated_at timestamptz,approver_authenticated_at timestamptz,
    consumed_at timestamptz,created_at timestamptz,registered_at timestamptz,expires_at timestamptz,
    canonical_intent bytea,canonical_context bytea,owner_binding uuid,approver_binding uuid,
    owner_issuer text,owner_subject uuid,owner_organization uuid,owner_user uuid,owner_enrolled_epoch bigint,
    approver_issuer text,approver_subject uuid,approver_organization uuid,approver_user uuid,
    approver_enrolled_epoch bigint,observed_at timestamptz,source_deadline timestamptz)
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='2s' AS $$
DECLARE t timestamptz; finished timestamptz; deadline timestamptz; found_row record;
    intent_prefix bytea; context_prefix bytea; actor_bytes bytea; time_bytes bytea;
    reader_fn oid := 'persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid)'::regprocedure;
    reader_oid oid := 'safeai_receipt_reader'::regrole;
BEGIN
    PERFORM identity_binding.assert_actor(ARRAY['safeai_receipt_reader']::name[]);
    IF current_database()<>'safeai_attestation_lab' OR pg_is_in_recovery()
        OR current_setting('transaction_read_only')<>'on'
        OR current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on'
        OR NOT has_database_privilege(session_user,current_database(),'CONNECT')
        OR has_schema_privilege(session_user,'persistent_intent_lab','USAGE WITH GRANT OPTION')
        OR EXISTS (SELECT FROM pg_namespace n WHERE n.nspname !~ '^pg_'
            AND n.nspname NOT IN ('information_schema','persistent_intent_lab')
            AND has_schema_privilege(session_user,n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                (has_table_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
            OR has_any_column_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,REFERENCES'))
                ELSE false END)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND CASE WHEN c.relkind='S' THEN has_sequence_privilege(session_user,c.oid,'USAGE,SELECT,UPDATE')
                ELSE false END)
        OR EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema'
            AND p.oid<>reader_fn AND has_function_privilege(session_user,p.oid,'EXECUTE'))
        OR NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=reader_fn
            AND p.proowner='safeai_idbind_owner'::regrole AND p.prosecdef AND p.provolatile='s'
            AND p.prokind='f' AND cardinality(p.proconfig)=2
            AND EXISTS (SELECT FROM unnest(p.proconfig) cfg WHERE replace(cfg,' ','')='search_path=pg_catalog,pg_temp')
            AND 'lock_timeout=2s'=ANY(p.proconfig))
        OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(
            CASE WHEN cardinality(coalesce(p.proacl,acldefault('f',p.proowner)))>0
                THEN coalesce(p.proacl,acldefault('f',p.proowner)) ELSE NULL::aclitem[] END) x
            WHERE p.oid=reader_fn AND (x.grantor<>p.proowner OR x.privilege_type<>'EXECUTE'
                OR (x.grantee<>p.proowner AND (x.grantee<>reader_oid OR x.is_grantable))))
        OR NOT EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(
            CASE WHEN cardinality(p.proacl)>0 THEN p.proacl ELSE NULL::aclitem[] END) x
            WHERE p.oid=reader_fn AND x.grantee=reader_oid AND x.grantor=p.proowner
                AND x.privilege_type='EXECUTE' AND NOT x.is_grantable) THEN
        RAISE EXCEPTION USING ERRCODE='42501', MESSAGE='UNSAFE_RECEIPT_READER';
    END IF;
    IF p_operation IS NULL OR p_permit IS NULL OR p_digest IS NULL OR p_owner_event IS NULL OR p_approver_event IS NULL
        OR p_digest COLLATE "C" !~ '^[0-9a-f]{64}$' OR p_owner_event=p_approver_event
        OR p_operation=p_permit OR '00000000-0000-0000-0000-000000000000'::uuid
            IN (p_operation,p_permit,p_owner_event,p_approver_event) THEN RETURN; END IF;
    -- Conservative lower bound on snapshot freshness (statement start, not after ACL reads).
    t:=statement_timestamp();
    SELECT i.operation_id,i.permit_id,i.digest,r.owner_event,r.approver_event,i.registry_epoch,
        oe.authenticated_at AS owner_auth,ae.authenticated_at AS approver_auth,r.consumed_at,
        i.created_at,i.registered_at,i.expires_at,i.canonical_intent,i.canonical_context,i.owner_binding,i.approver_binding,
        ob.issuer AS oi,ob.subject AS os,ob.organization_id AS oo,ob.user_id AS ou,ob.enrolled_epoch AS ov,
        ab.issuer AS ai,ab.subject AS approver_sub,ab.organization_id AS ao,ab.user_id AS au,ab.enrolled_epoch AS av,
        least(i.expires_at,r.consumed_at+interval '15 seconds') AS deadline
    INTO found_row
    FROM persistent_intent_lab.intents i
    JOIN persistent_intent_lab.receipts r ON r.operation_id=i.operation_id
    JOIN step_up_lab.consumptions c ON c.operation_id=i.operation_id AND c.owner_event=r.owner_event
        AND c.approver_event=r.approver_event AND c.consumed_at=r.consumed_at
    JOIN step_up_lab.challenges oc ON oc.id=r.owner_event
    JOIN step_up_lab.challenges ac ON ac.id=r.approver_event
    JOIN step_up_lab.events oe ON oe.id=oc.id
    JOIN step_up_lab.events ae ON ae.id=ac.id
    JOIN identity_binding.bindings ob ON ob.id=i.owner_binding
    JOIN identity_binding.bindings ab ON ab.id=i.approver_binding
    JOIN identity_binding.registry_state s ON s.singleton AND s.epoch=i.registry_epoch
    WHERE i.operation_id=p_operation AND i.permit_id=p_permit AND i.digest=p_digest
        AND r.owner_event=p_owner_event AND r.approver_event=p_approver_event
        AND i.digest=encode(sha256(i.canonical_intent),'hex')
        AND ob.organization_id=ab.organization_id AND ob.user_id<>ab.user_id AND ob.subject<>ab.subject
        AND NOT EXISTS (SELECT FROM identity_binding.revocations rv WHERE rv.binding_id IN (ob.id,ab.id))
        AND oc.operation_id=i.operation_id AND ac.operation_id=i.operation_id
        AND oc.actor='OWNER' AND ac.actor='APPROVER' AND oc.context_digest=i.digest AND ac.context_digest=i.digest
        AND oc.owner_binding=i.owner_binding AND ac.owner_binding=i.owner_binding
        AND oc.approver_binding=i.approver_binding AND ac.approver_binding=i.approver_binding
        AND oc.registry_epoch=i.registry_epoch AND ac.registry_epoch=i.registry_epoch
        AND i.registered_at<=oc.issued_at AND oc.issued_at<=ac.issued_at AND ac.issued_at<i.expires_at
        AND isfinite(oe.authenticated_at) AND isfinite(ae.authenticated_at)
        AND isfinite(oe.recorded_at) AND isfinite(ae.recorded_at)
        AND oe.authenticated_at=date_trunc('second',oe.authenticated_at)
        AND ae.authenticated_at=date_trunc('second',ae.authenticated_at)
        AND oe.authenticated_at>=date_trunc('second',oc.issued_at)
        AND ae.authenticated_at>=date_trunc('second',ac.issued_at)
        AND oe.recorded_at<oc.expires_at AND ae.recorded_at<ac.expires_at
        AND r.consumed_at<oc.issued_at+interval '5 minutes'
        AND i.created_at<=oe.authenticated_at AND oe.authenticated_at<=ae.authenticated_at
        AND oe.authenticated_at<=oe.recorded_at AND ae.authenticated_at<=ae.recorded_at
        AND oc.issued_at<=oe.recorded_at AND oe.recorded_at<=ac.issued_at
        AND ac.issued_at<=ae.recorded_at AND ae.recorded_at<=r.consumed_at
        AND r.consumed_at>=i.registered_at AND r.consumed_at<=t
        AND t<least(i.expires_at,r.consumed_at+interval '15 seconds');
    IF NOT FOUND THEN RETURN; END IF;
    -- Independently repeat the V4 fixed-layout checks for operation, permit,
    -- epoch, organization, actor identities and intent creation/expiry.
    -- V110 authority, grant and trust metadata still require independent sources.
    intent_prefix:=int2send(length('SAFEAI_LAB_PREAUTH_INTENT_V1')::smallint)
        ||convert_to('SAFEAI_LAB_PREAUTH_INTENT_V1','UTF8')
        ||int2send(64::smallint)||convert_to(encode(sha256(found_row.canonical_context),'hex'),'UTF8')
        ||int2send(36::smallint)||convert_to(found_row.permit_id::text,'UTF8');
    context_prefix:=int2send(length('SAFEAI_LAB_SYNTHETIC_OPERATION_V1')::smallint)
        ||convert_to('SAFEAI_LAB_SYNTHETIC_OPERATION_V1','UTF8')
        ||int2send(36::smallint)||convert_to(found_row.operation_id::text,'UTF8')||int8send(found_row.registry_epoch);
    actor_bytes:=int2send(36::smallint)||convert_to(found_row.owner_binding::text,'UTF8')
        ||int2send(octet_length(found_row.oi)::smallint)||convert_to(found_row.oi,'UTF8')
        ||int2send(36::smallint)||convert_to(found_row.os::text,'UTF8')||int8send(found_row.ov)
        ||int2send(36::smallint)||convert_to(found_row.oo::text,'UTF8')
        ||int2send(36::smallint)||convert_to(found_row.ou::text,'UTF8')
        ||int2send(36::smallint)||convert_to(found_row.approver_binding::text,'UTF8')
        ||int2send(octet_length(found_row.ai)::smallint)||convert_to(found_row.ai,'UTF8')
        ||int2send(36::smallint)||convert_to(found_row.approver_sub::text,'UTF8')||int8send(found_row.av)
        ||int2send(36::smallint)||convert_to(found_row.ao::text,'UTF8')
        ||int2send(36::smallint)||convert_to(found_row.au::text,'UTF8');
    time_bytes:=int8send(extract(epoch FROM found_row.created_at)::bigint)||int4send(0)
        ||int8send(extract(epoch FROM found_row.expires_at)::bigint)||int4send(0);
    IF found_row.created_at<>date_trunc('second',found_row.created_at)
        OR found_row.expires_at<>date_trunc('second',found_row.expires_at)
        OR octet_length(found_row.canonical_intent)<>octet_length(intent_prefix)+38+8+38+8+66+36
        OR substring(found_row.canonical_intent FROM 1 FOR octet_length(intent_prefix)) IS DISTINCT FROM intent_prefix
        OR substring(found_row.canonical_intent FROM octet_length(found_row.canonical_intent)-35 FOR 24) IS DISTINCT FROM time_bytes
        OR octet_length(found_row.canonical_context)<>octet_length(context_prefix)+8+9*38+10*8+2*66+octet_length(actor_bytes)
        OR substring(found_row.canonical_context FROM 1 FOR octet_length(context_prefix)) IS DISTINCT FROM context_prefix
        OR substring(found_row.canonical_context FROM octet_length(found_row.canonical_context)-octet_length(actor_bytes)+1) IS DISTINCT FROM actor_bytes
        OR substring(found_row.canonical_context FROM octet_length(context_prefix)+8+38+1 FOR 38)
            IS DISTINCT FROM (int2send(36::smallint)||convert_to(found_row.oo::text,'UTF8'))
        OR substring(found_row.canonical_context FROM octet_length(context_prefix)+8+2*38+1 FOR 38)
            IS DISTINCT FROM (int2send(36::smallint)||convert_to(found_row.ou::text,'UTF8'))
        OR substring(found_row.canonical_context FROM octet_length(context_prefix)+8+5*38+1 FOR 38)
            IS DISTINCT FROM (int2send(36::smallint)||convert_to(found_row.au::text,'UTF8')) THEN RETURN;
    END IF;
    deadline:=found_row.deadline;
    finished:=clock_timestamp();
    IF finished<t OR finished>=deadline THEN RETURN; END IF;
    RETURN QUERY SELECT found_row.operation_id,found_row.permit_id,found_row.digest,found_row.owner_event,
        found_row.approver_event,found_row.registry_epoch,found_row.owner_auth,found_row.approver_auth,
        found_row.consumed_at,found_row.created_at,found_row.registered_at,found_row.expires_at,
        found_row.canonical_intent,found_row.canonical_context,found_row.owner_binding,found_row.approver_binding,
        found_row.oi,found_row.os,found_row.oo,found_row.ou,found_row.ov,
        found_row.ai,found_row.approver_sub,found_row.ao,found_row.au,found_row.av,t,deadline;
END;
$$;
REVOKE ALL ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) FROM PUBLIC;
GRANT USAGE ON SCHEMA persistent_intent_lab TO safeai_receipt_reader;
GRANT EXECUTE ON FUNCTION persistent_intent_lab.read_committed_receipt(uuid,uuid,text,uuid,uuid) TO safeai_receipt_reader;
RESET ROLE;
