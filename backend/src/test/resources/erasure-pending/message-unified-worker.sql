-- Disposable integration only. Never install on a runtime, CI deployment or shared cluster.
DO $guard$
BEGIN
    IF current_database()<>'safeai_message_source_disposable' OR current_user<>'safeai_migrator'
       OR session_user<>current_user OR current_setting('server_version_num')::int/10000<>16
       OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='113' AND success)
       OR EXISTS (SELECT FROM public.message_admission_r3b)
       OR EXISTS (SELECT FROM public.message_journal_r3b)
       OR has_function_privilege('safeai_chat_erasure_worker','public.apply_message_r3b(uuid)','EXECUTE')
    THEN RAISE EXCEPTION 'Invalid disposable worker bootstrap'; END IF;
END $guard$;

-- Both calls must run inside one transaction. Heavy NOWAIT locks are intentionally lab-only.
-- Compare the complete independently verified admission, including signature, times and nonces.
CREATE FUNCTION public.message_candidate_lab(p_apply boolean,p_expected public.message_admission_r3b)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp
SET lock_timeout='1s' AS $worker$
DECLARE
    actual public.message_admission_r3b%ROWTYPE;
BEGIN
    IF current_database()<>'safeai_message_source_disposable' OR current_user<>'safeai_migrator'
       OR session_user<>'safeai_chat_erasure_worker' OR p_apply IS NULL OR p_expected IS NULL
       OR current_setting('transaction_isolation')<>'read committed'
       OR current_setting('fsync')<>'on' OR current_setting('full_page_writes')<>'on'
       OR current_setting('synchronous_commit')<>'on'
       OR p_expected.scope IS DISTINCT FROM 'MESSAGE_CONTENT' THEN RETURN false; END IF;
    LOCK TABLE public.organizations, public.users, public.user_roles, public.roles,
        public.chat_sessions, public.chat_messages, public.chat_turns, public.chat_retention_holds_v86,
        public.chat_erasure_operations_v86, public.erasure_review_authorities_v105,
        public.erasure_review_holds_v105, public.erasure_requests_v103,
        public.platform_erasure_policy_v102, public.erasure_execution_epochs_v106,
        public.chat_execution_cutover_v106, public.erasure_role_catalog_epoch_v110,
        public.knowledge_retrieval_runs, public.knowledge_answer_passports, public.knowledge_answer_citations,
        public.message_review_cases_lab, public.message_review_grants_lab,
        public.message_review_decisions_lab, public.message_review_revocations_lab
        IN SHARE MODE NOWAIT;
    SELECT * INTO actual FROM ONLY public.message_admission_r3b
        WHERE operation_id=p_expected.operation_id FOR UPDATE NOWAIT;
    IF NOT FOUND OR actual IS DISTINCT FROM p_expected OR actual.revoked
       OR actual.issued_at>clock_timestamp() OR actual.expires_at<=clock_timestamp()
       OR EXISTS (SELECT FROM public.message_journal_r3b WHERE message_id=actual.message_id)
       OR NOT EXISTS (SELECT FROM public.message_review_cases_lab c
          JOIN public.message_review_grants_lab g USING(operation_id)
          WHERE c.operation_id=actual.operation_id AND c.permit_id=actual.permit_id
            AND c.message_id=actual.message_id AND c.request_id=actual.request_id
            AND g.approver_id=actual.approver_id AND g.expires_at>=actual.expires_at)
       OR EXISTS (SELECT FROM public.message_review_revocations_lab WHERE operation_id=actual.operation_id)
       THEN RETURN false; END IF;
    IF p_apply THEN RETURN public.apply_message_r3b(actual.operation_id); END IF;
    RETURN true;
END $worker$;
REVOKE ALL ON FUNCTION public.message_candidate_lab(boolean,public.message_admission_r3b)
    FROM PUBLIC,safeai_app,safeai_knowledge_erasure_worker;
GRANT EXECUTE ON FUNCTION public.message_candidate_lab(boolean,public.message_admission_r3b)
    TO safeai_chat_erasure_worker;
GRANT SELECT(operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest,outcome)
    ON public.message_journal_r3b TO safeai_message_receipt_reader_lab;
