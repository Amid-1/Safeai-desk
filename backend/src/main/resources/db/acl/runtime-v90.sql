-- SafeAI-Desk/backend/src/main/resources/db/acl/runtime-v90.sql
-- V1-V114. Разрешены заявки V114. Таблицы допуска и исполнения V113 закрыты.
-- S=SELECT I=INSERT U=UPDATE D=DELETE. '-' means no table-level grants.
-- Last two fields are comma-separated column-only INSERT / UPDATE.
CREATE TEMP TABLE acl_matrix (
    name text PRIMARY KEY, perms text NOT NULL,
    insert_cols text NOT NULL, update_cols text NOT NULL
) ON COMMIT DROP;
INSERT INTO acl_matrix VALUES
('message_erasure_requests_v114','SI','','withdraw_key,withdraw_revision,withdrawn_at'),
('message_admission_r3b','-','',''),
('message_journal_r3b','-','',''),
('audit_event_types','-','',''),
('audit_event_user_links','I','',''),
('audit_events','SID','',''),
('audit_outbox','SIUD','',''),
('erasure_previews_v103','SI','',''),
('erasure_requests_v103','SI','','state,version,updated_at,submitted_at,submit_key,withdraw_key'),
('erasure_request_events_v103','SI','',''),
('erasure_review_authorities_v105','S','',''),
('erasure_review_actor_keys_v105','-','',''),
('erasure_reviews_v105','S','','review_state,review_version,hold_revision,updated_by_user_id,last_event_code,last_key,reason_code,updated_at'),
('erasure_review_events_v105','S','',''),
('erasure_review_holds_v105','SI','','released_at,released_by_user_id,release_key'),
('chat_erasure_operations_v86','SI','',''),
('chat_execution_cutover_v106','-','',''),
('erasure_execution_epochs_v106','-','',''),
('erasure_execution_permits_v106','-','',''),
('erasure_execution_identifiers_v106','-','',''),
('erasure_execution_grant_events_v109','-','',''),
('erasure_role_catalog_epoch_v110','-','',''),
('erasure_scoped_epochs_v107','-','',''),
('erasure_gate_audit_v107','-','',''),
('erasure_gate_catalog_v107','-','',''),
('chat_erasure_operator_approvals_v86','-','',''),
('chat_messages','SI','',''),
('chat_physical_spend_v67','S','',''),
('chat_quota_calendar_v96','S','',''),
('chat_quota_reservations','SIU','',''),
('chat_retention_holds_v86','S','',''),
('chat_sessions','SIU','',''),
('chat_turns','SIU','',''),
('flyway_schema_history','-','',''),
('knowledge_answer_citations','SI','',''),
('knowledge_answer_passports','SI','',''),
('knowledge_base_deletions_v82','S','id,organization_id,knowledge_base_id,requested_by_user_id,expected_version,idempotency_key','state,next_attempt_at,lease_token,lease_until,updated_at'),
('knowledge_base_identities_v82','I','',''),
('knowledge_base_memberships','SIUD','',''),
('knowledge_bases','SIU','',''),
('knowledge_chunk_identities_v80','I','',''),
('knowledge_document_chunks','SI','',''),
('knowledge_document_deletions_v78','S','id,organization_id,knowledge_base_id,document_id,requested_by_user_id,idempotency_key,expected_version','state,next_attempt_at,lease_token,lease_until,updated_at'),
('knowledge_document_erasure_objects_v81','S','',''),
('knowledge_document_version_identities_v80','I','',''),
('knowledge_document_versions','SI','','id'),
('knowledge_documents','SIU','',''),
('knowledge_erasure_commit_outbox_v89','S','',''),
('knowledge_evaluation_cases','SI','',''),
('knowledge_evaluation_runs','SI','',''),
('knowledge_index_generations','SIU','',''),
('knowledge_ingestion_jobs','SIU','',''),
('knowledge_rag_context_receipts_v64','SI','',''),
('knowledge_rag_execution_attempt_leases_v85','SIU','',''),
('knowledge_rag_execution_permit_sources_v85','SI','',''),
('knowledge_rag_execution_permits_v85','SIU','',''),
('knowledge_retention_recovery_reviews_v89','-','',''),
('knowledge_retrieval_hits','SI','',''),
('knowledge_retrieval_runs','SI','',''),
('knowledge_storage_upload_intents','SIU','',''),
('model_catalog_entries','SI','',''),
('model_cost_commitment_ledger_v60','-','',''),
('model_cost_commitment_ledger_v62','S','',''),
('model_execution_attempts','SIU','',''),
('model_execution_plans','SI','','id'),
('model_physical_dispatch_receipts_v100','S','attempt_id',''),
('model_policy_preview_confirmations','SD','organization_id,actor_id,token_hash,draft_hash,context_hash,lockout,expires_at','token_hash,draft_hash,context_hash,lockout,expires_at,result_policy_id'),
('model_execution_reconciliation_queue_v54','-','',''),
('model_route_budget_commitments_v64','SI','',''),
('model_route_decisions','SI','',''),
('model_route_prepared_requests_v62','SI','',''),
('model_route_reserved_requests','SI','',''),
('organization_ai_quotas','S','','updated_at'),
('organization_model_policies','SI','',''),
('organizations','SIU','',''),
('platform_erasure_policy_v102','S','','chat_allowed,knowledge_allowed,version'),
('refresh_tokens','SIUD','',''),
('roles','S','',''),
('usage_daily_org_model_rollups','SID','',''),
('usage_daily_quality_rollups','SIUD','',''),
('usage_daily_user_model_rollups','SID','',''),
('usage_dirty_dates','SIUD','',''),
('usage_export_jobs','SD','id,owner_id,owner_org,token_version,org_version,owner_role,kind,date_from,date_to,organization_id,user_id,model,report_order,budget_status,created_at,expires_at','state,attempts,lease_token,lease_until,csv,failure'),
('usage_rollup_state','SIU','',''),
('user_ai_quotas','S','','updated_at'),
('user_roles','SID','','user_id'),
('users','SIUD','','');
DO $check$
DECLARE r record; col text;
BEGIN
    IF current_user <> 'safeai_migrator' OR session_user <> current_user
        OR has_schema_privilege('safeai_app','public','CREATE')
        OR has_database_privilege('safeai_app',current_database(),'TEMP')
        OR EXISTS (SELECT 1 FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
                   WHERE a.grantee='safeai_app'::regrole)
        OR EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                   WHERE n.nspname='public' AND c.relkind='S') THEN
        RAISE EXCEPTION 'Unsafe default ACL, runtime capability or inventory';
    END IF;
    IF (SELECT count(*) FROM acl_matrix) <> 87 OR EXISTS (
        SELECT name FROM acl_matrix EXCEPT
        SELECT c.relname::text FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f')
    ) OR EXISTS (
        SELECT c.relname::text FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f')
        EXCEPT SELECT name FROM acl_matrix
    ) THEN
        RAISE EXCEPTION 'Unexpected public relation inventory';
    END IF;
    FOR r IN SELECT * FROM acl_matrix LOOP
        IF (SELECT relowner FROM pg_class WHERE oid=format('public.%I',r.name)::regclass)
            <> 'safeai_migrator'::regrole THEN
            RAISE EXCEPTION 'Unexpected owner: %',r.name;
        END IF;
        FOREACH col IN ARRAY string_to_array(concat_ws(',',nullif(r.insert_cols,''),
            nullif(r.update_cols,'')),',') LOOP
            IF NOT EXISTS (SELECT 1 FROM pg_attribute
                WHERE attrelid=format('public.%I',r.name)::regclass
                    AND attname=col AND attnum>0 AND NOT attisdropped) THEN
                RAISE EXCEPTION 'Missing column %.%',r.name,col;
            END IF;
        END LOOP;
    END LOOP;
