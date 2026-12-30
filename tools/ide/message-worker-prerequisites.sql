-- IDE only. Never execute, deploy or include in Flyway.
-- Supplement the Backend V113 catalog for message-unified-worker.sql only.
-- Tables from message-review-source.sql. Function signature from message-worker.sql.

CREATE TABLE public.message_review_cases_lab (
    operation_id uuid PRIMARY KEY, deployment_id uuid NOT NULL, request_id uuid NOT NULL UNIQUE,
    case_id uuid NOT NULL UNIQUE, permit_id uuid NOT NULL UNIQUE,
    tenant_id uuid NOT NULL, owner_id uuid NOT NULL, chat_id uuid NOT NULL, message_id uuid NOT NULL,
    scope text NOT NULL CHECK (scope IN ('MESSAGE_CONTENT','AI_RESPONSE_CONTENT')),
    reviewer_id uuid NOT NULL, approver_id uuid NOT NULL,
    case_version bigint NOT NULL, chat_version bigint NOT NULL, review_version bigint NOT NULL,
    owner_token_version bigint NOT NULL, reviewer_token_version bigint NOT NULL, approver_token_version bigint NOT NULL,
    auth_version bigint NOT NULL, policy_version bigint NOT NULL, authority_epoch bigint NOT NULL,
    holds_epoch bigint NOT NULL, role_catalog_epoch bigint NOT NULL CHECK (role_catalog_epoch>0),
    intake_digest text COLLATE "C" NOT NULL CHECK (intake_digest~'^[0-9a-f]{64}$'),
    manifest_digest text COLLATE "C" NOT NULL CHECK (manifest_digest~'^[0-9a-f]{64}$'),
    evidence_digest text COLLATE "C" NOT NULL CHECK (evidence_digest~'^[0-9a-f]{64}$'),
    resource_digest text COLLATE "C" NOT NULL CHECK (resource_digest~'^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (isfinite(created_at)),
    CHECK ('00000000-0000-0000-0000-000000000000'::uuid NOT IN
        (deployment_id,operation_id,request_id,case_id,permit_id,tenant_id,owner_id,chat_id,message_id,reviewer_id,approver_id)),
    CHECK (owner_id<>reviewer_id AND owner_id<>approver_id AND reviewer_id<>approver_id),
    CHECK (least(case_version,chat_version,review_version,owner_token_version,reviewer_token_version,
        approver_token_version,auth_version,policy_version,authority_epoch,holds_epoch)>=0)
);

CREATE TABLE public.message_review_grants_lab (
    operation_id uuid PRIMARY KEY REFERENCES public.message_review_cases_lab(operation_id),
    grant_id uuid NOT NULL UNIQUE, approver_id uuid NOT NULL, operator_id uuid NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(), expires_at timestamptz NOT NULL,
    CHECK (operator_id<>approver_id AND '00000000-0000-0000-0000-000000000000'::uuid NOT IN
        (grant_id,approver_id,operator_id)),
    CHECK (isfinite(recorded_at) AND isfinite(expires_at) AND recorded_at<expires_at
        AND expires_at<=recorded_at+interval '5 minutes')
);

CREATE TABLE public.message_review_decisions_lab (
    operation_id uuid NOT NULL REFERENCES public.message_review_cases_lab(operation_id),
    purpose text NOT NULL CHECK (purpose IN ('REVIEW','APPROVAL')),
    actor_id uuid NOT NULL, proof_id uuid NOT NULL UNIQUE, accepted boolean NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(recorded_at)),
    CHECK ('00000000-0000-0000-0000-000000000000'::uuid NOT IN (actor_id,proof_id)),
    PRIMARY KEY (operation_id,purpose), UNIQUE (operation_id,actor_id)
);

CREATE TABLE public.message_review_revocations_lab (
    operation_id uuid PRIMARY KEY REFERENCES public.message_review_cases_lab(operation_id),
    revoked_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(revoked_at))
);

CREATE FUNCTION public.apply_message_r3b(op uuid) RETURNS boolean
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM op;
    RAISE EXCEPTION 'IDE model only';
END;
$$;
