-- IntelliJ DDL model only. Never execute against a database or as a migration.
-- Column definitions from the disposable SafeAI Attestation V8 schema export.
-- Flyway owns the real history table. This is not a full database/ACL snapshot.
CREATE SCHEMA attestation_history;

CREATE TABLE attestation_history.flyway_schema_history (
    installed_rank integer NOT NULL,
    version character varying(50),
    description character varying(200) NOT NULL,
    type character varying(20) NOT NULL,
    script character varying(1000) NOT NULL,
    checksum integer,
    installed_by character varying(100) NOT NULL,
    installed_on timestamp without time zone DEFAULT now() NOT NULL,
    execution_time integer NOT NULL,
    success boolean NOT NULL
);
