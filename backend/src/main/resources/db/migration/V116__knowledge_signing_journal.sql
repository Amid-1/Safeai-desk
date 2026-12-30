-- SafeAI-Desk/backend/src/main/resources/db/migration/V116__knowledge_signing_journal.sql
-- Журнал независимого подписанта. Нет прав на S3, исполнения или переноса подписей в LAB.
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='5s';
SET LOCAL statement_timeout='90s';
DO $pre$
BEGIN
 IF current_user<>'safeai_migrator' OR session_user<>current_user
 OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='115' AND success
        AND installed_by=current_user AND checksum=101987391 AND script='V115__knowledge_permit.sql')
 OR EXISTS (SELECT FROM public.flyway_schema_history WHERE version='116')
 OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='knowledge_guard' AND nspowner=current_user::regrole)
 OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) x
      WHERE n.nspname='knowledge_guard' AND x.grantee<>n.nspowner AND
       (x.privilege_type<>'USAGE' OR x.is_grantable OR x.grantee NOT IN
        ('safeai_knowledge_verifier'::regrole,'safeai_knowledge_erasure_worker'::regrole)))
 OR EXISTS (SELECT FROM pg_roles WHERE rolname IN ('safeai_migrator','safeai_knowledge_verifier')
        AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls OR rolinherit))
 OR EXISTS (SELECT FROM pg_auth_members WHERE roleid IN (current_user::regrole,'safeai_knowledge_verifier'::regrole)
        OR member IN (current_user::regrole,'safeai_knowledge_verifier'::regrole))
 THEN RAISE EXCEPTION 'V116 requires private Knowledge schema and reviewed V115'; END IF;
END $pre$;

-- Единое пространство уникальности. Блокировка закрывает окно между переносом и созданием триггера.
LOCK TABLE knowledge_guard.permit IN SHARE ROW EXCLUSIVE MODE;
CREATE TABLE knowledge_guard.claim_v116 (
 operation_id uuid PRIMARY KEY, request_id uuid NOT NULL UNIQUE, nonce uuid NOT NULL UNIQUE,
 domain text NOT NULL CHECK(domain IN ('LAB','SIGNED')),
 UNIQUE(operation_id,request_id,nonce,domain)
);
INSERT INTO knowledge_guard.claim_v116 SELECT op,request,nonce,'LAB' FROM knowledge_guard.permit;

-- Устанавливается владельцем схемы отдельной процедурой. Пустая таблица блокирует выдачу.
CREATE TABLE knowledge_guard.trust_v116 (
 revision bigint PRIMARY KEY CHECK(revision>0), deployment text NOT NULL, key_name text NOT NULL,
 key_version integer NOT NULL CHECK(key_version>0), issuer text NOT NULL, approver text NOT NULL,
 enabled boolean NOT NULL, CHECK(issuer<>approver),
 CHECK(deployment COLLATE "C" ~ '^[a-z][a-z0-9_-]{1,62}$' AND key_name COLLATE "C" ~ '^[a-z][a-z0-9_-]{1,62}$'),
 CHECK(octet_length(decode(issuer,'base64'))=44 AND issuer=encode(decode(issuer,'base64'),'base64')
       AND left(issuer,16)='MCowBQYDK2VwAyEA'),
 CHECK(octet_length(decode(approver,'base64'))=44 AND approver=encode(decode(approver,'base64'),'base64')
       AND left(approver,16)='MCowBQYDK2VwAyEA')
);
CREATE FUNCTION knowledge_guard.claim_identity_v116() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 IF TG_TABLE_NAME='permit' THEN
   IF TG_OP='UPDATE' THEN
      IF (OLD.op,OLD.request,OLD.nonce) IS DISTINCT FROM (NEW.op,NEW.request,NEW.nonce)
      THEN RAISE EXCEPTION 'Immutable LAB identity'; END IF;
      RETURN NEW;
   END IF;
   INSERT INTO knowledge_guard.claim_v116 VALUES(NEW.op,NEW.request,NEW.nonce,'LAB');
 ELSE
   INSERT INTO knowledge_guard.claim_v116 VALUES(NEW.operation_id,NEW.request_id,NEW.nonce,'SIGNED');
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER claim_lab_v116 BEFORE INSERT OR UPDATE ON knowledge_guard.permit
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.claim_identity_v116();

