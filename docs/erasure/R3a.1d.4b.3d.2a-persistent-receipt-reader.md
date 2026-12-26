# R3a.1d.4b.3d.2a — Independent committed receipt SQL boundary

Status: candidate; LAB ONLY / NO RELEASED PERMIT / PRODUCTION HOLD.
Base: 09436418ee492e4daf2b7625a86825a16b25cbc1 (3d.1).

This additive first checkpoint of 3d.2 implements a database read boundary,
not the complete independent identity admission mechanism. The next checkpoint
must implement the independent Java adapter and prove the real JDBC path.

## Boundary

* V1–V5 remain byte-identical. Backend migrations and production runtime remain unchanged.
* `safeai_receipt_reader` is provisioned NOLOGIN, NOINHERIT, NOSUPERUSER,
  NOCREATEDB, NOCREATEROLE, NOREPLICATION, NOBYPASSRLS, without memberships.
  The existing fresh disposable bootstrap provisions this role and CONNECT only.
  An existing V5 Flyway lab needs the reviewed `sql/bootstrap/upgrade-v5-receipt-reader.sql`
  provisioning step if the new role is absent, before applying V6; the migrator cannot create roles. Do not rerun fresh bootstrap on
  an existing database or use this as a production provisioning instruction.
* V6 rejects a pre-enabled or privileged reader, pre-existing lab ACL access,
  unsafe migration target and owner default ACL drift. It adds one SECURITY
  DEFINER function; no new tables, no receipt mutation, no new signing authority.
* `persistent_intent_lab.read_committed_receipt(operation, permit, digest,
  owner_event, approver_event)` is the only new granted function. It uses
  `session_user`, a fixed search_path, the existing actor guard, READ COMMITTED,
  an explicitly read-only transaction, primary database and durable settings.
  Direct table/column access, other reviewed-schema function access, role drift
  or unexpected schema access by the reader deny the observation.
* STABLE reads a single invoking-statement snapshot. It joins intent, receipt,
  exact legacy consumption row, both challenges, both events, both current
  bindings and the current registry epoch. It checks matching IDs and digest,
  canonical intent hash and the embedded context hash, challenge scope/roles,
  event chronology, absence of revocations and tenant/actor separation.
* Returns bounded registered canonical bytes, both actor records and exact
  timestamps only for the matching receipt, not raw token digests or nonces.
  Missing, legacy-only, expired or mismatched records return zero rows.
  Invalid privileges raise an error. Re-reading never consumes events.
* Observation is bounded by the earlier of intent expiry and committed
  consumption time + 15 seconds. The conservative observed_at is statement start.
  End-of-read clock and deadline are checked before returning any row.

## Remaining trust conditions

This does not prove cross-call monotonicity, source authenticity to arbitrary
Java callers, or atomicity between a subsequent verification and signing.
A real JDBC adapter must use a separate credential, a fresh autocommit
READ COMMITTED read-only connection, exact single-row decoding, canonical
byte comparison against the original registered intent, bounded query/network
wait, pre/post read clock checks, and retain the original 3d.1 deadline.
It must reject close/transport failure and must not treat a recovered receipt
as permission to retry a consume/sign operation after ambiguous commit.
The current snapshot does not prove the registry remains current after return;
3d.5 and Replay & Concurrency Security remain mandatory. No protection against
compromised privileged DB administration or old-backup rollback is claimed.
No change to the existing issuer, cryptographic domains, KMS or production API.

## Acceptance

Existing psql and real Flyway harnesses execute V6 and a mandatory new 73-check
receipt reader suite, including fresh committed read, legacy-only, rollback,
identity revocation within the live window, expiry, substituted IDs/digest,
read-only/isolation/ACL and repeated read without ledger mutation.
The Flyway rollback probe moves to V8; V1–V7 are validated, previous regression
suites remain required. Report gate rejects missing/duplicate new suite markers
and old migration counts. Python gate tests include mandatory V6 and new markers.
The old OpenBao harness migrates the current full reviewed lab schema.

The 73 SQL checks and real Flyway/restore checks require an actual disposable
PG16 environment; passing Python syntax/report-fixture tests alone is not SQL
acceptance. No manually applied migrations, commit/push or deployment before
local full gate and staged patch audit. This checkpoint does not close 3d.2.

## Hardened candidate review

The read function additionally rechecks the exact V4 fixed-layout canonical
prefix, operation/permit, epoch, actor suffix and identity fields, creation and
expiry bytes, authentication precision, challenge recording bounds, and the
original five-minute consumption bound. No claim is made that the unchecked
authority/grant/trust fields have independent provenance. The reader rejects
extra ACLs in non-system schemas, sequence access, delegation and unexpected
function grantees, including PUBLIC. Empty ACL arrays are normalized without
suppressing nonempty grants. The E2E and backup/restore harnesses require the
exact reviewed migration sequence, including V7, rather than a hard-coded five.
The 73 SQL assertions include concurrent uncommitted receipt visibility, rollback,
exact returned bytes/actors, independent epoch drift before expiry, delegation,
column/schema/function ACL drift, default ACL and nontransactional DDL rejection.
Neither a successful snapshot nor read-only privileges establish future identity
freshness or defeat privileged administrators; later gates remain mandatory.

The full Backend report gate requires a new V7 history marker after the live
source and both restored databases have passed exact history and Flyway checks.
Old Backend reports are invalid for this checkpoint; rerun clean verify.

V7 also adds journal confirmation hardening; see the companion security review.

Relation-kind regression: PostgreSQL may reorder Boolean predicates. V6 and V7
use CASE around kind-specific privilege checks; ordinary indexes do not reach
sequence or column ACL functions. A real sequence with a deliberately excessive
grant must still cause SQLSTATE 42501. V6 checks pre-migration and runtime drift;
V7 checks signing-role drift. Actual PG16 acceptance remains mandatory.
