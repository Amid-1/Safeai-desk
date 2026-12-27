# R3a.1d.4b.3 — MFA source wiring / inspection correction

## Scope and invariants

- Move the three independent MFA components out of the manually compiled
  issuer directory into Attestation's existing Maven main source root. The five
  common lab-only classes used by the offline suite are moved into Maven test
  sources; the gateway signer harness remains separate and compiles real
  Backend contracts. No suppression, new backend dependencies or
  production entry point.
- JdbcMfaEventReader: tail < 0 || tail > elapsed also denies negative
  elapsed; SQLException | RuntimeException is the actual JDBC exception
  boundary. Interruption checks before and after the read remain with flag
  preserved. Use invalidUuid/invalidDigest; do not change validation.
- Standard Maven JUnit and run.sh test must both run all 22 canonical MFA
  checks. Preserve historical coverage floors separately from newly included
  sources; all three must have actual covered counters.
- Package verification requires the three runtime diagnostic classes and
  prohibits the moved fixtures, canonical admission/floor and tests.
- No changes to backend migrations V1–V111, Attestation V1–V8, production
  schema, migration checksums, or prior independent witness publisher logic.

## Executable JDBC identity probe

Use existing disposable PostgreSQL inside the OpenBao boundary test after the
journal restore checks. A separate Java process provisions a fresh intent and
commits two authentic RSA-signed synthetic tokens via the real registry/step-up
writer. Diagnostic trust, authority and inventory are explicitly simulated, with
real disposable Ed25519 signatures. V6 independently reads the committed
receipt. LabCanonicalMfaAdmission.local() constructs a fresh dedicated V8
reader; LabCanonicalIdentitySource.attest checks it before and after signing,
and the existing Backend verifier validates challenge-bound signed identity.
The probe must deny signing when the V8 credential is wrong and after its login
has been disabled, before the original source deadline. The parent asserts
unchanged event/receipt and signing ledgers across the denial. The entire
scenario releases no PERMIT and does not execute erasure.

The final lab gate requires the exact live marker once, ordered within the
existing OpenBao acceptance results. An offline-only report or a simulated
marker cannot pass the checker. A production rollout is not part of this patch.

## Verification status

Local preparation: autonomous Java suite (actual Attestation sources;
JDK compiler module source/target 21), supplemental issuer compilation with
two exact type-only projections for Spring-associated records, and Python
gate tests. Full Maven, JUnit/JaCoCo, Qodana, Docker, real PostgreSQL JDBC probe
and OpenBao live tests must be run on the developer machine or CI. The patch
does not claim these passed. Actual independent Keycloak WebAuthn/AMR
observations, external purpose-specific KMS, production runtime/replay and
concurrency remain outstanding. Production HOLD.
