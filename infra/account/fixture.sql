-- SafeAI-Desk/infra/account/fixture.sql
-- Тестовые проекции. Только внутри нового кластера на loopback.
CREATE ROLE safeai_migrator NOINHERIT;
GRANT CREATE ON SCHEMA public TO safeai_migrator;
SET SESSION AUTHORIZATION safeai_migrator;
CREATE TABLE flyway_schema_history(version text,success boolean,installed_by text,checksum int,script text);
INSERT INTO flyway_schema_history VALUES('117',true,current_user,1204231153,'V117__knowledge_signed_execution.sql');
CREATE TABLE organizations(id uuid PRIMARY KEY,enabled boolean,auth_version bigint);
CREATE TABLE users(id uuid PRIMARY KEY,organization_id uuid,enabled boolean,version bigint,token_version bigint,updated_at timestamptz);
CREATE TABLE roles(id uuid,name text);
CREATE TABLE user_roles(user_id uuid,role_id uuid);
CREATE TABLE refresh_tokens(id uuid,user_id uuid,revoked_at timestamptz,revocation_reason text);
CREATE TABLE knowledge_bases(id uuid PRIMARY KEY,organization_id uuid,lifecycle_state text,version bigint,created_by_user_id uuid);
CREATE TABLE knowledge_base_memberships(id uuid DEFAULT gen_random_uuid(),organization_id uuid,knowledge_base_id uuid,user_id uuid,
 access_level text,version bigint DEFAULT 0,updated_at timestamptz,UNIQUE(knowledge_base_id,user_id));
CREATE TABLE chat_sessions(id uuid,user_id uuid,organization_id uuid);
CREATE TABLE chat_messages(session_id uuid);
CREATE TABLE chat_turns(session_id uuid,state text,outcome_ambiguous boolean);
CREATE TABLE chat_retention_holds_v86(organization_id uuid,released_at timestamptz);
CREATE TABLE usage_export_jobs(owner_id uuid,user_id uuid,state text);
CREATE TABLE erasure_requests_v103(id uuid,organization_id uuid,resource_type text,operation text,scope text,state text,
 requested_by_user_id uuid,resource_id uuid,expected_resource_version bigint);
CREATE TABLE erasure_review_authorities_v105(organization_id uuid,user_id uuid,authority text,enabled boolean);
CREATE TABLE erasure_reviews_v105(request_id uuid,organization_id uuid,requester_user_id uuid,updated_by_user_id uuid,
 review_version bigint,hold_revision bigint,review_state text,last_event_code text);
CREATE TABLE erasure_review_events_v105(request_id uuid,organization_id uuid,actor_user_id uuid,review_version bigint,event_code text);
CREATE TABLE erasure_review_holds_v105(organization_id uuid,released_at timestamptz);
CREATE TABLE erasure_execution_epochs_v106(singleton boolean,authority_epoch bigint,all_holds_epoch bigint);
CREATE TABLE knowledge_answer_passports(user_id uuid);
CREATE TABLE historical_link(principal uuid REFERENCES users(id));
ALTER TABLE knowledge_answer_passports ADD COLUMN id uuid DEFAULT gen_random_uuid(), ADD COLUMN organization_id uuid;
CREATE TABLE knowledge_answer_citations(answer_passport_id uuid,organization_id uuid);
CREATE TABLE knowledge_retrieval_runs(id uuid,user_id uuid,organization_id uuid);
CREATE TABLE knowledge_retrieval_hits(retrieval_run_id uuid,organization_id uuid);
CREATE TABLE knowledge_rag_execution_permits_v85(retrieval_run_id uuid,organization_id uuid,state text);
CREATE TABLE knowledge_document_versions(id uuid,organization_id uuid,created_by_user_id uuid);
CREATE TABLE knowledge_document_chunks(document_version_id uuid,organization_id uuid);
