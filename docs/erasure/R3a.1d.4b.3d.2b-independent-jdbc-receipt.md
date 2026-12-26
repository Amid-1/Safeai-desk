# R3a.1d.4b.3d.2b — Independent JDBC receipt and identity verification

Status: candidate; LAB ONLY / NO RELEASED PERMIT / PRODUCTION HOLD.
Base: efc1df6154912597c6476995119f9bce0fa93200 (3d.2a, FULL LAB PASS + CI 10/10).

## Functional increment

The Java adapter now independently reads the exact committed persistent receipt
through V6 on a fresh PostgreSQL connection. It takes the original in-memory
`LabSourceEvidenceV3.Prepared`, not a caller-supplied receipt or a reconstruction
after failed/ambiguous consumption. The earlier preparation deadline is retained.

* Dedicated lab-only datasource uses explicit IPv4 loopback, database
  `safeai_attestation_lab`, role `safeai_receipt_reader`, and the reviewed pgJDBC
  readOnlyMode=always (autocommit must still execute the actual read-only statement).
  Existing datasource defaults for all other roles remain unchanged.
* The adapter requires autocommit and READ COMMITTED, sets read-only,
  bounded socket/network and query waits, and executes only the exact
  `persistent_intent_lab.read_committed_receipt(?,?,?,?,?)` statement and two
  `SELECT pg_catalog.clock_timestamp() AS db_now` clock samples on that same
  connection. No raw table access, fallback, consume, reservation, or KMS operation.
* Exactly one row is required: five receipt identifiers, epoch, all three
  recorded consumption/authentication timestamps, both canonical byte arrays,
  registered intent times and all twelve identity actor fields are checked.
  Identity is reconstructed from JDBC fields, not filled from the intent.
  A nonmatching or missing field denies. The returned identity pair must match
  the original binding and epoch.
* PostgreSQL's statement timestamp must be at or after the pre-query database
  clock sample and at or before the post-query database clock sample; the
  pre-query sample cannot precede the known committed consumption. JVM wall
  time is checked in its own domain from start to post-close. The live fixture
  compares database times to database times and JVM times to JVM times.
  The original cross-domain timestamp comparison intermittently rejected
  fresh reads on the Mac/Docker lab; no arbitrary clock-skew allowance is used.
  SQL's deadline must equal min(intent expiry, committed consumption + 15s);
  the effective deadline cannot exceed Prepared's original, potentially
  shorter, deadline. Both domains must remain before that exact deadline;
  monotonic elapsed time additionally bounds the entire read and the final
  database clock round trip through resource closure (plus a conservative
  microsecond precision guard). Expiry equality, clock rollback, missing or
  duplicate clock/receipt rows and close failures all deny. No automatic retry.
* Observation is an internal metadata snapshot, not evidence, a bearer token,
  admission permission or a signer API. Later reads use fresh connections.
  Cross-call monotonicity and final pre/post-sign revalidation remain 3d.5.
  No trust claim against privileged database tampering, restored old snapshots,
  or malicious in-process code is made.

No migration is added or edited. V1–V7, backend and production API are unchanged.
Existing candidate preparation and issuer behavior are unchanged (one read-only
accessor added). This checkpoint deliberately does not wire the reader into
issuing or signing before the independent authority/inventory and semantic gates.

## Acceptance

- 109 standalone Java checks, also one JUnit wrapper, on simulated JDBC.
  Check all returned fields including NULL and substitutions, credential factory,
  exact scoped request, connection mode, time bounds, close failures and
  no deadline extension even if the original trusted deadline is shorter.
  Includes explicit monotonic rollback and sanitized SQL denial diagnostics.
  Expected aggregate: 898 standalone checks, 12 JUnit wrappers.
- Existing PostgreSQL suites remain 314 plus 15 psql / 31 Flyway checks;
  mandatory real JDBC test runs only in the disposable SCRAM/Flyway harness
  after V7. It prepares via the actual consume path, observes twice using the
  receipt login, observes once more using a test-only JVM clock offset forward
  by one second with the same original Prepared and deadline, denies the
  writer login and then denies the revoked owner
  within the original live window. The independent parent checks full receipt,
  consumption and signing ledgers before/after the reads. No PERMIT.
- Mandatory report markers, coverage floor for the new reader, previous coverage
  floors excluding new reader coverage, packaging and reviewed SHA256 inventory.
  Four new Python report-gate tests: total 164. Previously accepted tests remain.

Expected real JDBC markers (not evidence of an actual run):
```text
COMMITTED RECEIPT JDBC LIVE CASE PASS: exact receipt; fresh read; wrong role denied; revoked identity denied
COMMITTED RECEIPT JDBC POSTGRES PASS: V1-V7; unchanged ledgers; no PERMIT
```

Local acceptance must run the same full gates as 3d.2a (including Backend,
OpenBao, real Flyway, real JDBC, package, coverage, report and source hashes).
Only after full lab success, staged patch identity and remote required CI 10/10
may 3d.2b be accepted. Next: 3d.3 Independent Authority & Inventory Admission.
Do not add another step merely for cosmetic warnings or speculative perfection;
repair demonstrated defects or violated mandatory invariants.
