-- Owner intent only. No chat content, credentials, execution permit or dispatch.
SET LOCAL lock_timeout='5s';
SET LOCAL statement_timeout='120s';
SET LOCAL search_path=pg_catalog,pg_temp;

DO $preflight114$
BEGIN
    IF current_user<>'safeai_migrator' OR session_user<>current_user
       OR current_setting('server_version_num')::int/10000<>16
       OR current_setting('transaction_isolation')<>'read committed'
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=current_user::regrole AND rolcanlogin
                      AND NOT (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolreplication OR rolinherit))
       OR EXISTS (SELECT FROM pg_auth_members WHERE roleid=current_user::regrole OR member=current_user::regrole)
       OR NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version='113' AND success
                     AND installed_by='safeai_migrator' AND checksum=393771992)
    THEN RAISE EXCEPTION 'V114 requires isolated migrator and reviewed V113'; END IF;
END
$preflight114$;

CREATE TABLE public.message_erasure_requests_v114 (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    owner_id uuid NOT NULL,
    chat_id uuid NOT NULL,
    message_id uuid NOT NULL,
    scope text NOT NULL CHECK (scope IN ('MESSAGE_CONTENT','AI_RESPONSE_CONTENT')),
    submit_key uuid NOT NULL,
    submit_revision text NOT NULL CHECK (submit_revision COLLATE "C" ~ '^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
    withdraw_key uuid,
    withdraw_revision text CHECK (withdraw_revision COLLATE "C" ~ '^[0-9a-f]{64}$'),
    withdrawn_at timestamptz CHECK (isfinite(withdrawn_at) AND withdrawn_at>=created_at),
    CONSTRAINT ck_message_request_ids_v114 CHECK (
        NOT ('00000000-0000-0000-0000-000000000000'::uuid =
             ANY(ARRAY[id,organization_id,owner_id,chat_id,message_id,submit_key,coalesce(withdraw_key,submit_key)]))),
    CONSTRAINT ck_message_request_withdrawal_v114 CHECK (num_nonnulls(withdraw_key,withdraw_revision,withdrawn_at) IN (0,3)),
    CONSTRAINT uq_message_request_submit_v114 UNIQUE (organization_id,owner_id,submit_key),
    CONSTRAINT uq_message_request_withdraw_v114 UNIQUE (organization_id,owner_id,withdraw_key)
);
CREATE UNIQUE INDEX uq_message_request_active_v114 ON public.message_erasure_requests_v114
    (organization_id,owner_id,chat_id,message_id) WHERE withdrawn_at IS NULL;
CREATE INDEX ix_message_request_history_v114 ON public.message_erasure_requests_v114
    (organization_id,owner_id,chat_id,message_id,created_at DESC,id DESC);

-- The only transition is active -> withdrawn. A replay reads the immutable
-- original receipt, it never issues another UPDATE or changes its timestamp.
CREATE FUNCTION public.guard_message_request_v114() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.withdrawn_at IS NULL THEN RETURN NEW; END IF;
    ELSIF TG_OP='UPDATE' THEN
        IF OLD.withdrawn_at IS NULL AND NEW.withdrawn_at IS NOT NULL
           AND ROW(NEW.id,NEW.organization_id,NEW.owner_id,NEW.chat_id,NEW.message_id,
                   NEW.scope,NEW.submit_key,NEW.submit_revision,NEW.created_at)
               IS NOT DISTINCT FROM
               ROW(OLD.id,OLD.organization_id,OLD.owner_id,OLD.chat_id,OLD.message_id,
                   OLD.scope,OLD.submit_key,OLD.submit_revision,OLD.created_at)
        THEN RETURN NEW; END IF;
    END IF;
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='Invalid message request transition';
END
$$;
CREATE TRIGGER guard_message_request_v114 BEFORE INSERT OR UPDATE OR DELETE
    ON public.message_erasure_requests_v114 FOR EACH ROW EXECUTE FUNCTION public.guard_message_request_v114();
CREATE TRIGGER no_truncate_message_requests_v114 BEFORE TRUNCATE
    ON public.message_erasure_requests_v114 FOR EACH STATEMENT EXECUTE FUNCTION public.guard_message_request_v114();

REVOKE ALL ON FUNCTION public.guard_message_request_v114()
    FROM PUBLIC,safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker;
REVOKE ALL ON public.message_erasure_requests_v114
    FROM PUBLIC,safeai_app,safeai_chat_erasure_worker,safeai_knowledge_erasure_worker;
GRANT SELECT, INSERT ON public.message_erasure_requests_v114 TO safeai_app;
GRANT UPDATE (withdraw_key,withdraw_revision,withdrawn_at)
    ON public.message_erasure_requests_v114 TO safeai_app;

-- Only the owner and the application may hold the reviewed table capabilities.
DO $v114_acl$
DECLARE
    t constant regclass := 'public.message_erasure_requests_v114'::regclass;
    f constant regprocedure := 'public.guard_message_request_v114()'::regprocedure;
BEGIN
    LOCK TABLE public.message_erasure_requests_v114 IN SHARE MODE;
    IF current_user<>'safeai_migrator' OR session_user<>current_user
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid=t AND relowner=current_user::regrole AND relkind='r'
                     AND relpersistence='p' AND NOT (relrowsecurity OR relforcerowsecurity OR relispartition))
       OR EXISTS (SELECT FROM pg_inherits WHERE inhparent=t OR inhrelid=t)
       OR EXISTS (SELECT FROM pg_rewrite WHERE ev_class=t)
       OR EXISTS (SELECT FROM pg_constraint WHERE contype='f' AND (conrelid=t OR confrelid=t))
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a WHERE c.oid=t
                  AND a.grantee<>c.relowner AND (a.grantee<>'safeai_app'::regrole OR a.is_grantable
                      OR a.privilege_type NOT IN ('SELECT','INSERT')))
       OR EXISTS (SELECT FROM pg_attribute c CROSS JOIN LATERAL aclexplode(c.attacl) a WHERE c.attrelid=t
                  AND a.grantee<>current_user::regrole AND (a.grantee<>'safeai_app'::regrole OR a.is_grantable
                      OR a.privilege_type<>'UPDATE' OR c.attname NOT IN ('withdraw_key','withdraw_revision','withdrawn_at')))
    THEN RAISE EXCEPTION 'V114 unexpected request table privileges or dependencies'; END IF;
    IF NOT EXISTS (SELECT FROM pg_proc p WHERE p.oid=f AND p.proowner=current_user::regrole
                   AND NOT p.prosecdef AND p.prorettype='trigger'::regtype
                   AND p.prolang=(SELECT oid FROM pg_language WHERE lanname='plpgsql')
                   AND p.proconfig=ARRAY['search_path=pg_catalog, pg_temp']
                   AND encode(sha256(convert_to(p.prosrc,'UTF8')),'hex')='42dad86801754ebe368c45a0ac7d7752543fd9de2ddd8bbc490c7420ef61201a'
                   AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
                                   WHERE a.grantee<>p.proowner))
       OR (SELECT count(*) FROM pg_trigger WHERE tgrelid=t)<>2
       OR (SELECT count(*) FROM pg_trigger WHERE tgrelid=t AND tgfoid=f AND tgenabled='O'
             AND NOT tgisinternal AND tgqual IS NULL AND tgnargs=0 AND tgattr=''::int2vector
             AND ((tgname='guard_message_request_v114' AND tgtype=31)
               OR (tgname='no_truncate_message_requests_v114' AND tgtype=34)))<>2
    THEN RAISE EXCEPTION 'V114 unexpected request transition guard'; END IF;
END
$v114_acl$;
