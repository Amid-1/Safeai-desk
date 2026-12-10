# R3a.1d.4b.2b — Fix3.1: Authority JDBC hardening

Статус: Fix3.1a offline PASS; Fix3.1b backend PostgreSQL integration tests authored,
execution pending. Production HOLD. Ни один HTTP endpoint, production signer, worker,
DDL, migration or runtime ACL is enabled or changed.

Baseline: Fix2 source archive, corresponding to `b263ece2189f87dc06beff9ea4b6c948d5628762`.
GitHub PR #19 head `183b68c1e3f89f0193aaa4c74fff8f02dc63600c` (10/10 workflow success
before Fix3.1); comparison showed frontend and infrastructure-only changes.

## Contract

- `ChatExecutionAuthorityReader` remains the one backend-owned Java SE contract;
  Maven stages an exact source copy for Attestation, not a backend JAR.
- The source still executes only `public.observe_execution_authority_v109(?,?,?)`,
  whose definition is hardened by V110. The server checks actual session_user,
  isolated source privileges and READ COMMITTED. The reader also rejects
  non-autocommit and non-READ-COMMITTED JDBC connections before preparing the call.
- Every returned numeric field is checked with `ResultSet.wasNull()` immediately
  after `getLong()`. Genuine zero versions are allowed except grant revision.
  Reject negative versions, zero grant revision, NULL/nil UUIDs, NULL timestamps,
  invalid digest, non-independent actors, non-positive or over-24-hour remaining grant window.
  Empty result denies at the V3 boundary; duplicate rows and JDBC failures throw.
- `LabSourceEvidenceV3.current` now acquires two independent observations per cycle.
  The second call follows the second Identity and context reads. Both must match
  the binding, hold revision, time window and the same grant ID, revision and expiry;
  source timestamp regression denies. `LabCandidateHandoff` calls current both before
  and after the JDBC consumption. Hence a successful prepare uses four Authority
  acquisitions. With the existing non-pooled LocalDataSource each is a distinct
  physical connection; arbitrary DataSource implementations guarantee only a new
  acquisition, not a distinct physical socket. No caching, auto-retry or unconsume.
- Diagnostic domain and canonical bytes remain unchanged. No trusted signature
  or execution permit is produced. Reads across databases are not atomic.

## Tests and mandatory gates

Offline run on OpenJDK 21: 327 checks (236 existing plus 91 new).
V3 suite 120 checks, including 91 simulated Authority JDBC tests. Test cases cover
all 12 nullable versions, genuine zero versions, invalid IDs and timestamps,
duplicates, missing rows, query/connect/close failures, exact isolation and query
contract, four acquisitions, changed grant/versions/digest/epoch/hold and time,
revocation before and after consumption and absence of a second consume.

Backend `ChatExecutionAssessmentIT`: nine new mandatory methods exercise the actual
V1–V110 migrations with the existing disposable Testcontainers fixture. The real
source login is `safeai_erasure_authority_source`; the separate fixture migrator
creates/revokes grants. Source does not receive the migrator or root connection.
No role privileges are changed. Positive observation, replacement grant, expiry,
role/table ACL, real SQL isolation guard, app login denial, hold, resource/user/org
versions, revoked reviewer, withdrawal. `check-v110-authority-reports.py` requires
all nine named cases, no failure/error/skip/flaky result, in Backend CI. These
methods have NOT been compiled against the full backend dependency set or executed
here (Maven/Docker/PostgreSQL unavailable). They are acceptance candidates, not evidence of PASS.

Existing 202 PostgreSQL + 19 Flyway + 12 real Attestation JDBC scenarios remain
mandatory. Those 12 still use synthetic Authority/Inventory/Trust. The new backend
V110 tests and offline V3 tests do not prove a single real two-database V3 handoff
in a separate Attestation process; that is the remaining Fix3.1b integration task.

Attestation report validator requires the 91-case Authority marker in both logs
and JUnit; raises all package floors to exact Fix2 JaCoCo measured counters:
LINE 682/927, BRANCH 561/911, INSTRUCTION 4644/6116. New independent contract floors
are Fix2 measured LINE 14/45, BRANCH 32/66, INSTRUCTION 219/380; they did not exist
before. No threshold is reduced, and denominators cannot shrink. Actual new
coverage remains unknown until Maven verify. 39 Python gate tests passed locally.

## Remaining risks

No protection from compromised DBA, restoration of older databases, or distributed
TOCTOU guarantee. External anti-rollback witness, independent Inventory and Trust
readers, cryptographic Evidence V3, signer, protected TLS/mTLS, and atomic execution
worker remain required. True network failure during commit remains separate from
Fix2 simulated close/crash. Do not merge/deploy based on this patch alone.