CREATE TABLE knowledge_guard.signing_attempt (
 operation_id uuid PRIMARY KEY, request_id uuid NOT NULL UNIQUE, nonce uuid NOT NULL UNIQUE,
 issued bigint NOT NULL, deadline bigint NOT NULL CHECK (deadline>issued AND deadline-issued<=300),
 message text NOT NULL CHECK (octet_length(message) BETWEEN 1 AND 1800),
 approval bytea NOT NULL CHECK (octet_length(approval)=64),
 tenant_id uuid NOT NULL, deployment_id text NOT NULL, signing_key_id text NOT NULL,
 signing_key_version integer NOT NULL CHECK(signing_key_version>0),
 trust_revision bigint NOT NULL REFERENCES knowledge_guard.trust_v116(revision) ON DELETE RESTRICT,
 payload_digest bytea NOT NULL CHECK(payload_digest=sha256(convert_to(message,'UTF8'))),
 approval_digest bytea NOT NULL CHECK(approval_digest=sha256(approval)),
 domain text NOT NULL DEFAULT 'SIGNED' CHECK(domain='SIGNED'),
 FOREIGN KEY(operation_id,request_id,nonce,domain) REFERENCES knowledge_guard.claim_v116(operation_id,request_id,nonce,domain),
 CHECK(issued>0 AND '00000000-0000-0000-0000-000000000000'::uuid NOT IN
       (operation_id,request_id,nonce,tenant_id)),
 CHECK(tenant_id::text=split_part(message,'|',7) AND deployment_id=split_part(message,'|',2)
       AND signing_key_id=split_part(message,'|',3) AND signing_key_version::text=split_part(message,'|',4)
       AND trust_revision::text=split_part(message,'|',25) AND cardinality(string_to_array(message,'|'))=26),
 started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 started_tx xid8 NOT NULL DEFAULT pg_current_xact_id()
);
CREATE TRIGGER claim_signed_v116 BEFORE INSERT ON knowledge_guard.signing_attempt
 FOR EACH ROW EXECUTE FUNCTION knowledge_guard.claim_identity_v116();
COMMENT ON COLUMN knowledge_guard.signing_attempt.trust_revision IS 'Ревизия доверенных ключей в обеих подписях.';
COMMENT ON COLUMN knowledge_guard.signing_attempt.payload_digest IS 'SHA-256 точных байтов UTF-8 сообщения.';
COMMENT ON COLUMN knowledge_guard.signing_attempt.approval_digest IS 'SHA-256 байтов подписи согласующего.';
CREATE TABLE knowledge_guard.signing_result (
 operation_id uuid PRIMARY KEY REFERENCES knowledge_guard.signing_attempt ON DELETE RESTRICT,
 signature bytea NOT NULL CHECK (octet_length(signature)=64),
 recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
COMMENT ON TABLE knowledge_guard.signing_result IS
 'Результат внешнего подписанта. Перед использованием обязательна независимая проверка обеих подписей.';
CREATE FUNCTION knowledge_guard.reject_change_v116() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
 RAISE EXCEPTION 'Knowledge signing history is immutable' USING ERRCODE='23514';
END $$;
CREATE TRIGGER immutable_attempt BEFORE UPDATE OR DELETE OR TRUNCATE ON knowledge_guard.signing_attempt
 FOR EACH STATEMENT EXECUTE FUNCTION knowledge_guard.reject_change_v116();
CREATE TRIGGER immutable_result BEFORE UPDATE OR DELETE OR TRUNCATE ON knowledge_guard.signing_result
 FOR EACH STATEMENT EXECUTE FUNCTION knowledge_guard.reject_change_v116();

CREATE TRIGGER immutable_claim BEFORE UPDATE OR DELETE OR TRUNCATE ON knowledge_guard.claim_v116
 FOR EACH STATEMENT EXECUTE FUNCTION knowledge_guard.reject_change_v116();
CREATE TRIGGER immutable_trust BEFORE UPDATE OR DELETE OR TRUNCATE ON knowledge_guard.trust_v116
 FOR EACH STATEMENT EXECUTE FUNCTION knowledge_guard.reject_change_v116();

-- Подписант сверяет подписи независимо. SQL сверяет только форму и живое состояние.
CREATE FUNCTION knowledge_guard.record_v116(p uuid,q uuid,n uuid,i bigint,e bigint,
    body text,proof bytea,result bytea) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp SET lock_timeout='3s' AS $$
DECLARE facts text; policy knowledge_guard.trust_v116%ROWTYPE;
BEGIN
 IF session_user<>'safeai_knowledge_verifier' OR current_user<>'safeai_migrator'
    OR current_setting('transaction_isolation')<>'read committed'
    OR body IS NULL OR octet_length(body)>1800
    OR proof IS NULL OR octet_length(proof)<>64
    OR EXISTS (SELECT FROM pg_db_role_setting d, LATERAL unnest(d.setconfig) cfg
       WHERE d.setdatabase=(SELECT oid FROM pg_database WHERE datname=current_database()) AND d.setrole=0
       AND split_part(cfg,'=',1)='safeai.knowledge_restore')
 THEN RAISE EXCEPTION 'Invalid signing context'; END IF;
 PERFORM knowledge_guard.assert_catalog_v116();
 LOCK TABLE knowledge_guard.trust_v116 IN SHARE MODE;
 SELECT * INTO STRICT policy FROM knowledge_guard.trust_v116 ORDER BY revision DESC LIMIT 1;
 facts:=knowledge_guard.plan(p,q,n,i,e);
 IF NOT policy.enabled OR facts IS NULL OR split_part(facts,'|',1)<>'SAFEAI-KNOWLEDGE-LAB-1'
    OR body COLLATE "C" IS DISTINCT FROM concat_ws('|','SAFEAI-KNOWLEDGE-PERMIT-2',
       policy.deployment,policy.key_name,policy.key_version,policy.issuer,
       substr(facts,strpos(facts,'|')+1),policy.revision,policy.approver)
    OR EXISTS (SELECT FROM knowledge_guard.permit WHERE op=p OR request=q)
 THEN RAISE EXCEPTION 'Stale or conflicting plan'; END IF;
 IF result IS NULL THEN
   INSERT INTO knowledge_guard.signing_attempt(operation_id,request_id,nonce,issued,deadline,message,approval,tenant_id,deployment_id,signing_key_id,signing_key_version,trust_revision,payload_digest,approval_digest)
      VALUES(p,q,n,i,e,body,proof,split_part(facts,'|',3)::uuid,policy.deployment,policy.key_name,
        policy.key_version,policy.revision,sha256(convert_to(body,'UTF8')),sha256(proof));
 ELSE
   INSERT INTO knowledge_guard.signing_result(operation_id,signature)
      SELECT operation_id,result FROM knowledge_guard.signing_attempt
      WHERE operation_id=p AND request_id=q AND nonce=n AND issued=i AND deadline=e
        AND message=body AND approval=proof AND started_tx<>pg_current_xact_id();
   IF NOT FOUND THEN RAISE EXCEPTION 'Committed matching attempt required'; END IF;
 END IF;
 IF extract(epoch FROM clock_timestamp())>=e THEN RAISE EXCEPTION 'Expired signing attempt'; END IF;
 RETURN encode(sha256(convert_to(body,'UTF8')),'hex');
END $$;
REVOKE ALL ON knowledge_guard.trust_v116,knowledge_guard.claim_v116,knowledge_guard.signing_attempt,knowledge_guard.signing_result FROM PUBLIC;
REVOKE ALL ON FUNCTION knowledge_guard.claim_identity_v116(),knowledge_guard.reject_change_v116(),
 knowledge_guard.record_v116(uuid,uuid,uuid,bigint,bigint,text,bytea,bytea) FROM PUBLIC;
DO $acl$
BEGIN
 IF EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) x
    WHERE c.relnamespace='knowledge_guard'::regnamespace AND x.grantee<>c.relowner)
 OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
    WHERE p.pronamespace='knowledge_guard'::regnamespace AND p.proname IN ('record_v116','reject_change_v116')
       AND x.grantee<>p.proowner)
 THEN RAISE EXCEPTION 'Unexpected Knowledge journal grants'; END IF;
