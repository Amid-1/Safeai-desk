# Fix3.4 — Trusted Context Integration (laboratory candidate)

Base: Fix3.3, Git `e40690c00dcd2670ce6ccc6246afb0a9df1aadd4`.
Backend 3287 tests, 3281 passed, six reviewed skips; previous independent Attestation Security CI passed. No new migration, role, runtime setting, HTTP endpoint, signer or execution authority.

## Strict diagnostic path

`LabSourceEvidenceV3.prepareTrusted` takes the concrete `IndependentTrustReader`, not a caller-provided ContextSource. The registered intent is the expected binding, not evidence. The inventory reader independently recomputes the V111 manifest; V110 authority and the independent registry are checked by the existing double-observation logic. On each successful inventory observation, the reader freshly verifies the root-signed snapshot and pin (two pin reads), and compares deployment, revision and canonical digest with the intent. The context uses the verified pin. Authority observations must originate within their individual calls. There are four inventory, trust, authority and registry observations on the normal path (two of each before and two after consumption). No cached success, no retry after failed consumption, no fallback to legacy paths.

The strict path has an overall 15-second freshness window, further shortened by trust observation/key/snapshot expiry, authority grant/observation expiry, intent expiry and the existing handoff deadline. Time is checked before invoking the only JDBC consumption and before returning a candidate. Clock rollback denies. This is a conservative lab freshness check, not a hard I/O timeout or a transaction shared by both databases. The local DB and JVM clocks must agree; skew fails closed. A failure after a committed receipt never undoes or releases it. Candidate bytes use a distinct lab-only domain `SAFEAI_LAB_SOURCE_EVIDENCE_V3_TRUSTED_CONTEXT_CANDIDATE` and encode the shortened deadline. No signature on the candidate and no usable PERMIT. Old synthetic methods remain only for the existing diagnostic fixtures; no fallback from the strict path.

## Live two-database fixture

The Python runner compiles the independent Java sources and launches a separate, ephemeral test publisher JVM without DB credentials. It writes public root configuration, initial and rotated Ed25519-signed snapshots and separate pin files, no private keys. The reader JVM uses these files; the test harness deliberately changes/resets them between isolated operations. This is not independently administered, durable production witness storage. Step-up events remain synthetic; V110/V111, identity registry, intent, atomic consumption and receipt are real JDBC/SQL. The unchanged historical backup/restore and hold checks still run.

| Case | Expected candidate | Durable consumption/receipt/reconciliation |
|---|---|---|
| valid | present | 1/1/1 |
| wrong-manifest | absent | 0/0/0 |
| login-denied | absent | 0/0/0 |
| trust-invalid-signature | absent | 0/0/0 |
| trust-stale-snapshot | absent | 0/0/0 |
| trust-pre-consumption-rotation | absent | 0/0/0 |
| trust-post-consumption-rotation | absent | 1/1/1 |
| post-consumption-hold | absent | 1/1/1 |

Both rotation cases prove the newer signed generation is valid in isolation; it cannot substitute for the intent's original generation. All eight operations must have a real registered intent with matching digest and two events, including denied operations. The independent SQL observer reconciles each count. Hold remains last because it changes the Backend fixture permanently. Real PostgreSQL execution still required.

## Verification

39 new offline checks (real Ed25519, simulated JDBC): exact strict domain, four reads of every independent source, eight pin reads, one receipt call, shortened expiry, four types of trust fault on each read, stale snapshot, wrong intent deployment/revision/digest, absent source, expired before and after consumption, stale authority before and after, clock rollback, independent registry/authority/inventory failure, interrupt and ambiguous receipt. Total 575 Java checks. Ninth JUnit wrapper, exact markers required in offline/Maven/JUnit logs. V111 gate requires eight reconciliations, rejects old synthetic trust summary and contradictory/misplaced evidence, preserves 5 real PostgreSQL methods and requires at least 3287 tests in full Backend reports. Python CI 100 checks. Previous JaCoCo floors unchanged; real Maven coverage unverified. Separate publisher and child compile with Java 21 `-Xlint:all -Werror`; separate-process public file roundtrip verified. No migrations changed.

Still open: real PostgreSQL/Maven/Docker runs for Fix3.4, production witness custody and anti-rollback of the pin itself, root rotation, bounded I/O, independently signed Identity/Manifest/Decision evidence (Fix4), signer and atomic execution. Production NO-GO.
