-- SafeAI-Desk/infra/knowledge/fixture.sql
-- Minimal contracts on a fresh isolated cluster only. No Flyway deployment.
CREATE ROLE safeai_app LOGIN NOINHERIT;
CREATE ROLE safeai_migrator LOGIN NOINHERIT;
CREATE ROLE safeai_knowledge_verifier LOGIN NOINHERIT;
CREATE ROLE safeai_knowledge_erasure_worker LOGIN NOINHERIT;
CREATE SCHEMA knowledge_guard AUTHORIZATION safeai_migrator;
GRANT CREATE ON SCHEMA public TO safeai_migrator;
SET SESSION AUTHORIZATION safeai_migrator;
-- Только тестовая история миграций: явные поля, необходимые для проверок Flyway.
CREATE TABLE public.flyway_schema_history (
 installed_rank integer PRIMARY KEY, version text, description text NOT NULL,
 type text NOT NULL, script text NOT NULL, checksum integer,
 installed_by text NOT NULL, installed_on timestamp NOT NULL DEFAULT now(),
 execution_time integer NOT NULL, success boolean NOT NULL
);
INSERT INTO public.flyway_schema_history
 (installed_rank,version,description,type,script,checksum,installed_by,execution_time,success)
 VALUES(1,'114','message erasure requests','SQL','V114__message_erasure_requests.sql',
        575987256,current_user,0,true);
CREATE TABLE erasure_review_holds_v105(request_id uuid,organization_id uuid,released_at timestamptz);
CREATE TABLE erasure_requests_v103(id uuid,organization_id uuid,requested_by_user_id uuid,resource_type text,
 resource_id uuid,operation text,scope text,state text,expected_resource_version bigint,preview_digest text);
CREATE TABLE erasure_reviews_v105(request_id uuid,organization_id uuid,requester_user_id uuid,
 updated_by_user_id uuid,review_state text,last_event_code text,review_version bigint,hold_revision bigint);
CREATE TABLE erasure_review_events_v105(request_id uuid,organization_id uuid,actor_user_id uuid,
 review_version bigint,event_code text);
CREATE TABLE erasure_review_authorities_v105(organization_id uuid,user_id uuid,authority text,enabled bool);
CREATE TABLE roles(id uuid,name text);
CREATE TABLE user_roles(user_id uuid,role_id uuid);
CREATE TABLE knowledge_base_memberships(user_id uuid,organization_id uuid,knowledge_base_id uuid,access_level text);
CREATE TABLE users(id uuid,organization_id uuid,enabled bool,token_version bigint);
CREATE TABLE organizations(id uuid,enabled bool,auth_version bigint);
CREATE TABLE knowledge_document_deletions_v78(id uuid,organization_id uuid,knowledge_base_id uuid,
 document_id uuid,requested_by_user_id uuid,expected_version bigint,state text,lease_token uuid,lease_until timestamptz);
CREATE TABLE knowledge_base_deletions_v82 (LIKE knowledge_document_deletions_v78);
CREATE TABLE knowledge_document_versions(organization_id uuid,knowledge_base_id uuid,document_id uuid,storage_key text);
CREATE TABLE knowledge_storage_upload_intents(organization_id uuid,knowledge_base_id uuid,document_id uuid,
 storage_key text,state text);
CREATE TABLE knowledge_erasure_commit_outbox_v89(operation_id uuid,organization_id uuid,knowledge_base_id uuid,
 document_id uuid,requested_by_user_id uuid,expected_version bigint);
DO $$
DECLARE o uuid:=gen_random_uuid(); b uuid:=gen_random_uuid(); d uuid:=gen_random_uuid();
 u uuid:=gen_random_uuid(); r uuid:=gen_random_uuid(); q uuid:=gen_random_uuid();
BEGIN
 INSERT INTO organizations VALUES(o,true,1);
 INSERT INTO roles VALUES(gen_random_uuid(),'ADMIN');
 INSERT INTO user_roles SELECT u,id FROM roles;
 INSERT INTO users VALUES(u,o,true,1),(r,o,true,1);
 INSERT INTO erasure_review_authorities_v105 VALUES(o,r,'REVIEW',true);
 INSERT INTO erasure_requests_v103 VALUES(q,o,u,'KNOWLEDGE_DOCUMENT',d,'DELETE_OBJECT',
    'FULL_DOCUMENT','SUBMITTED',7,repeat('a',64));
 INSERT INTO erasure_reviews_v105 VALUES(q,o,u,r,'APPROVED_REVIEW_ONLY','APPROVED_REVIEW_ONLY',1,0);
 INSERT INTO erasure_review_events_v105 VALUES(q,o,r,1,'APPROVED_REVIEW_ONLY');
 INSERT INTO knowledge_document_versions VALUES(o,b,d,'a/object');
 INSERT INTO knowledge_document_deletions_v78 VALUES(gen_random_uuid(),o,b,d,u,7,'DELETING',gen_random_uuid(),now()+interval '10 minutes');
END $$;
