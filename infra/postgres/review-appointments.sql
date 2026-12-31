-- Run once with psql as the V105 owner, with -v platform_id=... .
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
DO $guard$
BEGIN
    IF current_user <> 'safeai_migrator' OR session_user <> current_user
       OR (SELECT rolsuper FROM pg_roles WHERE rolname=current_user)
       OR to_regclass('account_guard.receipt') IS NULL OR to_regclass('account_guard.plan') IS NULL
       OR to_regclass('public.message_journal_r3b') IS NULL THEN
        RAISE EXCEPTION 'Requires non-superuser safeai_migrator and installed lifecycle tables';
    END IF;
END;
$guard$;
CREATE SCHEMA review_admin;
REVOKE ALL ON SCHEMA review_admin FROM PUBLIC, safeai_app;
CREATE TABLE review_admin.platform (
    singleton boolean PRIMARY KEY CHECK (singleton),
    id uuid NOT NULL REFERENCES public.organizations(id)
);
INSERT INTO review_admin.platform VALUES (true, :'platform_id'::uuid);
CREATE TABLE review_admin.events (
    revision bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant uuid NOT NULL, recipient uuid NOT NULL, privilege text NOT NULL,
    actor uuid NOT NULL, enabled boolean NOT NULL,
    happened timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX ON review_admin.events(tenant,recipient,privilege,revision DESC);
REVOKE ALL ON ALL TABLES IN SCHEMA review_admin FROM PUBLIC, safeai_app;

CREATE FUNCTION review_admin.appointment(
    a uuid, platform_id uuid, org uuid, person uuid, kind text, op text, expected bigint
) RETURNS TABLE(company text, employee text, active boolean, version_id bigint,
                event_actor uuid, event_enabled boolean, event_time timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    prior boolean;
    latest bigint;
BEGIN
    IF kind IS NULL OR kind NOT IN ('REVIEW','LEGAL') OR op IS NULL OR op NOT IN ('READ','GRANT','REVOKE')
       OR a = person OR expected IS NULL OR expected < 0 THEN
        RAISE EXCEPTION 'Invalid appointment' USING ERRCODE='42501';
    END IF;
    PERFORM public.assert_erasure_review_actor_v105(a,platform_id,person,
        'APPOINTMENT_' || kind || '_' || op, expected, org::text);
    PERFORM 1 FROM public.users u JOIN public.organizations o ON u.organization_id=o.id
      JOIN public.user_roles ur ON ur.user_id=u.id JOIN public.roles r ON r.id=ur.role_id
      JOIN review_admin.platform p ON p.id=o.id
      WHERE o.id=platform_id AND u.id=a AND u.enabled AND o.enabled AND r.name='SUPER_ADMIN'
      FOR SHARE OF u,o,ur,r;
    IF NOT FOUND THEN RAISE EXCEPTION 'Access denied' USING ERRCODE='42501'; END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended(person::text || kind, 383));
    SELECT o.name, coalesce(nullif(btrim(u.full_name),''),u.email) INTO company, employee
      FROM public.users u JOIN public.organizations o ON u.organization_id=o.id
      WHERE o.id=org AND u.id=person AND (op <> 'GRANT' OR (o.enabled AND u.enabled))
      FOR SHARE OF o,u;
    IF NOT FOUND THEN RAISE EXCEPTION 'Invalid target' USING ERRCODE='42501'; END IF;
    PERFORM 1 FROM public.user_roles ur JOIN public.roles r ON r.id=ur.role_id
      WHERE ur.user_id=person AND (r.name='ADMIN' OR (org=platform_id AND r.name='SUPER_ADMIN'))
      FOR SHARE OF ur,r;
    IF NOT FOUND AND op='GRANT' THEN RAISE EXCEPTION 'Admin required' USING ERRCODE='42501'; END IF;
    SELECT t.enabled INTO prior FROM public.erasure_review_authorities_v105 t
      WHERE t.organization_id=org AND t.user_id=person AND t.authority=kind FOR UPDATE;
    IF NOT FOUND THEN prior := false; END IF;
    SELECT coalesce(max(e.revision),0) INTO latest FROM review_admin.events e
      WHERE e.tenant=org AND e.recipient=person AND e.privilege=kind;
    IF op <> 'READ' THEN
        IF expected <> latest OR prior = (op='GRANT') THEN RETURN; END IF;
        IF op='GRANT' THEN
            INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled)
            VALUES (org,person,kind,true)
            ON CONFLICT (organization_id,user_id,authority) DO UPDATE SET enabled=true, granted_at=clock_timestamp()
            WHERE NOT erasure_review_authorities_v105.enabled;
        ELSE
            UPDATE public.erasure_review_authorities_v105 SET enabled=false
             WHERE organization_id=org AND user_id=person AND authority=kind AND enabled;
        END IF;
        IF NOT FOUND THEN RETURN; END IF;
        prior := op='GRANT';
        INSERT INTO review_admin.events(tenant,recipient,privilege,actor,enabled)
        VALUES(org,person,kind,a,prior) RETURNING revision INTO latest;
    END IF;
    RETURN QUERY SELECT company, employee, prior, latest, h.actor, h.enabled, h.happened
      FROM (VALUES(1)) dummy(n) LEFT JOIN LATERAL (
          SELECT e.* FROM review_admin.events e WHERE e.tenant=org AND e.recipient=person
          AND e.privilege=kind ORDER BY e.revision DESC LIMIT 20
      ) h ON true ORDER BY h.revision DESC;
