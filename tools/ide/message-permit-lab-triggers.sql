-- Standalone PostgreSQL IDE model only. Never execute or deploy.
-- Tables mirror the lab. Routine signatures have throwing stubs, no privileges.
CREATE SCHEMA message_permit_lab;

CREATE TABLE message_permit_lab.sources (
    operation_id uuid PRIMARY KEY CHECK (operation_id<>'00000000-0000-0000-0000-000000000000'),
    permit_id uuid NOT NULL UNIQUE CHECK (permit_id<>'00000000-0000-0000-0000-000000000000'),
    source_digest text COLLATE "C" NOT NULL CHECK (source_digest~'^[0-9a-f]{64}$'),
    published_at timestamptz NOT NULL,
    deadline timestamptz NOT NULL,
    UNIQUE (operation_id,permit_id,source_digest),
    CHECK (operation_id<>permit_id AND isfinite(published_at) AND isfinite(deadline)
        AND published_at<deadline AND deadline<=published_at+interval '5 minutes')
);

CREATE TABLE message_permit_lab.revocations (
    operation_id uuid PRIMARY KEY REFERENCES message_permit_lab.sources(operation_id),
    revoked_at timestamptz NOT NULL CHECK (isfinite(revoked_at))
);

CREATE TABLE message_permit_lab.starts (
    permit_id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    source_digest text COLLATE "C" NOT NULL CHECK (source_digest~'^[0-9a-f]{64}$'),
    frame_digest text COLLATE "C" NOT NULL CHECK (frame_digest~'^[0-9a-f]{64}$'),
    refs uuid[] NOT NULL,
    reserved_at timestamptz NOT NULL,
    deadline timestamptz NOT NULL,
    FOREIGN KEY (operation_id,permit_id,source_digest)
        REFERENCES message_permit_lab.sources(operation_id,permit_id,source_digest),
    UNIQUE (permit_id,frame_digest),
    CHECK (array_ndims(refs)=1 AND array_lower(refs,1)=1 AND cardinality(refs)=7
        AND array_position(refs,NULL::uuid) IS NULL
        AND array_position(refs,'00000000-0000-0000-0000-000000000000'::uuid) IS NULL
        AND refs[1]=permit_id AND refs[2]=operation_id),
    CHECK (isfinite(reserved_at) AND isfinite(deadline) AND reserved_at<deadline
        AND deadline<=reserved_at+interval '15 seconds')
);

CREATE TABLE message_permit_lab.used_refs (
    ref uuid PRIMARY KEY,
    permit_id uuid NOT NULL REFERENCES message_permit_lab.starts(permit_id),
    CHECK (ref<>'00000000-0000-0000-0000-000000000000')
);

CREATE TABLE message_permit_lab.outcomes (
    permit_id uuid PRIMARY KEY,
    frame_digest text COLLATE "C" NOT NULL,
    outcome text COLLATE "C" NOT NULL CHECK (outcome IN ('VERIFIED','DENIED','UNKNOWN')),
    commitment text COLLATE "C",
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    FOREIGN KEY (permit_id,frame_digest) REFERENCES message_permit_lab.starts(permit_id,frame_digest),
    CHECK ((outcome='VERIFIED' AND commitment IS NOT NULL AND commitment~'^[0-9a-f]{64}$')
        OR (outcome IN ('DENIED','UNKNOWN') AND commitment IS NULL))
);

CREATE FUNCTION message_permit_lab.reject_change()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION message_permit_lab.assert_actor(p_actor name,p_read boolean)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_actor, p_read;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION message_permit_lab.publish_source(p_operation uuid,p_permit uuid,p_digest text,p_deadline timestamptz)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_operation, p_permit, p_digest, p_deadline;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION message_permit_lab.revoke_source(p_operation uuid)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_operation;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION message_permit_lab.check_source(p_operation uuid,p_permit uuid,p_digest text,p_deadline timestamptz)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_operation, p_permit, p_digest, p_deadline;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION message_permit_lab.reserve_start(p_refs uuid[],p_frame text,p_source text)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_refs, p_frame, p_source;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION message_permit_lab.confirm_start(p_refs uuid[],p_frame text,p_source text)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_refs, p_frame, p_source;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION message_permit_lab.finish_start(p_permit uuid,p_frame text,p_outcome text,p_commitment text)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_permit, p_frame, p_outcome, p_commitment;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE FUNCTION message_permit_lab.confirm_outcome(p_permit uuid,p_frame text,p_outcome text,p_commitment text)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM p_permit, p_frame, p_outcome, p_commitment;
    RAISE EXCEPTION 'IDE model only';
END;
$$;

CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON message_permit_lab.sources FOR EACH STATEMENT EXECUTE FUNCTION message_permit_lab.reject_change();
ALTER TABLE message_permit_lab.sources ENABLE ALWAYS TRIGGER immutable;
CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON message_permit_lab.revocations FOR EACH STATEMENT EXECUTE FUNCTION message_permit_lab.reject_change();
ALTER TABLE message_permit_lab.revocations ENABLE ALWAYS TRIGGER immutable;
CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON message_permit_lab.starts FOR EACH STATEMENT EXECUTE FUNCTION message_permit_lab.reject_change();
ALTER TABLE message_permit_lab.starts ENABLE ALWAYS TRIGGER immutable;
CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON message_permit_lab.used_refs FOR EACH STATEMENT EXECUTE FUNCTION message_permit_lab.reject_change();
ALTER TABLE message_permit_lab.used_refs ENABLE ALWAYS TRIGGER immutable;
CREATE TRIGGER immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON message_permit_lab.outcomes FOR EACH STATEMENT EXECUTE FUNCTION message_permit_lab.reject_change();
ALTER TABLE message_permit_lab.outcomes ENABLE ALWAYS TRIGGER immutable;
