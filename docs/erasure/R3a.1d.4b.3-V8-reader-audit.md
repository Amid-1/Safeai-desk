<!-- SafeAI-Desk/docs/erasure/R3a.1d.4b.3-V8-reader-audit.md -->
# R3a.1d.4b.3 — V8 MFA reader audit and adversarial acceptance

Reviewed migration (unchanged byte for byte):
attestation-service/src/main/resources/db/migration/V8__committed_mfa_event_reader.sql

Reviewed Java adapter:
attestation-service/src/main/java/ru/safeai/attestation/JdbcMfaEventReader.java

## Findings

V8 provides a bounded, read-only projection of an already committed MFA pair.
It is not a token validator, a PERMIT issuer, a replay reservation, or a
production migration. A direct SQL caller must be the segregated reader role.
The isolation requirement is enforced by identity_binding.assert_actor;
the JDBC adapter additionally insists on a new autocommit connection and
READ_COMMITTED. Function owner, volatility, search_path, lock timeout, EXECUTE
ACL, schema/database/column/table/sequence/function privileges, registry epoch,
actor linkage, chronological ordering, revocation and the source deadline
are checked. The SQL result exposes only the intended metadata/commitments.
It does not expose a JWT or a signing secret.

The join cardinality is secured by the primary keys and unique constraints
in V1/V2/V4. V8 relies on the immutable records produced through the trusted
write functions and on V6/semantic verification in the enclosing signer
path. It does not independently reconstruct the entire authority/trust
context or validate a cryptographic MFA token from its digest.

V8 is intentionally left byte-identical: even an added source-path comment
would change a Flyway checksum on an already applied database. All new or
modified Java files have a repository-relative header. The migration path is
recorded above instead. Never replace a deployed version; use an additive
migration for a future change in SQL behavior.

## Transaction guarantee and production boundary

PostgreSQL STABLE functions read the calling statement's MVCC snapshot.
A separate read-only reader can see the last committed version while a revoke
transaction is open. After the transaction commits, a fresh READ COMMITTED
read must deny. V8 does not lock a registry epoch through remote KMS signing;
a revocation may commit after a statement's snapshot. A 15-second deadline
limits freshness, it is not an atomic authorization or a replay guard.
The JDBC pre/post clock checks and the enclosing signer revalidation do not
make cross-system revocation and signing atomic. That must be specified and
accepted under R3a.1d.5 Replay & Concurrency and the production runtime.
Relevant PostgreSQL 16 docs: transaction-iso.html, xfunc-volatility.html.

The lab-only JDBC URL and roles remain loopback/disposable. Do not treat
SQL digest equality as proof of real WebAuthn or external KMS identity.
Production HOLD.

## Tests

- 132 autonomous JDBC checks (up from 48): named faults, typed result getter
  contracts, strict SQL/query order, exact bindings, exact positive rows and
  calculated deadline, shorter intent lifetime, local clock skew in both
  directions, null/invalid/infinite columns, driver/SQL/configuration/cleanup
  failure, post-sample errors, monotonic rollback, deadline limits,
  interruptions before/during read (including close failure), invalid caller
  and local factory input. Assert each acquired handle is closed exactly once
  by matching counts and prevent retries. No external connection is made.
- JUnit executes exactly the same runner. The report checker rejects any old
  48-check or 44-check report and any missing/duplicate test report.
- 61 real PostgreSQL SQL check groups (up from 44; one group has a positive
  control and 13 malformed input cases). New checks include exact function
  argument/output surface, malformed digests and UUIDs, schema CREATE, grant
  options, database privileges, role inheritance/membership, sequence ACL,
  function lock timeout and volatility drift, the earlier intent-expiry arm
  of LEAST, and an explicit open revocation transaction barrier before commit.
  Post-commit denial is asserted before expiry, and event/receipt and permit
  ledgers must remain unchanged.
- Actual pgJDBC IT checks both exact event IDs, authenticated chronology,
  freshness, wrong digest and wrong role, then rechecks after commitment of
  revocation. Existing real V6 and canonical identity signing gates remain.

## Evidence status

The focused autonomous JDBC tests use actual Java adapter sources and
simulated JDBC. Full Maven, Docker/real PostgreSQL, actual pgJDBC,
JaCoCo, Qodana, and real Keycloak/KMS require the developer machine or CI.
No live database result is claimed for the new cases. A green Java runner is
not a substitute for the live acceptance gate.