END;
$check$;

-- One effective ACL checker, called before and after the grants.
CREATE FUNCTION pg_temp.check_acl(post_grant boolean) RETURNS void
LANGUAGE plpgsql AS $fn$
DECLARE r record; p record; a record; wanted text; expect boolean; cols text;
BEGIN
    FOR r IN SELECT *,format('public.%I',name)::regclass AS oid FROM acl_matrix LOOP
        wanted := CASE WHEN post_grant THEN r.perms
            WHEN r.name='chat_erasure_operations_v86' THEN 'SI'
            WHEN r.name IN ('chat_retention_holds_v86','knowledge_erasure_commit_outbox_v89') THEN 'S'
            ELSE '-' END;
        FOR p IN SELECT * FROM (VALUES ('S','SELECT'),('I','INSERT'),('U','UPDATE'),
            ('D','DELETE'),('T','TRUNCATE'),('R','REFERENCES'),('G','TRIGGER')) v(code,priv)
        LOOP
            expect := strpos(wanted,p.code)>0;
            IF has_table_privilege('safeai_app',r.oid,p.priv) IS DISTINCT FROM expect
                OR has_table_privilege('safeai_app',r.oid,p.priv||' WITH GRANT OPTION') THEN
                RAISE EXCEPTION 'Unexpected table ACL: % % (expected %)',r.name,p.priv,expect;
            END IF;
            IF p.code IN ('S','I','U','R') THEN
                cols := CASE WHEN post_grant AND p.code='I' THEN r.insert_cols
                    WHEN post_grant AND p.code='U' THEN r.update_cols ELSE '' END;
                FOR a IN SELECT attnum,attname FROM pg_attribute
                    WHERE attrelid=r.oid AND attnum>0 AND NOT attisdropped
                LOOP
                    IF has_column_privilege('safeai_app',r.oid,a.attnum,p.priv)
                        IS DISTINCT FROM (expect OR a.attname::text=ANY(string_to_array(cols,',')))
                        OR has_column_privilege('safeai_app',r.oid,a.attnum,p.priv||' WITH GRANT OPTION') THEN
                        RAISE EXCEPTION 'Unexpected column ACL: %.% %',r.name,a.attname,p.priv;
                    END IF;
                END LOOP;
            END IF;
        END LOOP;
    END LOOP;
END;
$fn$;

-- All application-owned invoker routines are reviewed in the immutable V1–V100
-- history; extension functions are granted separately by bootstrap.
-- SECURITY DEFINER functions retain only their migration-specific grants.
DO $routines$
DECLARE r record;
BEGIN
    FOR r IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
        JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='public' AND p.proowner=current_user::regrole
          AND NOT p.prosecdef AND p.prokind='f'
          AND p.proname NOT IN ('guard_message_request_v114','guard_message_admission_r3b','reject_message_journal_change_r3b','reject_message_insert_r3b',
              'guard_chat_execution_cutover_v106','guard_chat_execution_intent_v106','guard_erasure_epochs_v106','bump_erasure_epochs_v106','guard_erasure_permit_v106','reserve_erasure_identifiers_v106','guard_erasure_identifiers_v106','check_permit_after_reservation_v107','lock_v105_chat_hold_v107','guard_combined_chat_holds_v107','guard_scoped_epochs_v107','bump_scoped_epochs_v107','audit_erasure_gate_v107','reject_gate_evidence_change_v107','guard_gate_audit_insert_v107','guard_erasure_review_v105','guard_erasure_hold_v105','guard_erasure_request_fence_v108','lock_erasure_hold_case_v108','guard_erasure_review_reason_v108','guard_execution_grant_event_v109','bump_execution_grant_epoch_v109','guard_role_catalog_epoch_v110')
    LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', r.signature);
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker',r.signature);
    END LOOP;
END $routines$;
GRANT EXECUTE ON FUNCTION public.gc_knowledge_generation_chunks_v90(uuid,uuid) TO safeai_app;
-- Bootstrap deliberately revokes routine EXECUTE on every deployment.
-- Restore only the reviewed V105 actor-proof verifier; no worker or PUBLIC grant.
GRANT EXECUTE ON FUNCTION public.assert_erasure_review_actor_v105(uuid,uuid,uuid,text,bigint,text) TO safeai_app;

DO $grant$
DECLARE r record; p record; col text;
BEGIN
    FOR r IN SELECT * FROM acl_matrix ORDER BY name LOOP
        FOR p IN SELECT * FROM (VALUES ('S','SELECT'),('I','INSERT'),('U','UPDATE'),('D','DELETE')) v(code,priv)
        LOOP
            IF strpos(r.perms,p.code)>0 THEN
                EXECUTE format('GRANT %s ON TABLE public.%I TO safeai_app',p.priv,r.name);
            END IF;
        END LOOP;
        FOREACH col IN ARRAY string_to_array(r.insert_cols,',') LOOP
            EXECUTE format('GRANT INSERT (%I) ON TABLE public.%I TO safeai_app',col,r.name);
        END LOOP;
        FOREACH col IN ARRAY string_to_array(r.update_cols,',') LOOP
            EXECUTE format('GRANT UPDATE (%I) ON TABLE public.%I TO safeai_app',col,r.name);
        END LOOP;
    END LOOP;
END;
$grant$;
SELECT pg_temp.check_acl(true);

