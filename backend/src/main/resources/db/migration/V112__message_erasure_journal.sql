-- SafeAI-Desk/backend/src/main/resources/db/migration/V112__message_erasure_journal.sql
-- V112 — постоянные таблицы допуска и журнала маскирования сообщений.
-- Выдача разрешений и исполнение отключены. Защита V67 остаётся без изменений.
SET LOCAL lock_timeout='5s';
SET LOCAL statement_timeout='120s';
SET LOCAL search_path=pg_catalog,pg_temp;
DO $preflight$
BEGIN
    IF current_user<>'safeai_migrator' OR session_user<>current_user
       OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='111' AND success
                      AND installed_by='safeai_migrator' AND checksum=24237440)
       OR EXISTS (SELECT FROM public.flyway_schema_history WHERE version='112') THEN
        RAISE EXCEPTION 'V112 requires isolated migrator and reviewed V111';
    END IF;
END $preflight$;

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
        AND expires_at<=issued_at+interval '5 minutes')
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
        ON UPDATE RESTRICT ON DELETE RESTRICT
);
REVOKE ALL ON public.message_admission_r3b,public.message_journal_r3b
    FROM PUBLIC,safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker;

COMMENT ON TABLE public.message_admission_r3b IS 'Допуск на одно сообщение. Разрешён только отзыв.';
COMMENT ON TABLE public.message_journal_r3b IS 'Факт локальной маскировки, без доказательства внешнего удаления.';

CREATE FUNCTION public.guard_message_admission_r3b() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF TG_OP='UPDATE' THEN
        IF OLD.revoked IS FALSE AND NEW.revoked IS TRUE
           AND (to_jsonb(OLD)-'revoked')=(to_jsonb(NEW)-'revoked')
           AND NOT EXISTS (SELECT FROM public.message_journal_r3b WHERE operation_id=OLD.operation_id)
        THEN RETURN NEW; END IF;
    END IF;
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='MESSAGE_ADMISSION_IMMUTABLE';
END $$;
REVOKE ALL ON FUNCTION public.guard_message_admission_r3b() FROM PUBLIC,safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker;
CREATE TRIGGER immutable_message_admission_r3b BEFORE UPDATE OR DELETE ON public.message_admission_r3b
FOR EACH ROW EXECUTE FUNCTION public.guard_message_admission_r3b();
CREATE TRIGGER no_truncate_message_admission_r3b BEFORE TRUNCATE ON public.message_admission_r3b
FOR EACH STATEMENT EXECUTE FUNCTION public.guard_message_admission_r3b();

CREATE FUNCTION public.reject_message_journal_change_r3b() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='MESSAGE_JOURNAL_IMMUTABLE';
END $$;
CREATE TRIGGER immutable_message_journal_r3b BEFORE UPDATE OR DELETE OR TRUNCATE
ON public.message_journal_r3b FOR EACH STATEMENT
EXECUTE FUNCTION public.reject_message_journal_change_r3b();
REVOKE ALL ON FUNCTION public.reject_message_journal_change_r3b() FROM PUBLIC;

-- V112. The issuer and executor remain offline. No runtime privileges.
DO $v112_acl$
DECLARE
    t regclass;
    f record;
    g record;
BEGIN
    IF current_user <> 'safeai_migrator' OR session_user <> current_user
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace
                  AND proname='apply_message_r3b') THEN
        RAISE EXCEPTION 'V112 unexpected execution path';
    END IF;
    FOREACH t IN ARRAY ARRAY['public.message_admission_r3b'::regclass,'public.message_journal_r3b'::regclass] LOOP
        IF NOT EXISTS (SELECT FROM pg_class WHERE oid=t AND relowner=current_user::regrole
                       AND relkind='r' AND relpersistence='p' AND NOT relrowsecurity AND NOT relispartition)
           OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL
                      aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) x
                      WHERE c.oid=t AND x.grantee<>c.relowner)
           OR EXISTS (SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) x
                      WHERE a.attrelid=t AND x.grantee<>current_user::regrole)
           OR EXISTS (SELECT FROM pg_inherits WHERE inhparent=t OR inhrelid=t)
           OR EXISTS (SELECT FROM pg_rewrite WHERE ev_class=t)
           OR EXISTS (SELECT FROM pg_trigger WHERE tgrelid=t AND tgenabled<>'O')
           OR EXISTS (SELECT FROM pg_constraint WHERE conrelid=t AND (NOT convalidated OR condeferrable))
        THEN RAISE EXCEPTION 'V112 private table drift: %',t; END IF;
    END LOOP;
    IF EXISTS (SELECT FROM pg_auth_members WHERE roleid=current_user::regrole)
       OR (SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal AND tgrelid IN
            ('public.message_admission_r3b'::regclass,'public.message_journal_r3b'::regclass))<>3
       OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid='public.message_journal_r3b'::regclass
            AND confrelid='public.message_admission_r3b'::regclass AND contype='f'
            AND conname='journal_admission_r3b' AND confupdtype='r' AND confdeltype='r'
            AND conkey=ARRAY[1,2,3,4,5,6]::smallint[] AND confkey=ARRAY[1,2,3,5,6,7]::smallint[])
    THEN RAISE EXCEPTION 'V112 ownership or journal binding drift'; END IF;
    FOR f IN SELECT * FROM (VALUES
        ('guard_message_admission_r3b','db9e4dc3ce1947585afdd24570f112d411b6cecd4aa604839df6afa7707df20a'),
        ('reject_message_journal_change_r3b','f93536b5f755f0178d831f29e486f7980fb55d8e68254d0df4aac3b0e49aa340')
    ) v(fn,digest) LOOP
        IF (SELECT count(*) FROM pg_proc WHERE pronamespace='public'::regnamespace AND proname=f.fn)<>1
           OR NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=format('public.%I()',f.fn)::regprocedure
                AND p.proowner=current_user::regrole AND NOT p.prosecdef AND p.prorettype='trigger'::regtype
                AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
                AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
                AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')=f.digest
                AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) x
                                WHERE x.grantee<>p.proowner))
        THEN RAISE EXCEPTION 'V112 private function drift: %',f.fn; END IF;
    END LOOP;
    FOR g IN SELECT * FROM (VALUES
        ('immutable_message_admission_r3b','message_admission_r3b','guard_message_admission_r3b',27),
        ('no_truncate_message_admission_r3b','message_admission_r3b','guard_message_admission_r3b',34),
        ('immutable_message_journal_r3b','message_journal_r3b','reject_message_journal_change_r3b',58)
    ) v(trg,rel,fn,kind) LOOP
        IF NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid=format('public.%I',g.rel)::regclass
                AND tgname=g.trg AND tgfoid=format('public.%I()',g.fn)::regprocedure
                AND tgtype=g.kind AND NOT tgisinternal AND tgqual IS NULL AND tgnargs=0 AND tgattr=''::int2vector)
        THEN RAISE EXCEPTION 'V112 trigger drift: %',g.trg; END IF;
    END LOOP;
END
$v112_acl$;
