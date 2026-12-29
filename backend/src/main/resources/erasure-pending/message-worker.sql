DO $guard$
BEGIN
    IF current_user <> 'safeai_migrator' OR session_user <> current_user
       OR current_database() <> 'safeai_v106_disposable' THEN
        RAISE EXCEPTION 'Pending R3b migration requires the disposable acceptance database';
    END IF;
END $guard$;
-- Pending migration. Run transactionally on a disposable V111 database only.
-- No issuer, scheduler, runtime grant or alternate path for a SEALED deployment.
CREATE TABLE public.message_admission_r3b (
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
    CHECK (isfinite(issued_at) AND isfinite(expires_at) AND expires_at>issued_at
        AND expires_at<=issued_at+interval '5 minutes')
);
CREATE TABLE public.message_journal_r3b (
    operation_id uuid PRIMARY KEY REFERENCES public.message_admission_r3b(operation_id),
    permit_id uuid NOT NULL UNIQUE,
    tenant_id uuid NOT NULL,
    chat_id uuid NOT NULL,
    message_id uuid NOT NULL UNIQUE,
    scope text NOT NULL,
    execution_tx xid8 NOT NULL DEFAULT pg_current_xact_id(),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    outcome text NOT NULL DEFAULT 'LOCAL_CONTENT_MASKED' CHECK (outcome='LOCAL_CONTENT_MASKED')
);
REVOKE ALL ON public.message_admission_r3b,public.message_journal_r3b
    FROM PUBLIC,safeai_app,safeai_chat_erasure_worker;

-- Keep the V86 exception. The second branch is only reachable inside the migrator-owned
-- definer function for the exact journal row written by this transaction.
CREATE OR REPLACE FUNCTION public.guard_completed_chat_message_update_v67()
RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF OLD.status='COMPLETED' THEN
        IF NEW.content='[СОДЕРЖИМОЕ УДАЛЕНО]' AND OLD.content IS DISTINCT FROM NEW.content
           AND (to_jsonb(NEW)-'content')=(to_jsonb(OLD)-'content') THEN
            IF public.chat_erasure_authorized_v86(OLD.session_id) IS TRUE THEN RETURN NEW; END IF;
            IF session_user='safeai_chat_erasure_worker' AND current_user='safeai_migrator' THEN
                IF EXISTS (SELECT FROM public.message_journal_r3b j
                    WHERE j.execution_tx=pg_current_xact_id() AND j.message_id=OLD.id
                    AND j.chat_id=OLD.session_id AND j.tenant_id=OLD.organization_id
                    AND ((j.scope='MESSAGE_CONTENT' AND OLD.role='USER')
                     OR (j.scope='AI_RESPONSE_CONTENT' AND OLD.role='ASSISTANT'))) THEN RETURN NEW; END IF;
            END IF;
        END IF;
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='V67 completed chat message evidence is immutable';
    END IF;
    RETURN NEW;
END $$;