DO $critical$
DECLARE f record; worker text;
BEGIN
    IF (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='public' AND p.prosecdef) <> 19 THEN
        RAISE EXCEPTION 'Unexpected SECURITY DEFINER inventory';
    END IF;
    FOR f IN SELECT p.oid,p.proname,p.proowner FROM pg_proc p
        JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='public' AND p.prosecdef
    LOOP
        IF f.proowner <> 'safeai_migrator'::regrole
            OR EXISTS (SELECT 1 FROM aclexplode(
              coalesce((SELECT proacl FROM pg_proc WHERE oid=f.oid),acldefault('f',f.proowner))) a
                       WHERE a.grantee=0 AND a.privilege_type='EXECUTE')
            OR has_function_privilege('safeai_app',f.oid,'EXECUTE')
                IS DISTINCT FROM (f.proname IN ('gc_knowledge_generation_chunks_v90',
                    'assert_erasure_review_actor_v105')) THEN
            RAISE EXCEPTION 'Unsafe definer function: %',f.proname;
        END IF;
        FOREACH worker IN ARRAY ARRAY['safeai_chat_erasure_worker','safeai_knowledge_erasure_worker'] LOOP
            IF has_function_privilege(worker,f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Unexpected worker definer EXECUTE: % %',worker,f.proname;
            END IF;
        END LOOP;
    END LOOP;
    IF has_table_privilege('safeai_app','public.erasure_review_actor_keys_v105','SELECT')
        OR has_table_privilege('safeai_app','public.erasure_review_events_v105','INSERT')
        OR NOT has_function_privilege('safeai_app',
            'public.assert_erasure_review_actor_v105(uuid,uuid,uuid,text,bigint,text)','EXECUTE')
        OR NOT has_function_privilege('safeai_app','public.gc_knowledge_generation_chunks_v90(uuid,uuid)','EXECUTE')
        OR NOT has_column_privilege('safeai_chat_erasure_worker','public.chat_messages','content','UPDATE')
        OR NOT has_column_privilege('safeai_knowledge_erasure_worker','public.knowledge_bases','lifecycle_state','UPDATE')
        OR NOT has_table_privilege('safeai_knowledge_erasure_worker','public.knowledge_document_chunks','DELETE')
        OR NOT EXISTS (SELECT 1 FROM pg_trigger WHERE
            tgrelid='public.knowledge_document_chunks'::regclass
            AND tgname='trg_chunk_gc_guard_v57' AND NOT tgisinternal AND tgenabled IN ('O','A')) THEN
        RAISE EXCEPTION 'Critical worker or GC permissions missing';
    END IF;
END;
$critical$;
-- V106 exact private ACL and trigger inventory (also reapplied by runtime ACL).
DO $v106_acl$
DECLARE r record; t record; f record;
BEGIN
    FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),
        ('safeai_knowledge_erasure_worker'),('safeai_chat_erasure_operator'),
        ('safeai_knowledge_erasure_operator')) roles(name) LOOP
        IF pg_has_role(r.name,current_user,'MEMBER') OR has_schema_privilege(r.name,'public','CREATE')
            OR EXISTS (SELECT 1 FROM pg_roles pr WHERE pr.rolname=r.name
                AND (pr.rolsuper OR pr.rolbypassrls OR pr.rolcreaterole OR pr.rolcreatedb OR pr.rolreplication)) THEN
            RAISE EXCEPTION 'V106 runtime role inherits schema owner: %',r.name;
        END IF;
        FOR t IN SELECT name FROM (VALUES ('chat_execution_cutover_v106'),('erasure_execution_epochs_v106'),('erasure_execution_permits_v106'),('erasure_execution_identifiers_v106')) names(name) LOOP
            IF has_table_privilege(r.name,format('public.%I',t.name),
                'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
                OR has_any_column_privilege(r.name,format('public.%I',t.name),'SELECT,INSERT,UPDATE,REFERENCES') THEN
                RAISE EXCEPTION 'V106 private table privilege: % %',r.name,t.name;
            END IF;
        END LOOP;
        FOR f IN SELECT name FROM (VALUES ('guard_chat_execution_cutover_v106'),('guard_chat_execution_intent_v106'),('guard_erasure_epochs_v106'),('bump_erasure_epochs_v106'),('guard_erasure_permit_v106'),('reserve_erasure_identifiers_v106'),('guard_erasure_identifiers_v106')) names(name) LOOP
            IF has_function_privilege(r.name,format('public.%I()',f.name),'EXECUTE') THEN
                RAISE EXCEPTION 'V106 private function privilege: % %',r.name,f.name;
            END IF;
        END LOOP;
    END LOOP;
    FOR t IN SELECT name FROM (VALUES ('chat_execution_cutover_v106'),('erasure_execution_epochs_v106'),('erasure_execution_permits_v106'),('erasure_execution_identifiers_v106')) names(name) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_class c WHERE c.oid=format('public.%I',t.name)::regclass
            AND c.relowner=current_user::regrole AND c.relkind='r') OR EXISTS (
            SELECT 1 FROM pg_class c CROSS JOIN LATERAL aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) a
            WHERE c.oid=format('public.%I',t.name)::regclass AND a.grantee=0
        ) OR EXISTS (SELECT 1 FROM pg_attribute c CROSS JOIN LATERAL aclexplode(c.attacl) a
            WHERE c.attrelid=format('public.%I',t.name)::regclass AND a.grantee=0) THEN
            RAISE EXCEPTION 'V106 private table owner/PUBLIC ACL: %',t.name;
        END IF;
    END LOOP;
    FOR f IN SELECT name,definer FROM (VALUES ('guard_chat_execution_cutover_v106',false),('guard_chat_execution_intent_v106',true),('guard_erasure_epochs_v106',false),('bump_erasure_epochs_v106',true),('guard_erasure_permit_v106',false),('reserve_erasure_identifiers_v106',false),('guard_erasure_identifiers_v106',false)) names(name,definer) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_proc p WHERE p.oid=format('public.%I()',f.name)::regprocedure
            AND p.proowner=current_user::regrole AND p.prosecdef=f.definer
            AND p.proconfig @> ARRAY['search_path=pg_catalog, pg_temp']) OR EXISTS (
            SELECT 1 FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
            WHERE p.oid=format('public.%I()',f.name)::regprocedure AND a.grantee=0) THEN
            RAISE EXCEPTION 'V106 private function owner/PUBLIC ACL: %',f.name;
        END IF;
    END LOOP;
    FOR t IN SELECT trg,rel,fn FROM (VALUES
        ('trg_chat_execution_cutover_guard_v106','chat_execution_cutover_v106','guard_chat_execution_cutover_v106'),
        ('trg_chat_execution_cutover_no_truncate_v106','chat_execution_cutover_v106','guard_chat_execution_cutover_v106'),
        ('trg_chat_admission_gate_v106','chat_erasure_operations_v86','guard_chat_execution_intent_v106'),
        ('trg_chat_execution_session_gate_v106','chat_sessions','guard_chat_execution_intent_v106'),
        ('trg_chat_execution_worker_session_v106','chat_sessions','guard_chat_execution_intent_v106'),
        ('trg_chat_execution_worker_message_v106','chat_messages','guard_chat_execution_intent_v106'),
        ('trg_chat_execution_worker_retrieval_v106','knowledge_retrieval_runs','guard_chat_execution_intent_v106'),
        ('trg_erasure_epochs_guard_v106','erasure_execution_epochs_v106','guard_erasure_epochs_v106'),
        ('trg_erasure_epochs_truncate_v106','erasure_execution_epochs_v106','guard_erasure_epochs_v106'),
        ('trg_erasure_authority_epoch_v106','erasure_review_authorities_v105','bump_erasure_epochs_v106'),
        ('trg_erasure_review_key_epoch_v106','erasure_review_actor_keys_v105','bump_erasure_epochs_v106'),
        ('trg_erasure_role_epoch_v106','user_roles','bump_erasure_epochs_v106'),
        ('trg_erasure_role_catalog_epoch_v106','roles','bump_erasure_epochs_v106'),
        ('trg_erasure_user_epoch_v106','users','bump_erasure_epochs_v106'),
        ('trg_erasure_user_auth_epoch_v106','users','bump_erasure_epochs_v106'),
        ('trg_erasure_org_epoch_v106','organizations','bump_erasure_epochs_v106'),
        ('trg_erasure_org_auth_epoch_v106','organizations','bump_erasure_epochs_v106'),
        ('trg_erasure_policy_epoch_v106','platform_erasure_policy_v102','bump_erasure_epochs_v106'),
        ('trg_erasure_v86_hold_epoch_v106','chat_retention_holds_v86','bump_erasure_epochs_v106'),
        ('trg_erasure_v105_hold_epoch_v106','erasure_review_holds_v105','bump_erasure_epochs_v106'),
        ('trg_erasure_permit_guard_v106','erasure_execution_permits_v106','guard_erasure_permit_v106'),
        ('trg_erasure_permit_truncate_v106','erasure_execution_permits_v106','guard_erasure_permit_v106'),
        ('trg_erasure_permit_reserve_v106','erasure_execution_permits_v106','reserve_erasure_identifiers_v106'),
        ('trg_erasure_identifier_guard_v106','erasure_execution_identifiers_v106','guard_erasure_identifiers_v106'),
        ('trg_erasure_identifier_truncate_v106','erasure_execution_identifiers_v106','guard_erasure_identifiers_v106')) inventory(trg,rel,fn) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_trigger g WHERE g.tgrelid=format('public.%I',t.rel)::regclass
            AND g.tgname=t.trg AND g.tgfoid=format('public.%I()',t.fn)::regprocedure
            AND NOT g.tgisinternal AND g.tgenabled='A') THEN
            RAISE EXCEPTION 'V106 trigger missing/disabled: %',t.trg;
        END IF;
    END LOOP;
