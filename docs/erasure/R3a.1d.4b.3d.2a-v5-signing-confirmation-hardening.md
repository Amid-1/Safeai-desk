<!-- SafeAI-Desk/docs/erasure/R3a.1d.4b.3d.2a-v5-signing-confirmation-hardening.md -->
# Additive V5 journal hardening (V7)

Status: candidate; LAB ONLY / NO RELEASED PERMIT / PRODUCTION HOLD.
Base: 09436418ee492e4daf2b7625a86825a16b25cbc1. V5 has been applied; V1–V5 remain byte-identical.

## Findings and scope

V5's `confirm_signing_start` and `confirm_verified_outcome` sample time before
reading the relevant relations. A relation lock or delayed SELECT can carry
that observation past its deadline. This is a SQL-level stale-success risk;
existing Java issuer revalidation is not removed or claimed to be bypassed.
V3 `reserve` also lacked the V5 full journal ACL audit and function-level lock bound.
The V5 journal audit did not require the exact runtime function lock configuration
or check additional cross-schema grants for all four signing roles.

V7 replaces six existing function bodies in place under the same owner, signatures,
ACLs and OIDs. It introduces no tables, new permissions, data rewrite or signer.
It performs a post-read clock/deadline check, uses a single post-write time sample,
rejects confirmation from a transaction with an assigned write XID,
requires primary DB and exact reviewed function settings, binds reserve to the
same catalog guard with a 2s lock bound and rejects foreign schema/object ACL drift.
It requires all four runtime signing roles NOLOGIN and no sessions under those
roles during migration. The existing V5 catalog guard must pass before any change.
V6 remains unpublished and receives the same explicit 2s lock bound/config check.

## Existing V5 lab

Never edit V5 or run `flyway repair` to accept modified bytes. Take and verify
backup, stop all clients, verify exact V1–V5 Flyway history/checksums. If the receipt
reader role is absent, the new guarded `sql/bootstrap/upgrade-v5-receipt-reader.sql`
provisions only the NOLOGIN role and database CONNECT, as a separate privileged
maintenance step. It refuses existing roles, other history and unsafe targets.
Fresh disposable bootstrap already provisions the role. Do not rerun it on a
persistent cluster. Only reviewed Flyway migrations V6 then V7 may change schema.

## Acceptance

V6 has 73 SQL checks; V7 has 39 SQL checks, including negative migration actor,
open sessions despite NOLOGIN, pre-existing ACL drift, exact historical ledger,
function settings drift, cross-schema/column/function grants, fresh exact reads,
same-transaction uncommitted confirmation denial, terminal start denial,
and actual relation-lock waits spanning expiry for both confirmation functions.
The test verifies a real wait before expiry and observes completion after expiry.
The catalog guard now checks all 16 V3/V5 primary/unique/foreign keys by ordered
column names, referenced table/columns, immediate validation, FK actions and
valid backing indexes. It also checks the four internal enforcement triggers
per FK. This detects accidental same-name key replacement or disabled FK
triggers in the privileged maintenance boundary, not arbitrary superuser attacks.
Six additional real SQL checks cover the altered FK mapping, CASCADE, deferred
FK, wrong unique column, disabled internal FK trigger and recovery to the exact
catalog. OpenBao also tests same-name CASCADE drift before and after restore and
compares function AND constraint definitions. Old 32-check SQL reports and the
previous V7 OpenBao marker are explicitly rejected. V7 candidate bytes may be
replaced only before any retained database has applied V7; otherwise use a new
additive migration and a separately reviewed upgrade path.
The V5→V6 role provisioning path is exercised by three additional real Flyway
migration checks. Existing 202 PostgreSQL scenarios and OpenBao tests remain.
The OpenBao live gate now requires a new V7 marker after checking the actual
confirmation functions and reserve ACL behavior before and after restoration.
The real Flyway failed-migration rollback probe moves to V8. Full Backend V111
E2E and both restore histories must be V1–V7; previous reports do not qualify.

No claim of protection against a privileged DB owner, arbitrary host compromise,
backup rollback or a forged verifier role assertion. SQL does not verify Ed25519;
separate Java verification and runtime isolation remain mandatory. A post-read
clock check does not eliminate later TOCTOU/COMMIT acknowledgement uncertainty.
The 2s lock timeout bounds lock acquisition, not total query time. Actual JDBC
query/network limits and independent source revalidation remain required.
No executable PERMIT or production release until all remaining gates pass.

Relation-kind regression: PostgreSQL may reorder Boolean predicates. V6 and V7
use CASE around kind-specific privilege checks; ordinary indexes do not reach
sequence or column ACL functions. A real sequence with a deliberately excessive
grant must still cause SQLSTATE 42501. V6 checks pre-migration and runtime drift;
V7 checks signing-role drift. Actual PG16 acceptance remains mandatory.