CREATE FUNCTION public.apply_message_r3b(op uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp
SET lock_timeout='2s' AS $$
DECLARE a public.message_admission_r3b%ROWTYPE;
BEGIN
    IF session_user<>'safeai_chat_erasure_worker' OR current_user<>'safeai_migrator'
       OR current_setting('transaction_isolation')<>'read committed' THEN RETURN false; END IF;
    SELECT * INTO a FROM public.message_admission_r3b WHERE operation_id=op AND NOT revoked FOR UPDATE;
    IF NOT FOUND OR a.issued_at>clock_timestamp() OR a.expires_at<=clock_timestamp()
       OR EXISTS (SELECT FROM public.message_journal_r3b WHERE message_id=a.message_id) THEN RETURN false; END IF;
    PERFORM 1 FROM public.users u JOIN public.organizations o ON o.id=u.organization_id
        JOIN public.user_roles ur ON ur.user_id=u.id JOIN public.roles r ON r.id=ur.role_id
        WHERE u.id=a.owner_id AND o.id=a.tenant_id AND u.enabled AND o.enabled
          AND u.token_version=a.token_version AND o.auth_version=a.auth_version
          AND r.name IN ('ADMIN','USER') AND NOT EXISTS (SELECT FROM public.user_roles x
            JOIN public.roles y ON y.id=x.role_id WHERE x.user_id=u.id AND y.name='SUPER_ADMIN')
        FOR SHARE OF u,o,ur,r;
    IF NOT FOUND THEN RETURN false; END IF;
    PERFORM 1 FROM public.chat_sessions WHERE id=a.chat_id AND organization_id=a.tenant_id
        AND user_id=a.owner_id AND version=a.chat_version AND archived_at IS NULL
        AND erasure_state='AVAILABLE' FOR UPDATE;
    IF NOT FOUND THEN RETURN false; END IF;
    PERFORM 1 FROM public.chat_execution_cutover_v106 WHERE singleton AND mode='LEGACY_COMPATIBILITY' FOR SHARE;
    IF NOT FOUND THEN RETURN false; END IF;
    PERFORM 1 FROM public.platform_erasure_policy_v102 WHERE singleton AND chat_allowed
        AND version=a.policy_version FOR SHARE;
    IF NOT FOUND THEN RETURN false; END IF;
    PERFORM 1 FROM public.erasure_execution_epochs_v106 WHERE singleton AND authority_epoch=a.authority_epoch
        AND all_holds_epoch=a.holds_epoch FOR SHARE;
    IF NOT FOUND OR public.chat_has_active_execution_v86(a.chat_id) IS NOT FALSE
       OR EXISTS (SELECT FROM public.chat_turns WHERE session_id=a.chat_id
            AND (state NOT IN ('FAILED','SUCCEEDED') OR outcome_ambiguous IS NOT FALSE))
       OR EXISTS (SELECT FROM public.chat_retention_holds_v86 WHERE chat_id=a.chat_id AND released_at IS NULL)
       OR EXISTS (SELECT FROM public.erasure_review_holds_v105 h JOIN public.erasure_requests_v103 q
            ON q.id=h.request_id WHERE q.resource_type='CHAT' AND q.resource_id=a.chat_id AND h.released_at IS NULL)
       OR EXISTS (SELECT FROM public.chat_erasure_operations_v86 WHERE chat_id=a.chat_id AND state<>'CANCELLED')
       THEN RETURN false; END IF;
    PERFORM 1 FROM public.chat_messages m WHERE m.id=a.message_id AND m.organization_id=a.tenant_id
        AND m.session_id=a.chat_id AND m.status='COMPLETED' AND m.content<>'[СОДЕРЖИМОЕ УДАЛЕНО]'
        AND ((a.scope='MESSAGE_CONTENT' AND m.role='USER' AND m.reply_to_message_id IS NULL)
          OR (a.scope='AI_RESPONSE_CONTENT' AND m.role='ASSISTANT' AND EXISTS (
            SELECT FROM public.chat_messages q WHERE q.id=m.reply_to_message_id AND q.role='USER'
              AND q.session_id=a.chat_id AND q.organization_id=a.tenant_id))) FOR UPDATE OF m;
    IF NOT FOUND OR a.expires_at<=clock_timestamp() THEN RETURN false; END IF;
    INSERT INTO public.message_journal_r3b(operation_id,permit_id,tenant_id,chat_id,message_id,scope)
        VALUES(op,a.permit_id,a.tenant_id,a.chat_id,a.message_id,a.scope);
    UPDATE public.chat_messages SET content='[СОДЕРЖИМОЕ УДАЛЕНО]'
        WHERE id=a.message_id AND session_id=a.chat_id AND organization_id=a.tenant_id;
    IF NOT FOUND OR a.expires_at<=clock_timestamp() THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='MESSAGE_ERASURE_ABORTED';
    END IF;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION public.apply_message_r3b(uuid) FROM PUBLIC,safeai_app,safeai_chat_erasure_worker;

CREATE FUNCTION public.reject_message_journal_change_r3b() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='MESSAGE_JOURNAL_IMMUTABLE';
END $$;
CREATE TRIGGER immutable_message_journal_r3b BEFORE UPDATE OR DELETE OR TRUNCATE
ON public.message_journal_r3b FOR EACH STATEMENT
EXECUTE FUNCTION public.reject_message_journal_change_r3b();
REVOKE ALL ON FUNCTION public.reject_message_journal_change_r3b() FROM PUBLIC;