END;
$v106_acl$;

-- V107 private ACL and full catalog fingerprint verification (V108 approved definer delta).
SET LOCAL search_path=pg_catalog,pg_temp;
-- V108: the two private V105 guards require row locks without granting UPDATE on authorities.
DO $v108_guard_acl$
DECLARE f record; r record;
BEGIN
    FOR f IN SELECT name,digest FROM (VALUES
        ('guard_erasure_review_v105','7f44138f0c8275cb3dcf80414f4bfcfd027a893360a8d485d83d5488ae972536'),
        ('guard_erasure_hold_v105','db7353bd45bf245f7ddb41fc932f4c4e9266695dcf5f9e8d41d9000a5239b192')
    ) v(name,digest) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_proc p WHERE p.oid=format('public.%I()',f.name)::regprocedure
          AND p.proowner='safeai_migrator'::regrole AND p.prosecdef
          AND p.prokind='f' AND p.prorettype='pg_catalog.trigger'::regtype
          AND p.pronargs=0 AND p.provolatile='v'
          AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
          AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
          AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=f.digest)
          OR EXISTS (SELECT 1 FROM pg_proc p CROSS JOIN LATERAL
            aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
            WHERE p.oid=format('public.%I()',f.name)::regprocedure AND a.grantee<>p.proowner) THEN
            RAISE EXCEPTION 'V108 guard definition or direct ACL drift: %',f.name;
        END IF;
        FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),
            ('safeai_knowledge_erasure_worker'),('safeai_chat_erasure_operator'),
            ('safeai_knowledge_erasure_operator')) v(name) LOOP
            IF has_function_privilege(r.name,format('public.%I()',f.name),'EXECUTE')
               OR has_table_privilege(r.name,'public.erasure_review_authorities_v105',
                    'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
               OR has_any_column_privilege(r.name,'public.erasure_review_authorities_v105',
                    'INSERT,UPDATE,REFERENCES') THEN
                RAISE EXCEPTION 'V108 authority mutation or guard privilege: % %',r.name,f.name;
            END IF;
        END LOOP;
    END LOOP;
END;
$v108_guard_acl$;

DO $v108_audit_guard_acl$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_proc p
        WHERE p.oid=to_regprocedure('public.audit_erasure_gate_v107()')
          AND p.proowner='safeai_migrator'::regrole AND NOT p.prosecdef
          AND p.prokind='f' AND p.prorettype='pg_catalog.trigger'::regtype
          AND p.pronargs=0 AND p.provolatile='v' AND NOT p.proisstrict
          AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
          AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
          AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')='e81671ad36d3d15fe239a0af81f801cdb14abfa9745718385ecf650ab7ee6d77')
       OR EXISTS (SELECT 1 FROM pg_proc p CROSS JOIN LATERAL
          aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
          WHERE p.oid=to_regprocedure('public.audit_erasure_gate_v107()') AND a.grantee<>p.proowner) THEN
        RAISE EXCEPTION 'V108 audit function definition or ACL drift';
    END IF;
    IF EXISTS (SELECT 1 FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),
         ('safeai_knowledge_erasure_worker'),('safeai_chat_erasure_operator'),('safeai_knowledge_erasure_operator')) r(name)
        WHERE has_function_privilege(r.name,'public.audit_erasure_gate_v107()','EXECUTE')) THEN
        RAISE EXCEPTION 'V108 audit function runtime EXECUTE drift';
    END IF;
END;
$v108_audit_guard_acl$;

