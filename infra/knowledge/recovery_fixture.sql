-- SafeAI-Desk/infra/knowledge/recovery_fixture.sql
-- Minimal projections for the isolated restore drill.
ALTER TABLE knowledge_erasure_commit_outbox_v89 ADD kind text DEFAULT 'DOCUMENT',
 ADD state text DEFAULT 'DELIVERED', ADD delivered_at timestamptz DEFAULT now();
-- Only the isolated drill's completed document operations are materialized here.
UPDATE knowledge_document_deletions_v78 SET state='DELETED' WHERE state='DELETING';
DELETE FROM knowledge_document_versions v
USING knowledge_document_deletions_v78 d
WHERE v.organization_id=d.organization_id
  AND v.knowledge_base_id=d.knowledge_base_id
  AND v.document_id=d.document_id
  AND d.state='DELETED';
CREATE TABLE knowledge_bases(id uuid);
CREATE TABLE knowledge_documents(id uuid,knowledge_base_id uuid);
CREATE TABLE knowledge_document_chunks(document_id uuid,knowledge_base_id uuid);
CREATE TABLE knowledge_ingestion_jobs(document_id uuid,knowledge_base_id uuid);
CREATE TABLE knowledge_document_erasure_objects_v81(operation_id uuid);
CREATE TABLE knowledge_retrieval_hits(chunk_id uuid,document_name_snapshot text);
CREATE TABLE knowledge_chunk_identities_v80(id uuid,document_id uuid,knowledge_base_id uuid,organization_id uuid);
CREATE TABLE knowledge_index_generations(document_id uuid,knowledge_base_id uuid,state text,collected_at timestamptz);
CREATE TABLE knowledge_retrieval_runs(id uuid,knowledge_base_id uuid,organization_id uuid,query_text text);
CREATE TABLE knowledge_answer_passports(id uuid,retrieval_run_id uuid,assistant_message_id uuid,chat_id uuid,
 knowledge_base_id uuid,organization_id uuid,citation_count int);
CREATE TABLE chat_messages(id uuid,organization_id uuid,session_id uuid,content text);
CREATE TABLE knowledge_rag_context_receipts_v64(retrieval_run_id uuid,knowledge_base_id uuid,organization_id uuid);
CREATE TABLE knowledge_answer_citations(answer_passport_id uuid,chunk_id uuid,retrieval_run_id uuid,
 knowledge_base_id uuid,organization_id uuid);
CREATE TABLE knowledge_rag_execution_permits_v85(id uuid,knowledge_base_id uuid,state text);
CREATE TABLE knowledge_rag_execution_attempt_leases_v85(permit_id uuid,state text);
