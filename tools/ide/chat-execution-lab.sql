-- IntelliJ IDEA DDL data source only. Never execute in a database or add to Flyway.
-- Exact table definitions from ChatExecutionV106MigrationIT.exerciseReplayFence.
-- The integration test creates these tables in its own disposable PostgreSQL.

CREATE TABLE public.lab_replay_slot (
    permit_id uuid PRIMARY KEY REFERENCES public.erasure_execution_permits_v106(permit_id),
    organization_id uuid NOT NULL, request_id uuid NOT NULL, chat_id uuid NOT NULL,
    resource_version bigint NOT NULL, UNIQUE(organization_id,request_id),
    UNIQUE(organization_id,chat_id,resource_version));

CREATE TABLE public.lab_receipt_obligations (
    permit_id uuid PRIMARY KEY REFERENCES public.lab_replay_slot(permit_id),
    request_id uuid UNIQUE NOT NULL,
    obligations text NOT NULL CHECK (obligations='ORIGINAL_RETAINED,BACKUP_UNKNOWN,HOLD_UNKNOWN,PROVIDER_UNKNOWN'),
    signature bytea CHECK (octet_length(signature)=64));

CREATE TABLE public.lab_execution_target (
    chat_id uuid PRIMARY KEY, organization_id uuid NOT NULL, owner_id uuid NOT NULL,
    resource_version bigint NOT NULL, content text NOT NULL,
    applied_permit uuid UNIQUE REFERENCES public.lab_replay_slot(permit_id));
