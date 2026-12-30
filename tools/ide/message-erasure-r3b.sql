-- GENERATED IDE-ONLY DDL overlay for V112 + V113 (PostgreSQL 16).
-- Verify: python3 -B tools/ide/check-message-erasure-r3b.py
-- Never execute, deploy, migrate or use as an ACL/security model.
-- public comes from the authoritative backend source; no duplicate public tables.
-- pg_temp here is a virtual IDE schema, not a persistent PostgreSQL schema.
-- PostgreSQL reserves pg_* schema names; this declaration is for IDE parsing only.
-- The real $shape113$ uses session-local TEMP tables with ON COMMIT DROP.
-- Columns, defaults and constraints mirror the reviewed reference only.

CREATE SCHEMA pg_temp;

CREATE TABLE pg_temp.message_admission_r3b (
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

CREATE TABLE pg_temp.message_journal_r3b (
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
        ON UPDATE RESTRICT ON DELETE RESTRICT,
    owner_id uuid NOT NULL,
    request_id uuid NOT NULL UNIQUE,
    permit_digest bytea NOT NULL UNIQUE,
    CONSTRAINT message_journal_finite_time_r3b CHECK (isfinite(recorded_at)),
    CONSTRAINT journal_signed_admission_r3b FOREIGN KEY
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
        REFERENCES pg_temp.message_admission_r3b
        (operation_id,permit_id,tenant_id,owner_id,chat_id,message_id,scope,request_id,permit_digest)
        ON UPDATE RESTRICT ON DELETE RESTRICT
);
