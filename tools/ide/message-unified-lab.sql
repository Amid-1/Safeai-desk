-- Generated PostgreSQL 16 IDE model only. Never execute, deploy or add to Flyway.
-- Verify with python3 -B tools/ide/check-message-unified-lab.py
-- Standalone virtual catalog for the message JDBC readers and worker test.
-- The two schemas belong to separate disposable databases at runtime.
-- Only names and types needed for the worker's join and table lock are shown
-- for chat_messages (V1, V3) and chat_retention_holds_v86 (V86).
CREATE SCHEMA step_up_lab;

CREATE TABLE public.chat_messages (
    id uuid,
    session_id uuid,
    content text,
    organization_id uuid
);

CREATE TABLE public.chat_retention_holds_v86 (
    id uuid
);

-- Both complete R3b table definitions from V112 and V113, including the row type.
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
    CONSTRAINT message_identity_r3b UNIQUE (operation_id,permit_id,tenant_id,chat_id,message_id,scope),
    CHECK (token_version>=0 AND auth_version>=0 AND policy_version>=0 AND authority_epoch>=0 AND holds_epoch>=0),
    CHECK ('00000000-0000-0000-0000-000000000000'::uuid NOT IN
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id)),
    CHECK (isfinite(issued_at) AND isfinite(expires_at) AND expires_at>issued_at
        AND expires_at<=issued_at+interval '5 minutes'),
    deployment_id uuid NOT NULL,
    request_id uuid NOT NULL UNIQUE,
    case_id uuid NOT NULL,
    reviewer_id uuid NOT NULL,
    approver_id uuid NOT NULL,
    case_version bigint NOT NULL,
    review_version bigint NOT NULL,
    reviewer_token_version bigint NOT NULL,
    approver_token_version bigint NOT NULL,
    intake_digest bytea NOT NULL,
    manifest_digest bytea NOT NULL,
    evidence_digest bytea NOT NULL,
    trust_revision bigint NOT NULL,
    trust_digest bytea NOT NULL,
    signing_key_id text NOT NULL,
    identity_nonce uuid NOT NULL UNIQUE,
    manifest_nonce uuid NOT NULL UNIQUE,
    decision_nonce uuid NOT NULL UNIQUE,
    permit_nonce uuid NOT NULL UNIQUE,
    permit_signature bytea NOT NULL,
    permit_digest bytea NOT NULL UNIQUE,
    CONSTRAINT message_signed_ids_r3b CHECK (
        array_position(ARRAY[deployment_id,request_id,case_id,reviewer_id,approver_id,
            identity_nonce,manifest_nonce,decision_nonce,permit_nonce],
            '00000000-0000-0000-0000-000000000000'::uuid) IS NULL),
    CONSTRAINT message_signed_actors_r3b CHECK (
        owner_id<>reviewer_id AND owner_id<>approver_id AND reviewer_id<>approver_id),
    CONSTRAINT message_signed_versions_r3b CHECK (
        LEAST(case_version,review_version,reviewer_token_version,approver_token_version)>=0
        AND trust_revision>0),
    CONSTRAINT message_signed_digests_r3b CHECK (
        ARRAY[octet_length(intake_digest),octet_length(manifest_digest),octet_length(evidence_digest),
              octet_length(trust_digest),octet_length(permit_digest),octet_length(permit_signature)]
        =ARRAY[32,32,32,32,32,64]),
    CONSTRAINT message_signing_key_id_r3b CHECK (
        signing_key_id COLLATE "C" ~ '^[A-Za-z0-9._-]{1,64}$'),
    CONSTRAINT message_proof_nonces_r3b CHECK (
        identity_nonce<>manifest_nonce AND identity_nonce<>decision_nonce AND identity_nonce<>permit_nonce
        AND manifest_nonce<>decision_nonce AND manifest_nonce<>permit_nonce AND decision_nonce<>permit_nonce),
    CONSTRAINT message_signed_binding_r3b UNIQUE
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
);

CREATE TABLE public.message_journal_r3b (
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
        REFERENCES public.message_admission_r3b(operation_id,permit_id,tenant_id,chat_id,message_id,scope)
        ON UPDATE RESTRICT ON DELETE RESTRICT,
    owner_id uuid NOT NULL,
    request_id uuid NOT NULL UNIQUE,
    permit_digest bytea NOT NULL UNIQUE,
    CONSTRAINT message_journal_finite_time_r3b CHECK (isfinite(recorded_at)),
    CONSTRAINT journal_signed_admission_r3b FOREIGN KEY
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
        REFERENCES public.message_admission_r3b
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
        ON UPDATE RESTRICT ON DELETE RESTRICT
);

-- Throwing stubs for JDBC resolution only. No runtime logic or grants.
CREATE FUNCTION step_up_lab.read_message_pair(p_operation uuid,p_context text)
RETURNS TABLE(operation_id uuid,context_digest text,tenant uuid,owner_id uuid,approver_id uuid,issuer text,
    registry_epoch bigint,owner_event uuid,owner_subject uuid,owner_binding uuid,owner_nonce text,
    owner_token text,owner_auth timestamptz,approver_event uuid,approver_subject uuid,approver_binding uuid,
    approver_nonce text,approver_token text,approver_auth timestamptz,consumed_at timestamptz,
    valid_until timestamptz)
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_operation, p_context;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION public.observe_message_resource_lab(p_tenant uuid,p_chat uuid,p_message uuid,p_scope text)
RETURNS TABLE(tenant_id uuid,owner_id uuid,chat_id uuid,message_id uuid,scope text,
    chat_version bigint,owner_token_version bigint,auth_version bigint,policy_version bigint,
    authority_epoch bigint,holds_epoch bigint,role_catalog_epoch bigint,
    reply_to uuid,replies bigint,turns bigint,retrievals bigint,unmasked_queries bigint,
    passports bigint,citations bigint,provider_reference boolean,resource_digest text,observed_at timestamptz)
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_tenant, p_chat, p_message, p_scope;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION public.observe_message_review_lab(p_operation uuid)
RETURNS TABLE(deployment_id uuid,operation_id uuid,request_id uuid,case_id uuid,tenant_id uuid,
    owner_id uuid,chat_id uuid,message_id uuid,scope text,reviewer_id uuid,approver_id uuid,
    case_version bigint,chat_version bigint,review_version bigint,owner_token_version bigint,
    reviewer_token_version bigint,approver_token_version bigint,auth_version bigint,policy_version bigint,
    authority_epoch bigint,holds_epoch bigint,intake_digest text,manifest_digest text,evidence_digest text,
    permit_id uuid,resource_digest text,role_catalog_epoch bigint,approved_at timestamptz,
    observed_at timestamptz,expires_at timestamptz)
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_operation;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION public.message_candidate_lab(p_apply boolean,p_expected public.message_admission_r3b)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_apply, p_expected;
    RAISE EXCEPTION 'IDE model only';
END;
$$;
