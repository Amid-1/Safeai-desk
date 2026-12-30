-- SafeAI-Desk/infra/knowledge/fixture_v117.sql
-- Минимальные контракты для изолированных проверок SQL V117.
SET SESSION AUTHORIZATION safeai_migrator;
CREATE TABLE public.knowledge_documents(id uuid,organization_id uuid,knowledge_base_id uuid);
CREATE TABLE public.knowledge_bases(id uuid,organization_id uuid);
CREATE TABLE public.knowledge_document_chunks(document_id uuid,organization_id uuid,knowledge_base_id uuid);
CREATE TABLE public.knowledge_ingestion_jobs(document_id uuid,organization_id uuid,knowledge_base_id uuid);
-- Колонки сокращённого тестового контракта, а не полной production-таблицы.
INSERT INTO public.knowledge_documents (id,organization_id,knowledge_base_id)
SELECT document_id,organization_id,knowledge_base_id FROM public.knowledge_document_deletions_v78;
INSERT INTO public.knowledge_bases (id,organization_id)
SELECT knowledge_base_id,organization_id FROM public.knowledge_document_deletions_v78;
GRANT SELECT,UPDATE ON public.knowledge_document_deletions_v78,public.knowledge_base_deletions_v82 TO safeai_knowledge_erasure_worker;
GRANT SELECT,DELETE ON public.knowledge_documents,public.knowledge_bases,public.knowledge_document_versions,
 public.knowledge_document_chunks,public.knowledge_ingestion_jobs TO safeai_knowledge_erasure_worker;
GRANT INSERT ON public.knowledge_erasure_commit_outbox_v89 TO safeai_knowledge_erasure_worker;
RESET SESSION AUTHORIZATION;