DO $v107_acl$
DECLARE r record; t record; f record;
BEGIN
    FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),('safeai_knowledge_erasure_worker'),('safeai_chat_erasure_operator'),('safeai_knowledge_erasure_operator')) v(name) LOOP
        FOR t IN SELECT name FROM (VALUES ('erasure_scoped_epochs_v107'),('erasure_gate_audit_v107'),('erasure_gate_catalog_v107')) v(name) LOOP
            IF has_table_privilege(r.name,format('public.%I',t.name),'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
              OR has_any_column_privilege(r.name,format('public.%I',t.name),'SELECT,INSERT,UPDATE,REFERENCES') THEN
                RAISE EXCEPTION 'V107 private relation grant: % %',r.name,t.name;
            END IF;
        END LOOP;
        FOR f IN SELECT name FROM (VALUES ('check_permit_after_reservation_v107'),('lock_v105_chat_hold_v107'),('guard_combined_chat_holds_v107'),('guard_scoped_epochs_v107'),('bump_scoped_epochs_v107'),('audit_erasure_gate_v107'),('reject_gate_evidence_change_v107'),('guard_gate_audit_insert_v107')) v(name) LOOP
            IF has_function_privilege(r.name,format('public.%I()',f.name),'EXECUTE') THEN
                RAISE EXCEPTION 'V107 private routine grant: % %',r.name,f.name;
            END IF;
        END LOOP;
    END LOOP;
    FOR t IN SELECT name FROM (VALUES ('erasure_scoped_epochs_v107'),('erasure_gate_audit_v107'),('erasure_gate_catalog_v107')) v(name) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_class c WHERE c.oid=format('public.%I',t.name)::regclass AND c.relowner=current_user::regrole)
          OR EXISTS (SELECT 1 FROM pg_class c CROSS JOIN LATERAL aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) a WHERE c.oid=format('public.%I',t.name)::regclass AND a.grantee=0)
          OR EXISTS (SELECT 1 FROM pg_attribute c CROSS JOIN LATERAL aclexplode(c.attacl) a WHERE c.attrelid=format('public.%I',t.name)::regclass AND a.grantee=0) THEN
            RAISE EXCEPTION 'V107 private relation ownership or PUBLIC grant: %',t.name;
        END IF;
    END LOOP;
    FOR f IN SELECT name,definer FROM (VALUES ('check_permit_after_reservation_v107',false),('lock_v105_chat_hold_v107',true),('guard_combined_chat_holds_v107',true),('guard_scoped_epochs_v107',false),('bump_scoped_epochs_v107',true),('audit_erasure_gate_v107',false),('reject_gate_evidence_change_v107',false),('guard_gate_audit_insert_v107',false)) v(name,definer) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_proc p WHERE p.oid=format('public.%I()',f.name)::regprocedure AND p.proowner=current_user::regrole AND p.prosecdef=f.definer)
          OR EXISTS (SELECT 1 FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a WHERE p.oid=format('public.%I()',f.name)::regprocedure AND a.grantee=0) THEN
            RAISE EXCEPTION 'V107 private routine ownership or PUBLIC grant: %',f.name;
        END IF;
    END LOOP;
    IF NOT EXISTS (SELECT 1 FROM public.erasure_gate_catalog_v107) OR EXISTS (
        WITH actual AS (SELECT 'FUNCTION'::text AS object_kind,p.oid::regprocedure::text AS object_name,
       encode(sha256(convert_to(CASE WHEN p.oid='public.audit_erasure_gate_v107()'::regprocedure
           THEN replace(pg_get_functiondef(p.oid),p.prosrc,$v107_audit_original$
BEGIN
    IF TG_TABLE_NAME='chat_execution_cutover_v106' AND NEW.mode='SEALED' THEN
        INSERT INTO public.erasure_gate_audit_v107(event_type,database_login,transaction_id)
        VALUES('CUTOVER_SEALED',session_user,txid_current());
    ELSIF TG_TABLE_NAME='erasure_execution_permits_v106' THEN
        IF NEW.state='REVOKED' THEN
            INSERT INTO public.erasure_gate_audit_v107(event_type,subject_id,database_login,transaction_id)
            VALUES('CANDIDATE_REVOKED',NEW.permit_id,session_user,txid_current());
        END IF;
    END IF;
    RETURN NULL;
END;
$v107_audit_original$)
           WHEN p.oid IN ('public.guard_erasure_review_v105()'::regprocedure, 'public.guard_erasure_hold_v105()'::regprocedure)
           THEN regexp_replace(pg_get_functiondef(p.oid), E'\n SECURITY DEFINER\n', E'\n')
           ELSE pg_get_functiondef(p.oid) END,'UTF8')),'hex') AS digest
FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
WHERE n.nspname='public' AND p.prokind='f' AND p.proname ~ '_v(44|67|86|103|104|105|106|107)$'
UNION ALL
SELECT 'TRIGGER',c.oid::regclass::text||':'||g.tgname,
       encode(sha256(convert_to(pg_get_triggerdef(g.oid,false)||'|'||g.tgenabled::text,'UTF8')),'hex')
FROM pg_trigger g JOIN pg_class c ON c.oid=g.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace
WHERE n.nspname='public' AND NOT g.tgisinternal AND (g.tgname ~ '_v(44|67|86|103|104|105|106|107)(_row)?$' OR g.tgfoid IN
    (SELECT p.oid FROM pg_proc p JOIN pg_namespace pn ON pn.oid=p.pronamespace WHERE pn.nspname='public' AND p.proname ~ '_v(44|67|86|103|104|105|106|107)$'))), expected AS (SELECT object_kind,object_name,digest FROM public.erasure_gate_catalog_v107)
        (SELECT * FROM actual EXCEPT SELECT * FROM expected)
        UNION ALL (SELECT * FROM expected EXCEPT SELECT * FROM actual)
    ) THEN RAISE EXCEPTION 'V107 catalog definition drift'; END IF;
END;
$v107_acl$;


-- Independent pinned inventory for the extra V108 guards (not present in V107 catalogue).
DO $v108_intake_guard_acl$
DECLARE f record; t record; r record;
BEGIN
    FOR f IN SELECT * FROM (VALUES
        ('guard_erasure_request_fence_v108','41cac1775095b9a6db35bbec563c51f3d91592000f417b6aa7e912cc7383b3ce'),
        ('lock_erasure_hold_case_v108','4e098dba66ad09c8ced3bf6ac92044fe747a9fabb829b43721531b552ea7ddda'),
        ('guard_erasure_review_reason_v108','32cef216be9d0e97590079dbb34ce99bf160e7401342b23c96fc7c659c38aff9')
    ) v(name,digest) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_proc p WHERE p.oid=to_regprocedure(format('public.%I()',f.name))
            AND p.proowner='safeai_migrator'::regrole AND NOT p.prosecdef
            AND p.prokind='f' AND p.prorettype='pg_catalog.trigger'::regtype
            AND p.pronargs=0 AND p.provolatile='v' AND NOT p.proisstrict
            AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
            AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
            AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=f.digest)
          OR EXISTS (SELECT 1 FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
            WHERE p.oid=to_regprocedure(format('public.%I()',f.name)) AND a.grantee<>p.proowner) THEN
            RAISE EXCEPTION 'V108 intake guard definition or ACL drift: %',f.name;
        END IF;
        FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),
            ('safeai_knowledge_erasure_worker'),('safeai_chat_erasure_operator'),('safeai_knowledge_erasure_operator')) v(name) LOOP
            IF has_function_privilege(r.name,format('public.%I()',f.name),'EXECUTE') THEN
                RAISE EXCEPTION 'V108 intake guard EXECUTE drift: % %',r.name,f.name;
            END IF;
        END LOOP;
    END LOOP;
    IF (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='public' AND p.proname ~ '_v108$') <> 3 THEN
        RAISE EXCEPTION 'V108 intake guard routine inventory drift';
    END IF;
    FOR t IN SELECT * FROM (VALUES
        ('zz_erasure_request_fence_v108','erasure_requests_v103','guard_erasure_request_fence_v108'),
        ('a0_erasure_hold_case_lock_v108','erasure_review_holds_v105','lock_erasure_hold_case_v108'),
        ('zz_erasure_review_reason_v108','erasure_reviews_v105','guard_erasure_review_reason_v108')
    ) v(name,rel,fn) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_trigger g
            WHERE g.tgrelid=format('public.%I',t.rel)::regclass AND g.tgname=t.name
            AND g.tgfoid=to_regprocedure(format('public.%I()',t.fn))
            AND g.tgtype=23 AND g.tgenabled='A' AND NOT g.tgisinternal
            AND g.tgnargs=0 AND g.tgqual IS NULL AND cardinality(g.tgattr::smallint[])=0
            AND g.tgconstraint=0 AND g.tgoldtable IS NULL AND g.tgnewtable IS NULL) THEN
            RAISE EXCEPTION 'V108 intake guard trigger drift: %',t.name;
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM pg_trigger g JOIN pg_class c ON c.oid=g.tgrelid
        JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND NOT g.tgisinternal AND g.tgname ~ '_v108$') <> 3 THEN
        RAISE EXCEPTION 'V108 intake guard trigger inventory drift';
    END IF;
