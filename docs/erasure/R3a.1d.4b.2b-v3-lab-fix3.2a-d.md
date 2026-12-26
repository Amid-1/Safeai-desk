# R3a.1d.4b.2b / Fix3.2a–d — Independent Inventory contract

Status: diagnostic Java implementation, offline PASS; real V111 not provisioned.
Production HOLD. Fix3.2e and live integration acceptance remain open.

## Design decision

The Spring `ChatExecutionInventoryReader` joins the existing assessment, uses
REPEATABLE READ and locks an archived parent. It is not a standalone trusted
reader. Do not import Spring or its application credentials into Attestation.
Reuse the exact existing `ChatExecutionFrozenManifest` and `ChatErasureLimits`
source files rather than invent a second wire format, another row bound or a
parallel hashing implementation. No backend production Java files or historical
migration/ACL files are changed by this patch.

`JdbcInventorySource` (Attestation-only, not externally wired) acquires a separate
connection per observation, requires autocommit + READ COMMITTED and uses an
explicit bounded SELECT contract. It rejects missing/duplicate rows, mismatched
request/organization, invalid UUID, SQL NULL/negative versions, malformed digest,
missing timestamp, invalid array type/index/element/duplicate/overflow, and SQL or
resource-close failures. Every observed metadata field and row ID list comes
from the source; the manifest reference is only a pre-registered correlation ID.
The V1 digest is recomputed in Java. Input list order does not affect the digest.

`LabSourceEvidenceV3.prepareWithInventory` uses the existing persistent receipt
path. It verifies the registered binding, reads Inventory before each context
confirmation and recomputes the exact manifest digest. A successful call reads
Inventory four times: two before atomic consumption and two after. Every read
must finish within its 15 s window; the observation timestamp must lie between
local start and completion. Clock skew may deny a legitimate request; production
clock discipline and end-to-end timeouts must be designed explicitly. Failures
before consumption deny without opening the consumption connection. Failures
later deny without re-consuming or unconsuming the receipt. Existing synthetic
`prepare` is retained for previous lab fixtures only, not a fallback in this
new path. Trust remains an independent future task; no signature or PERMIT.

## Proposed V111 SQL contract — NOT installed by this patch

`public.observe_execution_inventory_v111(p_request uuid, p_org uuid)` returns
zero or exactly one row with explicit columns:

| Column | SQL type |
|---|---|
| request_id | uuid |
| organization_id | uuid |
| owner_id | uuid |
| chat_id | uuid |
| case_version | bigint |
| resource_version | bigint |
| intake_digest | text |
| observed_at | timestamptz |
| message_ids | uuid[] |
| retrieval_run_ids | uuid[] |

Use one STABLE statement snapshot, `statement_timestamp()`, exact request/org
join, `CHAT / REDACT_CONTENT / FULL_CHAT_CONTENT`, SUBMITTED and approved review,
archived AVAILABLE resource, matching expected resource version, scope owner and
organization, and the same redaction predicates as the existing Spring reader
and V86 worker. Inventory is not a substitute for Authority and Identity checks.
Verify live policy and hold conditions or prove their independent Authority
coverage; do not duplicate a weakened authority path. Message rows: same
session/org with content IS DISTINCT FROM '[СОДЕРЖИМОЕ УДАЛЕНО]'. Retrieval rows:
join chat_turns on id/org/user; same session/org/owner and query_text IS DISTINCT
FROM '[REDACTED:SHA256_ONLY]'. Return IDs only, not content or hashes of content.
Use bounded ordered LIMIT+1 probes for each list (10,001), reject overflow before
returning arrays (never silently truncate). Use typed non-NULL empty uuid[] when
no rows need redaction; title is still in scope. The database returns no supplied
manifest digest. This SQL spec is not a deployed or tested function.

## Fix3.2e/f migration and role acceptance

Before making V111 active, audit all offline bootstrap, migration owner, runtime
ACL, reviewed migration manifest, test fixture and production-restore paths.
Provision a distinct `safeai_erasure_inventory_source` with no role memberships,
NOINHERIT/NOSUPERUSER/NOCREATEDB/NOCREATEROLE/NOREPLICATION/NOBYPASSRLS, no DB
CREATE/TEMP or schema CREATE, no direct table read/write, no access to Authority
or execution functions. Use only schema USAGE and EXECUTE on the specific
read-only function. Check effective as well as explicit privileges, session_user,
transaction isolation, safe search_path and migration ownership. Avoid changing
historical V1–V110 or broadening the Authority source/application roles.

A service login is not a per-tenant principal: compromise of the source login
could expose metadata for accessible requests. Keep the login in an independent
trust boundary, restrict network/secrets and investigate stronger challenge-bound
access at the runtime phase. No assertion of DBA compromise or rollback safety.

Run real PostgreSQL V111 cases: valid including empty arrays and exact bound;
foreign scope; wrong resource state/version; missing/changed message/retrieval;
redacted rows excluded; overflow rejected; direct table read/write denied;
app/worker/Authority login denied; unsafe role membership and stale isolation
denied. Then run the separate Attestation JVM with Backend V111 and independent
Attestation DB, including a committed receipt followed by Inventory drift and
replay rejection. Same snapshot for all Inventory fields is required. Repeated
reads across DBs do not prove a distributed atomic transaction; the execution
gate must revalidate at actual mutation time.

## Offline acceptance in the patch environment

- Java 21 `javac --release 21 -Xlint:all -Werror` and autonomous runner: 457 checks
  (327 preserved, 130 new Inventory), including original backend V1 golden digest
  `00d0afeb3b460cc819d5c0e8c0ea307f0adc5732ca138030d614eb4c4518a8e6`.
- Inventory faults at each of four reads; before/after-consumption boundary;
  receipt replay; strict JDBC doubles. No real V111 cases claimed.
- Python report/security regression tests: 46 (39 preserved, 7 new).
- Backend migration sequence 110 and Attestation sequence 4; unchanged reviewed
  migration hashes. No new migration, role, production endpoint or signer.
- Actual Maven/Surefire, real PostgreSQL/Flyway, actual JaCoCo and Docker image
  build/scan are required after install; offline checks do not replace them.

## Coverage gates

Exact Fix3.1 baseline package ratios: 4686/6158 instructions, 572/921 branches,
689/934 lines. Authority source floors: 501/501 instructions, 80/96 branches,
66/66 lines. New minimums (not measured here): JdbcInventorySource 90% instructions,
75% branches, 90% lines; FrozenManifest 80%, 65%, 80%. Existing generated-source
and package completeness and counter reconciliation checks stay mandatory.