END $acl$;
GRANT EXECUTE ON FUNCTION knowledge_guard.record_v116(uuid,uuid,uuid,bigint,bigint,text,bytea,bytea)
 TO safeai_knowledge_verifier;

-- Контроль каталога V116 перед записью и сразу после установки.
CREATE FUNCTION knowledge_guard.assert_catalog_v116() RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $guard$
DECLARE actual text;
BEGIN
 IF (SELECT count(*) FROM pg_proc WHERE pronamespace='knowledge_guard'::regnamespace
     AND proname='assert_catalog_v116')<>1
 OR NOT EXISTS (SELECT FROM pg_proc WHERE oid='knowledge_guard.assert_catalog_v116()'::regprocedure
    AND proowner='safeai_migrator'::regrole AND NOT prosecdef AND proconfig=ARRAY['search_path=pg_catalog, pg_temp'])
 OR EXISTS (SELECT FROM pg_auth_members WHERE roleid IN ('safeai_migrator'::regrole,'safeai_knowledge_verifier'::regrole,
   'safeai_knowledge_erasure_worker'::regrole) OR member IN ('safeai_migrator'::regrole,
    'safeai_knowledge_verifier'::regrole,'safeai_knowledge_erasure_worker'::regrole))
 OR EXISTS (SELECT FROM pg_roles WHERE rolname IN ('safeai_migrator','safeai_knowledge_verifier',
    'safeai_knowledge_erasure_worker') AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
 THEN RAISE EXCEPTION 'V116 role or guard drift'; END IF;
 SELECT fingerprint INTO actual FROM (
-- SafeAI-Desk/infra/knowledge/catalog_v116.sql
-- Воспроизводимый отпечаток PostgreSQL 16. Не включаем OID и физические имена файлов.
WITH ns AS (SELECT * FROM pg_namespace WHERE nspname='knowledge_guard'),
rels AS (SELECT c.* FROM pg_class c JOIN ns ON c.relnamespace=ns.oid),
procs AS (SELECT p.* FROM pg_proc p JOIN ns ON p.pronamespace=ns.oid),
entries AS (
 SELECT jsonb_build_array('schema',nspowner::regrole::text) item FROM ns
 UNION ALL SELECT jsonb_build_array('relation',relname,relowner::regrole::text,relkind,relpersistence,
   relrowsecurity,relforcerowsecurity,relispartition,relhasrules,reloptions)
 FROM rels
 UNION ALL SELECT jsonb_build_array('column',r.relname,a.attnum,a.attname,format_type(a.atttypid,a.atttypmod),
    a.attnotnull,a.attidentity,a.attgenerated,a.attisdropped,a.attcollation::regcollation::text,
    pg_get_expr(d.adbin,d.adrelid))
 FROM rels r JOIN pg_attribute a ON a.attrelid=r.oid LEFT JOIN pg_attrdef d
    ON d.adrelid=r.oid AND d.adnum=a.attnum WHERE a.attnum>0 AND r.relkind='r'
 UNION ALL SELECT jsonb_build_array('constraint',r.relname,k.conname,k.contype,k.convalidated,k.condeferrable,
    k.condeferred,pg_get_constraintdef(k.oid,true)) FROM rels r JOIN pg_constraint k ON k.conrelid=r.oid
 UNION ALL SELECT jsonb_build_array('index',r.relname,i.indisvalid,i.indisready,i.indislive,pg_get_indexdef(i.indexrelid))
    FROM rels r JOIN pg_index i ON i.indrelid=r.oid
 UNION ALL SELECT jsonb_build_array('trigger',t.tgrelid::regclass::text,
    CASE WHEN NOT t.tgisinternal THEN pg_get_triggerdef(t.oid) END,
    t.tgfoid::regprocedure::text,t.tgtype,t.tgenabled,t.tgisinternal,t.tgdeferrable,t.tginitdeferred)
    FROM pg_trigger t WHERE t.tgrelid IN (SELECT oid FROM rels)
       OR (t.tgrelid='public.erasure_review_holds_v105'::regclass AND t.tgname='aa_knowledge_hold_v115')
 UNION ALL SELECT jsonb_build_array('function',p.oid::regprocedure::text,p.proowner::regrole::text,
    p.prosecdef,p.proconfig,p.provolatile,p.proisstrict,p.proleakproof,p.proparallel,p.prorettype::regtype::text,
    (SELECT lanname FROM pg_language WHERE oid=p.prolang),encode(sha256(convert_to(pg_get_functiondef(p.oid),'UTF8')),'hex'))
    FROM procs p WHERE p.proname<>'assert_catalog_v116'
 UNION ALL SELECT jsonb_build_array('acl',object_name,x.grantee::regrole::text,x.grantor::regrole::text,
    x.privilege_type,x.is_grantable)
    FROM (SELECT 'schema' object_name,nspacl acl FROM ns
          UNION ALL SELECT 'rel:'||relname,relacl FROM rels
          UNION ALL SELECT 'col:'||relname||':'||attname,attacl FROM rels JOIN pg_attribute ON attrelid=rels.oid
          UNION ALL SELECT 'proc:'||oid::regprocedure::text,proacl FROM procs) o
    CROSS JOIN LATERAL aclexplode(o.acl) x
    WHERE x.grantee<>'safeai_migrator'::regrole
 UNION ALL SELECT jsonb_build_array('rule',pg_get_ruledef(oid)) FROM pg_rewrite WHERE ev_class IN (SELECT oid FROM rels)
 UNION ALL SELECT jsonb_build_array('inheritance',inhrelid::regclass::text,inhparent::regclass::text)
    FROM pg_inherits WHERE inhrelid IN (SELECT oid FROM rels) OR inhparent IN (SELECT oid FROM rels)
 UNION ALL SELECT jsonb_build_array('policy',polname) FROM pg_policy WHERE polrelid IN (SELECT oid FROM rels)
)
SELECT encode(sha256(convert_to(string_agg(item::text,chr(10) ORDER BY item::text COLLATE "C"),'UTF8')),'hex')
FROM entries

 ) AS computed(fingerprint);
 IF actual IS DISTINCT FROM 'b454953ce099ebac7282a10e8ff206d19afcae78e4646f8a1fadbc58340478c7' THEN RAISE EXCEPTION 'V116 catalog drift %',actual; END IF;
END $guard$;
REVOKE ALL ON FUNCTION knowledge_guard.assert_catalog_v116() FROM PUBLIC;
DO $$ BEGIN PERFORM knowledge_guard.assert_catalog_v116(); END $$;
