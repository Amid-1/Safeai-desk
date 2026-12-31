-- SafeAI-Desk/tools/ide/account-v118-lab.sql
-- Только модель IntelliJ для PostgreSQL 16. Не выполнять в БД. Функции заменены заглушками.
CREATE TABLE public.chat_messages (
    session_id uuid
);
CREATE TABLE public.chat_retention_holds_v86 (
    organization_id uuid,
    released_at timestamp with time zone
);
CREATE TABLE public.chat_sessions (
    id uuid,
    user_id uuid,
    organization_id uuid
);
CREATE TABLE public.chat_turns (
    session_id uuid,
    state text,
    outcome_ambiguous boolean
);
CREATE TABLE public.erasure_execution_epochs_v106 (
    singleton boolean,
    authority_epoch bigint,
    all_holds_epoch bigint
);
CREATE TABLE public.erasure_requests_v103 (
    id uuid,
    organization_id uuid,
    resource_type text,
    operation text,
    scope text,
    state text,
    requested_by_user_id uuid,
    resource_id uuid,
    expected_resource_version bigint
);
CREATE TABLE public.erasure_review_authorities_v105 (
    organization_id uuid,
    user_id uuid,
    authority text,
    enabled boolean
);
CREATE TABLE public.erasure_review_events_v105 (
    request_id uuid,
    organization_id uuid,
    actor_user_id uuid,
    review_version bigint,
    event_code text
);
CREATE TABLE public.erasure_review_holds_v105 (
    organization_id uuid,
    released_at timestamp with time zone
);
CREATE TABLE public.erasure_reviews_v105 (
    request_id uuid,
    organization_id uuid,
    requester_user_id uuid,
    updated_by_user_id uuid,
    review_version bigint,
    hold_revision bigint,
    review_state text,
    last_event_code text
);
CREATE TABLE public.flyway_schema_history (
    version text,
    success boolean,
    installed_by text,
    checksum integer,
    script text
);
CREATE TABLE public.historical_link (
    principal uuid
);
CREATE TABLE public.knowledge_answer_citations (
    answer_passport_id uuid,
    organization_id uuid
);
CREATE TABLE public.knowledge_answer_passports (
    user_id uuid,
    id uuid DEFAULT gen_random_uuid(),
    organization_id uuid
);
CREATE TABLE public.knowledge_base_memberships (
    id uuid DEFAULT gen_random_uuid(),
    organization_id uuid,
    knowledge_base_id uuid,
    user_id uuid,
    access_level text,
    version bigint DEFAULT 0,
    updated_at timestamp with time zone
);
CREATE TABLE public.knowledge_bases (
    id uuid NOT NULL,
    organization_id uuid,
    lifecycle_state text,
    version bigint,
    created_by_user_id uuid
);
CREATE TABLE public.knowledge_document_chunks (
    document_version_id uuid,
    organization_id uuid
);
CREATE TABLE public.knowledge_document_versions (
    id uuid,
    organization_id uuid,
    created_by_user_id uuid
);
CREATE TABLE public.knowledge_rag_execution_permits_v85 (
    retrieval_run_id uuid,
    organization_id uuid,
    state text
);
CREATE TABLE public.knowledge_retrieval_hits (
    retrieval_run_id uuid,
    organization_id uuid
);
CREATE TABLE public.knowledge_retrieval_runs (
    id uuid,
    user_id uuid,
    organization_id uuid
);
CREATE TABLE public.organizations (
    id uuid NOT NULL,
    enabled boolean,
    auth_version bigint
);
CREATE TABLE public.refresh_tokens (
    id uuid,
    user_id uuid,
    revoked_at timestamp with time zone,
    revocation_reason text
);
CREATE TABLE public.roles (
    id uuid,
    name text
);
CREATE TABLE public.usage_export_jobs (
    owner_id uuid,
    user_id uuid,
    state text
);
CREATE TABLE public.user_roles (
    user_id uuid,
    role_id uuid
);
CREATE TABLE public.users (
    id uuid NOT NULL,
    organization_id uuid,
    enabled boolean,
    version bigint,
    token_version bigint,
    updated_at timestamp with time zone
);
