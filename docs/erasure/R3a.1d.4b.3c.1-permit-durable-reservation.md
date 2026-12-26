# R3a.1d.4b.3c.1 — Durable Reservation Integration (laboratory candidate)

Base: `d315a2539c38c4ef2c1f255d8365a09a593b238c` (3b).

## Boundary and scope

Connect the existing `ChatExecutionPermitIssuer` to the existing `ChatExecutionPermitJournalLab` and unchanged V3 `permit_issuance_lab.reserve` in a separate disposable PostgreSQL 16 cluster. The accepted 3a/3b OpenBao tests remain mandatory. No production service, real user identity, real authorization, envelope output, production key, or persistent application database is involved. No new migration, no historical DDL changes, no runtime ACL change. The database and OpenBao are separate disposable containers with loopback-only ports; test JVMs receive only the dedicated reserver password and one-use scoped token on stdin. The fixture uses synthetic source evidence and a fresh ephemeral trust root; these are not production proofs.

The V3 reservation ledger is immutable and is the durable record that an attempt has been burned. It is not a record that a signature was produced or delivered. The next 3c.2 increment must add a separate append-only signing outcome/reconciliation journal after reviewing the schema and ACL contract; it must not reclaim a reservation. True on-wire ambiguous COMMIT, broader database/KMS crash handling and anti-rollback of older backups remain open. No new application migration V112 is needed here.

## Live acceptance

The existing lab runner `python3 attestation-service/test_permit_openbao.py --live` compiles the original reviewed Backend core and JDBC adapter in a disposable Maven tree; no projections are used in live acceptance. It creates a new PG16 container using the previously reviewed pinned pgvector image, applies the original bootstrap and V1–V4 via transactional psql under the dedicated migrator, disables that login and enables only the test reserver with a randomly generated SCRAM credential. Existing independent Maven/Flyway acceptance remains required separately. The dedicated core key is `lab-issuer-core`, using the existing scoped one-use OpenBao tokens. No additional key access is granted.

| Scenario | Durable reservations | References | Expected successful KMS calls | Outcome |
|---|---:|---:|---:|---|
| Success | 1 | 11 | 1 | VERIFIED_ENVELOPE_ONLY inside JVM |
| Concurrent two issuers, barrier before SQL, shared source event | 1 | 11 | 1 | One verified, other SQLSTATE 23505 |
| Actual JVM halt(74) after successful reservation and before signing | 1 | 11 | 0 | New process denied |
| Deliberate loss of successful KMS response after HTTP read | 1 | 11 | 1 | No released envelope, new process denied |
| Injected loss of COMMIT acknowledgement after actual JDBC success | 1 | 11 | 0 | No signing, new process denied |
| Total | 5 | 55 | 3 | No released PERMIT |

Every scenario: the JVM emits only SHA-256 of the reservation ID, canonical reservation digest and exact sorted eleven UUIDs (plus a status marker). A separate SQL observer checks the exact fingerprint, one new reservation with eleven references, unchanged previous records and no orphan/partial rows. The observer also attempts exact original reservation replay (same permit, digest and eleven refs, with a fresh valid deadline): SQLSTATE 23505 required. A fresh JVM then uses a new synthetic candidate sharing the already burned event UUID and a newly minted one-use KMS token, must reach JDBC and get SQLSTATE 23505 before signing. OpenBao administrative token lookup checks unused versus spent token; unused tokens are revoked without signing and spent tokens are denied another signing request. The concurrency test uses two independent issuer instances, two JDBC connections and two scoped tokens in one JVM, not two OS processes; the restart tests use separate JVMs.

A latest custom pg_dump is restored transactionally into a recreated database of the same name **inside the newly created disposable container only**. Roles remain in that disposable cluster. Object ownership, grants, triggers are restored without `--no-owner` or `--no-acl`; database CONNECT grants are restored from the existing reviewed bootstrap contract. Verify exact journal rows, append-only triggers and denied raw operations; all five events are replayed from separate JVMs with fresh tokens and denied. This is not a restore of cluster-wide roles or a trusted monotonic checkpoint and does not prove anti-rollback of an older backup.

The deliberate lost-ack test injects SQLSTATE 08006 after the JDBC method actually returned success. The response-loss test discards the actual successful response after reading it. Neither pretends to reproduce a real network failure at an arbitrary byte boundary. The actual halt test uses exit code 74 and is independently checked. No signature/envelope/token is printed. The SQL observer is a separate trusted test administrator, not accessible to the JVM's reserver role. Production audit and semantic source admission remain blocked.

## Mandatory markers and tests

`DURABLE ISSUER OFFLINE PASS: 7 checks; simulated journal; no released PERMIT`

`OPENBAO DURABLE RESERVATION LIVE PASS: 5 reservations; 55 refs; 3 KMS calls; no released PERMIT`

All intermediate scenario, ACL and restore markers must occur once, in exact order. The final gate retains all 3a/3b markers and rejects older reports. Full reviewed source manifest adds the durable JVM probe. The report gate is a completeness check, not an external attestation of report authenticity.

Expected local counts: 744 prior Attestation Java checks, 19 boundary checks, 18 issuer checks, 7 new durable harness offline checks, 132 Python CI tests; 3287 Backend tests, six reviewed skips; ten Attestation JUnit suites, prior SQL/JDBC/Flyway gates unchanged. Final full marker: `TRUSTED SOURCE FINAL FULL LAB PASS: 252 reviewed files; no PERMIT; Production HOLD`.

Packaging environment: compiled original issuer/JDBC adapter with Java 21 strict lint, using the same two record projections for Spring-associated containers as 3b (not shipped). All 7 new offline checks, 18 previous issuer checks, 19 boundary checks and 744 existing checks passed; 132 Python tests passed. Additional subprocess validation exercised the actual JDBC adapter against a temporary simulated JDBC driver with a persisted local file and a mock HTTP Transit producing real Ed25519 signatures; actual JVM halt and separate replay processes passed. This is not PostgreSQL or OpenBao acceptance. Real Maven, PostgreSQL, OpenBao, Docker and JaCoCo remain to be run locally and remotely. Do not merge or deploy. Production HOLD.