END;
$v108_intake_guard_acl$;

-- V109 closed event registry and independently provisioned read-only source.
DO $v109_acl$
DECLARE f record; r record; t record; source_role constant text := 'safeai_erasure_authority_source';
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles p WHERE p.rolname=source_role
        AND NOT (p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit)
        AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid))
        OR has_schema_privilege(source_role,'public','CREATE')
        OR NOT has_schema_privilege(source_role,'public','USAGE')
        OR NOT has_database_privilege(source_role,current_database(),'CONNECT')
        OR has_database_privilege(source_role,current_database(),'TEMP,CREATE') THEN
        RAISE EXCEPTION 'V109 unsafe authority source role';
    END IF;
    IF EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f')
          AND (has_table_privilege(source_role,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
            OR has_any_column_privilege(source_role,c.oid,'SELECT,INSERT,UPDATE,REFERENCES'))) THEN
        RAISE EXCEPTION 'V109 authority source has direct relation access';
    END IF;
    IF EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='public' AND p.proowner='safeai_migrator'::regrole AND p.prokind='f'
          AND has_function_privilege(source_role,p.oid,'EXECUTE') IS DISTINCT FROM
              (p.oid='public.observe_execution_authority_v109(uuid,uuid,uuid)'::regprocedure)) THEN
        RAISE EXCEPTION 'V109 unexpected authority source routine access';
    END IF;
    FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),('safeai_knowledge_erasure_worker'),
        ('safeai_chat_erasure_operator'),('safeai_knowledge_erasure_operator'),(source_role)) roles(name) LOOP
        IF has_table_privilege(r.name,'public.erasure_execution_grant_events_v109','SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
            OR has_any_column_privilege(r.name,'public.erasure_execution_grant_events_v109','SELECT,INSERT,UPDATE,REFERENCES') THEN
            RAISE EXCEPTION 'V109 private grant history privilege: %',r.name;
        END IF;
    END LOOP;
    IF EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) x
        WHERE c.oid='public.erasure_execution_grant_events_v109'::regclass AND x.grantee<>c.relowner)
        OR EXISTS (SELECT FROM pg_attribute attr CROSS JOIN LATERAL aclexplode(attr.attacl) x
        WHERE attr.attrelid='public.erasure_execution_grant_events_v109'::regclass) THEN
        RAISE EXCEPTION 'V109 grant history direct ACL drift';
    END IF;
    FOR f IN SELECT * FROM (VALUES
        ('guard_execution_grant_event_v109()',false,'a5b13414492c93f668806e6a557d3fe952b6b4fb974b6b154c92190e7a129520'),
        ('bump_execution_grant_epoch_v109()',false,'ec3bc5493e6bfcf77a397bf42366a6ef45ee1d625346d6bd5316f6ff05d8ced3'),
        ('observe_execution_authority_v109(uuid,uuid,uuid)',true,'55d5fad1b8b4ac80883b6e4ad4b156281ce3d5a26c4aafd32421c5ab983711d2')
    ) routines(signature,definer,digest) LOOP
        IF NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=to_regprocedure('public.'||f.signature)
            AND p.proowner='safeai_migrator'::regrole AND p.prosecdef=f.definer AND p.prokind='f'
            AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
            AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
            AND p.provolatile=CASE WHEN f.definer THEN 's'::"char" ELSE 'v'::"char" END
            AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=f.digest)
            OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
            WHERE p.oid=to_regprocedure('public.'||f.signature) AND x.grantee<>p.proowner
              AND NOT (f.definer AND x.grantee=source_role::regrole AND x.privilege_type='EXECUTE' AND NOT x.is_grantable)) THEN
            RAISE EXCEPTION 'V109 function definition or direct ACL drift: %',f.signature;
        END IF;
        FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),('safeai_knowledge_erasure_worker'),
            ('safeai_chat_erasure_operator'),('safeai_knowledge_erasure_operator'),(source_role)) roles(name) LOOP
            IF has_function_privilege(r.name,'public.'||f.signature,'EXECUTE') IS DISTINCT FROM (f.definer AND r.name=source_role)
               OR has_function_privilege(r.name,'public.'||f.signature,'EXECUTE WITH GRANT OPTION') THEN
                RAISE EXCEPTION 'V109 function effective ACL drift: % %',r.name,f.signature;
            END IF;
        END LOOP;
    END LOOP;
    IF (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='public' AND p.proname ~ '_v109$')<>3 THEN
        RAISE EXCEPTION 'V109 routine inventory drift';
    END IF;
    FOR t IN SELECT * FROM (VALUES
        ('trg_execution_grant_guard_v109','guard_execution_grant_event_v109',31),
        ('trg_execution_grant_truncate_v109','guard_execution_grant_event_v109',34),
        ('trg_execution_grant_epoch_v109','bump_execution_grant_epoch_v109',5)
    ) triggers(name,fn,kind) LOOP
        IF NOT EXISTS (SELECT FROM pg_trigger g WHERE g.tgrelid='public.erasure_execution_grant_events_v109'::regclass
            AND g.tgname=t.name AND g.tgfoid=to_regprocedure('public.'||t.fn||'()') AND g.tgtype=t.kind
            AND g.tgenabled='A' AND NOT g.tgisinternal AND g.tgnargs=0 AND g.tgqual IS NULL AND g.tgconstraint=0) THEN
            RAISE EXCEPTION 'V109 trigger drift: %',t.name;
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM pg_trigger WHERE tgrelid='public.erasure_execution_grant_events_v109'::regclass AND NOT tgisinternal)<>3 THEN
        RAISE EXCEPTION 'V109 trigger inventory drift';
    END IF;
END;
$v109_acl$;

