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
