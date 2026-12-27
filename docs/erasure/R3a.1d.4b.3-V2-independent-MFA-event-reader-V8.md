# R3a.1d.4b.3 / V2 — независимый committed MFA Event Reader V8

**Статус: LAB implementation / acceptance pending / NO PERMIT / Production HOLD.**
V1–V7 unchanged byte-for-byte; no application database DDL.

## SQL and provisioning

- Fresh isolated PostgreSQL 16 lab: bootstrap creates a thirteenth NOLOGIN role
  `safeai_mfa_event_reader`. Existing lab V7: administrator verifies backup and
  exact existing Flyway checksums before one-time transactional
  `sql/bootstrap/upgrade-v7-mfa-event-reader.sql`. Do not rerun fresh bootstrap
  or run on a production database. Upgrade script checks exact V1–V7 history;
  it does not itself reproduce Flyway checksum validation.
- V8 is additive, owner DDL under the reviewed migrator, restricted to lab DB,
  primary, dedicated disabled reader with no memberships and no pre-existing
  schema/table/column/sequence/function privileges. Grants only schema USAGE
  and EXECUTE on its own function. V6 privileges are unchanged.
- Snapshot projects only two events from a committed persistent receipt joined
  to exact consumption, intent, challenges, events and active identity registry
  at the same epoch. Returns exact subject UUIDs, nonce/token SHA-256 commitments,
  authentication times and observation deadline. Does not expose tokens or
  canonical protected payloads and cannot consume or sign.
- Denies stale registry, revocation, uncommitted/rolled back receipt, wrong IDs
  or intent digest, legacy intent lifetime >120s, clock/chronology failures,
  expiry, foreign ACL grants, grant option, unsafe role or session mode. Stable
  statement snapshot, no explicit row locks; deadline min(intent expiry,
  consumption+15s), bounded locks and fresh observations.

## Java

`JdbcMfaEventReader.local` creates a dedicated unpooled loopback-only read-only
pgJDBC connection with timeout, READ COMMITTED, autocommit and exact row
validation. Brackets read using two server clock samples, closes all resources
before success, and conservatively projects remaining DB time to local start.
No retries, no reusable credential output, no raw error text.
`LabCanonicalMfaAdmission.local` uses that concrete adapter and continues to
compare exact retained policy-checked event commitments and independently
validated V6 receipt and semantic source checks.

## Acceptance

- 48 standalone simulated JDBC scenarios; previous issuer/witness/MFA offline
  suites remain intact.
- 44 SQL checks and real pgJDBC fixture scheduled by existing disposable
  PostgreSQL/Maven gate; exact V7 role upgrade, revocation and deadline, writer
  and V6 isolation, unchanged event/signing ledgers and Flyway V9 rollback probe.
- V111 restore gate must show V1–V8 history and restored ACL fingerprint.
- New source-specific coverage floors; preserve all old coverage floors.
- SQL and runtime classes are reviewed by the exact lab SHA manifest.

The preparation environment lacks Docker, PostgreSQL, Maven and full JDK.
Local Java compiler-module checks run with source/target 21; core supplemental
check uses two exact type-only projections for Spring-associated records.
Live SQL, real pgJDBC, full Maven/JUnit and new commit CI remain required.
A V8 snapshot proves committed visibility, not protection against PostgreSQL
owner/superuser tampering or rollback. The retained strict MFA pair, signed
policy and independent semantic gates remain mandatory; no production credential
or runtime is added. Real IdP realm measurement and mapper, isolated KMS/custody,
live source composition and end-to-end testing are next. No production deploy,
merge authorization or permit emission from this patch.