-- V110 catalog generation and trigger integrity. No execution or direct grants.
DO $v110_acl$
DECLARE f record; t record; r record;
BEGIN
    IF NOT EXISTS (SELECT FROM public.erasure_role_catalog_epoch_v110 WHERE singleton AND epoch>0)
        OR (SELECT count(*) FROM public.erasure_role_catalog_epoch_v110)<>1 THEN
        RAISE EXCEPTION 'V110 role catalog epoch missing';
    END IF;
    IF EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) x
        WHERE c.oid='public.erasure_role_catalog_epoch_v110'::regclass AND x.grantee<>c.relowner)
        OR EXISTS (SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) x
            WHERE a.attrelid='public.erasure_role_catalog_epoch_v110'::regclass) THEN
        RAISE EXCEPTION 'V110 epoch direct ACL drift';
    END IF;
    FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),('safeai_knowledge_erasure_worker'),
        ('safeai_chat_erasure_operator'),('safeai_knowledge_erasure_operator'),('safeai_erasure_authority_source')) roles(name) LOOP
        IF has_table_privilege(r.name,'public.erasure_role_catalog_epoch_v110','SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
            OR has_any_column_privilege(r.name,'public.erasure_role_catalog_epoch_v110','SELECT,INSERT,UPDATE,REFERENCES') THEN
            RAISE EXCEPTION 'V110 epoch effective ACL drift: %',r.name;
        END IF;
    END LOOP;
    FOR f IN SELECT * FROM (VALUES
        ('guard_role_catalog_epoch_v110()',false,'0202468289fd0acb7aff4c991cbd70c5fc74e8037a641b3f08ea996fea3e5a79'),
        ('bump_role_catalog_epoch_v110()',true,'46efac7c437eaa785b6e3479ba16f8cd61ef0ca32d7a2954bd7e33439b52ee10')
    ) routines(signature,definer,digest) LOOP
        IF NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=to_regprocedure('public.'||f.signature)
            AND p.proowner='safeai_migrator'::regrole AND p.prosecdef=f.definer AND p.prokind='f'
            AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
            AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp'] AND p.provolatile='v'
            AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=f.digest)
            OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
                WHERE p.oid=to_regprocedure('public.'||f.signature) AND x.grantee<>p.proowner) THEN
            RAISE EXCEPTION 'V110 routine drift: %',f.signature;
        END IF;
    END LOOP;
    FOR t IN SELECT * FROM (VALUES
        ('erasure_role_catalog_epoch_v110','trg_role_catalog_epoch_guard_v110','guard_role_catalog_epoch_v110',31),
        ('erasure_role_catalog_epoch_v110','trg_role_catalog_epoch_truncate_v110','guard_role_catalog_epoch_v110',34),
        ('roles','trg_zz_role_catalog_epoch_v110','bump_role_catalog_epoch_v110',60)
    ) triggers(rel,name,fn,kind) LOOP
        IF NOT EXISTS (SELECT FROM pg_trigger g WHERE g.tgrelid=to_regclass('public.'||t.rel)
            AND g.tgname=t.name AND g.tgfoid=to_regprocedure('public.'||t.fn||'()') AND g.tgtype=t.kind
            AND g.tgenabled='A' AND NOT g.tgisinternal AND g.tgnargs=0 AND g.tgqual IS NULL AND g.tgconstraint=0) THEN
            RAISE EXCEPTION 'V110 trigger drift: %',t.name;
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM pg_trigger g JOIN pg_class c ON c.oid=g.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND NOT g.tgisinternal AND g.tgname ~ '_v110$')<>3
        OR (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname='public' AND p.proname ~ '_v110$')<>2 THEN
        RAISE EXCEPTION 'V110 inventory drift';
    END IF;
END;
$v110_acl$;

SELECT * FROM acl_matrix ORDER BY name;

-- V111 metadata-only source: reject all privilege or definition drift.
DO $v111_acl$
DECLARE source_role constant text := 'safeai_erasure_inventory_source';
    routine constant text := 'public.observe_execution_inventory_v111(uuid,uuid)';
    r record;
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles p WHERE p.rolname=source_role
        AND NOT (p.rolsuper OR p.rolcreatedb OR p.rolcreaterole OR p.rolreplication OR p.rolbypassrls OR p.rolinherit)
        AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=p.oid OR m.roleid=p.oid))
        OR has_database_privilege(source_role,current_database(),'CREATE,TEMP')
        OR NOT has_database_privilege(source_role,current_database(),'CONNECT')
        OR has_schema_privilege(source_role,'public','CREATE')
        OR NOT has_schema_privilege(source_role,'public','USAGE')
        OR has_database_privilege(source_role,current_database(),'CONNECT WITH GRANT OPTION')
        OR has_schema_privilege(source_role,'public','USAGE WITH GRANT OPTION')
        OR EXISTS (SELECT FROM pg_namespace n WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
            AND n.nspname<>'public' AND has_schema_privilege(source_role,n.oid,'USAGE,CREATE'))
        OR EXISTS (SELECT FROM pg_shdepend d WHERE d.refclassid='pg_authid'::regclass
            AND d.refobjid=source_role::regrole AND d.deptype='o')
        OR EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) x
            WHERE x.grantee=source_role::regrole) THEN
        RAISE EXCEPTION 'V111 unsafe inventory role';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=to_regprocedure(routine)
        AND p.proowner='safeai_migrator'::regrole AND p.prosecdef AND p.proretset
        AND p.prokind='f' AND p.provolatile='s' AND NOT p.proisstrict AND NOT p.proleakproof AND p.proparallel='u'
        AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
        AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
        AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')='45aa59689f97be89196098e139afe6cea94478c4513a4f79415e935fd72381eb') THEN
        RAISE EXCEPTION 'V111 function definition drift';
    END IF;
    IF (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='public' AND p.proname ~ '_v111$')<>1
        OR NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=to_regprocedure(routine)
            AND p.prorettype='record'::regtype
            AND p.proargnames=ARRAY['p_request','p_org','request_id','organization_id','owner_id','chat_id',
                'case_version','resource_version','intake_digest','observed_at','message_ids','retrieval_run_ids']
            AND p.proallargtypes=ARRAY['uuid'::regtype::oid,'uuid'::regtype::oid,
                'uuid'::regtype::oid,'uuid'::regtype::oid,'uuid'::regtype::oid,'uuid'::regtype::oid,
                'bigint'::regtype::oid,'bigint'::regtype::oid,'text'::regtype::oid,'timestamptz'::regtype::oid,
                'uuid[]'::regtype::oid,'uuid[]'::regtype::oid]) THEN
        RAISE EXCEPTION 'V111 result contract drift';
    END IF;
    IF EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
        WHERE p.oid=to_regprocedure(routine) AND x.grantee<>p.proowner
          AND NOT (x.grantee=source_role::regrole AND x.privilege_type='EXECUTE' AND NOT x.is_grantable)) THEN
        RAISE EXCEPTION 'V111 direct routine ACL drift';
    END IF;
    IF EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$' AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                (has_table_privilege(source_role,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
          OR has_any_column_privilege(source_role,c.oid,'SELECT,INSERT,UPDATE,REFERENCES')) ELSE false END)
        OR EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$' AND CASE WHEN c.relkind='S' THEN has_sequence_privilege(source_role,c.oid,'USAGE,SELECT,UPDATE') ELSE false END) THEN
        RAISE EXCEPTION 'V111 inventory direct relation access';
    END IF;
    IF EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
        AND (has_function_privilege(source_role,p.oid,'EXECUTE') IS DISTINCT FROM (p.oid=to_regprocedure(routine))
        OR has_function_privilege(source_role,p.oid,'EXECUTE WITH GRANT OPTION'))) THEN
        RAISE EXCEPTION 'V111 unexpected inventory routine access';
    END IF;
    FOR r IN SELECT name FROM (VALUES ('safeai_app'),('safeai_chat_erasure_worker'),('safeai_knowledge_erasure_worker'),
        ('safeai_chat_erasure_operator'),('safeai_knowledge_erasure_operator'),('safeai_erasure_authority_source'),(source_role)) roles(name) LOOP
        IF has_function_privilege(r.name,routine,'EXECUTE') IS DISTINCT FROM (r.name=source_role)
            OR has_function_privilege(r.name,routine,'EXECUTE WITH GRANT OPTION') THEN
            RAISE EXCEPTION 'V111 routine effective ACL drift: %',r.name;
        END IF;
    END LOOP;