END;
$$;
REVOKE ALL ON FUNCTION review_admin.appointment(uuid,uuid,uuid,uuid,text,text,bigint) FROM PUBLIC;
GRANT USAGE ON SCHEMA review_admin TO safeai_app;
GRANT EXECUTE ON FUNCTION review_admin.appointment(uuid,uuid,uuid,uuid,text,text,bigint) TO safeai_app;
CREATE FUNCTION review_admin.local_events(a uuid, org uuid, global_scope boolean, kind text, page_no integer)
RETURNS TABLE(company text, operation uuid, result text, happened timestamptz)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF kind IS NULL OR kind NOT IN ('MESSAGE','USER_ACCOUNT') OR page_no IS NULL
       OR page_no NOT BETWEEN 0 AND 10000 OR global_scope IS NULL THEN
        RAISE EXCEPTION 'Invalid parameters' USING ERRCODE='42501';
    END IF;
    PERFORM public.assert_erasure_review_actor_v105(a,org,org,'LOCAL_EVENTS_'||kind,
                                                    page_no::bigint,global_scope::text);
    PERFORM 1 FROM public.users u JOIN public.organizations o ON u.organization_id=o.id
      JOIN public.user_roles ur ON ur.user_id=u.id JOIN public.roles r ON r.id=ur.role_id
      WHERE o.id=org AND u.id=a AND u.enabled AND o.enabled AND
        ((NOT global_scope AND r.name='ADMIN') OR (global_scope AND r.name='SUPER_ADMIN'
           AND EXISTS(SELECT 1 FROM review_admin.platform p WHERE p.id=o.id)))
      FOR SHARE OF u,o,ur,r;
    IF NOT FOUND THEN RAISE EXCEPTION 'Access denied' USING ERRCODE='42501'; END IF;
    IF kind='MESSAGE' THEN
        RETURN QUERY SELECT o.name::text,j.operation_id,j.outcome::text,j.recorded_at
        FROM public.message_journal_r3b j JOIN public.organizations o ON o.id=j.tenant_id
        WHERE (global_scope OR j.tenant_id=org) AND j.outcome='LOCAL_CONTENT_MASKED'
        ORDER BY j.recorded_at DESC,j.operation_id LIMIT 26 OFFSET page_no*25;
    ELSE
        RETURN QUERY SELECT o.name::text,p.id,t.result::text,t.prepared_at
        FROM account_guard.receipt t JOIN account_guard.plan p ON p.id=t.plan_id AND p.request_id=t.request_id
        JOIN public.organizations o ON o.id=p.tenant
        WHERE (global_scope OR p.tenant=org) AND t.result='LOCAL_ACCESS_DISABLED'
        ORDER BY t.prepared_at DESC,p.id LIMIT 26 OFFSET page_no*25;
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION review_admin.local_events(uuid,uuid,boolean,text,integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION review_admin.local_events(uuid,uuid,boolean,text,integer) TO safeai_app;
COMMIT;
