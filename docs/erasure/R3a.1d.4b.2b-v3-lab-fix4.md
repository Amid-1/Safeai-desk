# R3a.1d.4b.2b — Fix4: Cryptographic Evidence V3 (laboratory candidate)

Base: Fix3.5, commit `bf42ee422be73849caa14333c956b09fc9051c9d`.
Production, merge and PERMIT issuance remain NO-GO. No migration or ACL changes.

## Contract and trust boundary

`LabCryptographicEvidenceV3` accepts only an opaque `Prepared` made by the strict
`prepareTrusted` path. It rejects the legacy synthetic-context path. The earlier
strict Authority V110, Inventory V111, Identity Registry, signed Trust and JDBC
receipt checks are unchanged. The SHA-256 of exact `Prepared.bytes()` commits to
all of its canonical context, intent, event IDs, receipt and timestamps. The
manifest binding commits to the independently recomputed manifest digest, not a
new unchecked list of UUIDs. The digest is not a bearer credential.

This is a distinct, lab-only signed-commitment format, not a production
`ChatExecutionPermitVerifier.Proof`, not `ChatExecutionSourceEvidence`'s source
assertion and not a signed statement of real MFA. The step-up events remain
synthetic. Signer callbacks receive a canonical statement; they do not prove
that the signing operator independently authenticated its semantic contents.
Production identity/manifest/decision signers must independently authorize and
validate their own inputs before any real evidence issuance.

Three Ed25519 signatures, in order: IDENTITY, MANIFEST, INDEPENDENT_DECISION.
Each statement binds purpose, pinned key ID, operation, role-specific evidence
reference, deployment UUID, revision, snapshot SHA-256, exact candidate SHA-256,
previous-link digest, issuedAt and expiresAt. Genesis is 64 lowercase zeroes.
The chain link is SHA-256 over a separate domain, length-prefixed canonical
statement bytes and the raw 64-byte signature. This binds the complete preceding
chain to the final commitment. Statement domain:
`SAFEAI_LAB_SOURCE_EVIDENCE_V3_SIGNED_COMMITMENT_V1`. Chain domain:
`SAFEAI_LAB_SOURCE_EVIDENCE_V3_CHAIN_LINK_V1`. Fields are ordered, big-endian,
DataOutputStream modified UTF (all statement string fields are ASCII), UUIDs as
two signed 64-bit words, instants as seconds + nanoseconds. Signatures and
digests use fixed-length lowercase hexadecimal. Statement transport is bounded
at 1024 bytes and must round-trip exactly; trailing bytes, noncanonical times,
wrong roles and malformed lengths are rejected. Golden vector (independently
encoded with Python struct, 357 bytes):
`c7e0c97e168930168ae5b05b0374bf2876bfc243a35861726c70162f4430ae3f`.

Only three purposes are permitted; PERMIT cannot be requested. The verifier uses
only public keys from freshly authenticated Trust observations and checks the
exact local Prepared. Signing is one attempt per purpose, without retries or a
partial bundle on failure. Public-key-only re-verification needs no signer.
Every collection rereads Trust, and full verification rereads it before and
after verification. Expiry is bounded by the original Prepared deadline and
key/snapshot windows; no fresh read extends that original deadline. Wall-clock
boundary checks fail closed; this is not a hard deadline for arbitrary signer
callbacks or filesystem I/O. The original source rechecks occur in prepareTrusted;
this verifier does not independently requery Authority, Identity or Inventory.
Repeated verification is non-executable; a signed bundle is not replay state.

## Process isolation in disposable V111 acceptance

The existing two-database positive case now obtains three distinct ephemeral
public keys from three separate one-shot signer JVMs. The separate root publisher
signs those keys into the existing snapshot, without receiving their private
keys. The signers receive no database credentials in their explicit environment;
only bounded canonical lab request bytes are passed through disposable directories.
Each signer parses the exact canonical role statement and accepts only its role
and test key ID. Each publishes one signature, then exits. No private key file,
PERMIT signer, HTTP endpoint or production signer is added. The fixture shares an
OS user and filesystem; it is process separation, not independent administrative
or hostile-host isolation. The Python runner checks all signer exit codes and
exact public-file sets. A tampered signature must fail for the same real Prepared
and receipt; the original replay, reconciliation, crash and restore checks remain.
The mandatory Backend marker is:

```
V111 TWO DB CRYPTO EVIDENCE PASS: 3 isolated signer JVMs; strict receipt binding; tamper denied; no PERMIT
```

The 10 previous real two-database cases remain mandatory, not counted again as
new tests. The signers are test-only and explicitly prohibited from the runtime
JAR. There is no production endpoint or automatic invocation of the new collector.

## Validation and acceptance

Executed in build environment: 735 autonomous Java checks including 132 crypto
checks; real Ed25519 and three separate signer JVMs using simulated JDBC;
108 Python CI tests; 20 infra security-policy tests; 10 validation gate tests;
strict Java 21 compilation of Attestation and V111 JDBC child; Backend Java
syntax parse only. Canonical and key/role/receipt/intent/link/signature mutations,
source failures, stale trust, rotation/revocation, missing/duplicate/reordered
proofs, expiry/rollback and transport replay tested. New CI requires 10 JUnit
wrappers, the exact new crypto marker, and source-specific coverage minima
LINE 85%, BRANCH 70%, INSTRUCTION 85%. Old thresholds remain unchanged; exclude
both new crypto and Trust Reader from the old baseline numerator/denominator
so their coverage cannot compensate for regression. These percentages are
configured targets; actual JaCoCo coverage is not measured in this environment.
Maven, PostgreSQL, Docker and actual two-database signed receipt integration were
not executed here. Real test logs and CI are required before acceptance.

Commands from repo root (first install with audit/apply/audit):

```bash
set -o pipefail
bash attestation-service/run.sh test 2>&1 | tee "$HOME/safeai-fix4-java.log"
python3 -m unittest discover -s .github/scripts -p 'test_attestation_ci.py' -v
cd backend
./mvnw --batch-mode --no-transfer-progress \
  '-Dtest=ChatExecutionV106MigrationIT#v111ProvisioningUpgradeAndInventoryIsolation' \
  clean test 2>&1 | tee "$HOME/safeai-fix4-selected.log"
cd ..
python3 attestation-service/test_postgres.py 2>&1 | tee "$HOME/safeai-fix4-psql.log"
bash attestation-service/maven.sh clean verify 2>&1 | tee "$HOME/safeai-fix4-maven.log"
python3 .github/scripts/check-attestation-reports.py \
  --java-log "$HOME/safeai-fix4-java.log" --psql-log "$HOME/safeai-fix4-psql.log" \
  --maven-log "$HOME/safeai-fix4-maven.log"
cd backend
./mvnw --batch-mode --no-transfer-progress clean verify 2>&1 | tee "$HOME/safeai-fix4-backend.log"
cd ..
python3 .github/scripts/check-v111-inventory-reports.py backend/target/surefire-reports --full
python3 .github/scripts/check-maven-reports.py standard
python3 .github/scripts/check-backend-test-discovery.py
python3 .github/scripts/check-backend-coverage.py --check
```

Expected Backend 3287 tests, 0 failures/errors, six reviewed skips; five V111
cases, all ten two-DB cases; 735 Java, 108 Python, 10 JUnit, 202 SQL, 19 real
Flyway, 12 existing JDBC checks. Do not push until acceptance passes. The final
Trusted Source Evidence V3 review must explicitly account for real step-up,
independently enforced signer policies, durable external anti-rollback witness,
true atomic execution, and the original full extended acceptance matrix. A
signed laboratory commitment alone cannot close those requirements.