END;
$v111_acl$;

-- Only the owner and the application may hold the reviewed table capabilities.
DO $v114_acl$
DECLARE
    t constant regclass := 'public.message_erasure_requests_v114'::regclass;
    f constant regprocedure := 'public.guard_message_request_v114()'::regprocedure;
BEGIN
    LOCK TABLE public.message_erasure_requests_v114 IN SHARE MODE;
    IF current_user<>'safeai_migrator' OR session_user<>current_user
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid=t AND relowner=current_user::regrole AND relkind='r'
                     AND relpersistence='p' AND NOT (relrowsecurity OR relforcerowsecurity OR relispartition))
       OR EXISTS (SELECT FROM pg_inherits WHERE inhparent=t OR inhrelid=t)
       OR EXISTS (SELECT FROM pg_rewrite WHERE ev_class=t)
       OR EXISTS (SELECT FROM pg_constraint WHERE contype='f' AND (conrelid=t OR confrelid=t))
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a WHERE c.oid=t
                  AND a.grantee<>c.relowner AND (a.grantee<>'safeai_app'::regrole OR a.is_grantable
                      OR a.privilege_type NOT IN ('SELECT','INSERT')))
       OR EXISTS (SELECT FROM pg_attribute c CROSS JOIN LATERAL aclexplode(c.attacl) a WHERE c.attrelid=t
                  AND a.grantee<>current_user::regrole AND (a.grantee<>'safeai_app'::regrole OR a.is_grantable
                      OR a.privilege_type<>'UPDATE' OR c.attname NOT IN ('withdraw_key','withdraw_revision','withdrawn_at')))
    THEN RAISE EXCEPTION 'V114 unexpected request table privileges or dependencies'; END IF;
    IF NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=f AND p.proowner=current_user::regrole
                   AND NOT p.prosecdef AND p.prorettype='trigger'::regtype
                   AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
                   AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
                   AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')='42dad86801754ebe368c45a0ac7d7752543fd9de2ddd8bbc490c7420ef61201a'
                   AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
                                   WHERE a.grantee<>p.proowner))
       OR (SELECT count(*) FROM pg_trigger WHERE tgrelid=t)<>2
       OR (SELECT count(*) FROM pg_trigger WHERE tgrelid=t AND tgfoid=f AND tgenabled='O'
             AND NOT tgisinternal AND tgqual IS NULL AND tgnargs=0 AND tgattr=''::int2vector
             AND ((tgname='guard_message_request_v114' AND tgtype=31)
               OR (tgname='no_truncate_message_requests_v114' AND tgtype=34)))<>2
    THEN RAISE EXCEPTION 'V114 unexpected request transition guard'; END IF;
END
$v114_acl$;

-- Recreate the reviewed shape in a separate namespace. Include index predicates,
-- sort order and immediate uniqueness so a dropped or broadened partial index blocks startup.
DO $shape114$
DECLARE drift boolean;
BEGIN
    CREATE TEMP TABLE pg_temp.message_erasure_requests_v114 (
        id uuid PRIMARY KEY,
        organization_id uuid NOT NULL,
        owner_id uuid NOT NULL,
        chat_id uuid NOT NULL,
        message_id uuid NOT NULL,
        scope text NOT NULL CHECK (scope IN ('MESSAGE_CONTENT','AI_RESPONSE_CONTENT')),
        submit_key uuid NOT NULL,
        submit_revision text NOT NULL CHECK (submit_revision COLLATE "C" ~ '^[0-9a-f]{64}$'),
        created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
        withdraw_key uuid,
        withdraw_revision text CHECK (withdraw_revision COLLATE "C" ~ '^[0-9a-f]{64}$'),
        withdrawn_at timestamptz CHECK (isfinite(withdrawn_at) AND withdrawn_at>=created_at),
        CONSTRAINT ck_message_request_ids_v114 CHECK (
            NOT ('00000000-0000-0000-0000-000000000000'::uuid =
                 ANY(ARRAY[id,organization_id,owner_id,chat_id,message_id,submit_key,coalesce(withdraw_key,submit_key)]))),
        CONSTRAINT ck_message_request_withdrawal_v114 CHECK (num_nonnulls(withdraw_key,withdraw_revision,withdrawn_at) IN (0,3)),
        CONSTRAINT uq_message_request_submit_v114 UNIQUE (organization_id,owner_id,submit_key),
        CONSTRAINT uq_message_request_withdraw_v114 UNIQUE (organization_id,owner_id,withdraw_key)
    ) ON COMMIT DROP;
    CREATE UNIQUE INDEX uq_message_request_active_v114 ON pg_temp.message_erasure_requests_v114
        (organization_id,owner_id,chat_id,message_id) WHERE withdrawn_at IS NULL;
    CREATE INDEX ix_message_request_history_v114 ON pg_temp.message_erasure_requests_v114
        (organization_id,owner_id,chat_id,message_id,created_at DESC,id DESC);

    WITH relations(side,rel) AS (
        VALUES ('actual','public.message_erasure_requests_v114'::regclass),
               ('expected','pg_temp.message_erasure_requests_v114'::regclass)
    ), items AS (
        SELECT r.side, jsonb_build_array('column',a.attnum,a.attname,a.atttypid,a.atttypmod,a.attnotnull,
            a.attidentity,a.attgenerated,a.attisdropped,a.attcollation,pg_get_expr(d.adbin,d.adrelid)) AS item
        FROM relations r JOIN pg_attribute a ON a.attrelid=r.rel AND a.attnum>0
        LEFT JOIN pg_attrdef d ON d.adrelid=a.attrelid AND d.adnum=a.attnum
        UNION ALL
        SELECT r.side, jsonb_build_array('constraint',c.conname,c.contype,c.convalidated,c.condeferrable,
            c.condeferred,c.conkey,pg_get_expr(c.conbin,c.conrelid))
        FROM relations r JOIN pg_constraint c ON c.conrelid=r.rel
        UNION ALL
        SELECT r.side, jsonb_build_array('index',c.relname,c.relam,i.indisunique,i.indisprimary,
            i.indisvalid,i.indisready,i.indislive,i.indimmediate,i.indnullsnotdistinct,
            i.indkey::text,i.indoption::text,i.indclass::text,i.indcollation::text,i.indnkeyatts,i.indnatts,
            pg_get_expr(i.indpred,i.indrelid),pg_get_expr(i.indexprs,i.indrelid))
        FROM relations r JOIN pg_index i ON i.indrelid=r.rel JOIN pg_class c ON c.oid=i.indexrelid
    )
    SELECT EXISTS (
        (SELECT item FROM items WHERE side='actual' EXCEPT ALL SELECT item FROM items WHERE side='expected')
        UNION ALL
        (SELECT item FROM items WHERE side='expected' EXCEPT ALL SELECT item FROM items WHERE side='actual')
    ) INTO drift;
    IF drift THEN RAISE EXCEPTION 'V114 request catalog mismatch'; END IF;
END
$shape114$;

-- V113. The issuer and executor remain offline. No runtime privileges.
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
