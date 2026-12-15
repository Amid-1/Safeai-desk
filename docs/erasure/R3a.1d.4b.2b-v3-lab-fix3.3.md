# Fix3.3 — Independent Trust Reader (laboratory candidate)

Base checkpoint: Fix3.2 Final, Git `50f60a60c852a5c9634ef0cd8f0cda56c492934f`.
Inventory local acceptance: 3286 tests, six reviewed skips; five V111 real PostgreSQL cases.
No database migration, role, runtime flag, signing endpoint or execution path is changed.

## Boundary and format

Reuse the exact `ChatExecutionTrustStore` V1 canonical protocol; no second trust
format or copied verification algorithm. Its new `verifySnapshot` authenticates
only the public snapshot and pin. A valid revocation record is authentic, not
permission to use a revoked key. The diagnostic reader conservatively requires
all four independent purposes to be active (IDENTITY, MANIFEST,
INDEPENDENT_DECISION, PERMIT); no permit is issued. A rotation replaces the whole
snapshot with a different revision and external pin. Root rotation is not automated.

The reader is package-private. Inputs are trusted operator-provisioned deployment
UUID, root Ed25519 SPKI lowercase hex and independently pinned SHA-256 of SPKI;
a separate source supplies a public snapshot; a trusted external witness supplies
its current pin. Neither is read from the application database, user HTTP input,
or Intent. The lab adapter accepts separate operator-controlled local file paths:

* snapshot: `ChatExecutionTrustStore.canonicalBytes(snapshot)` followed by exactly
  64 raw Ed25519 signature bytes (not hexadecimal text); maximum 8192 bytes;
* pin: canonical UUID, positive decimal revision, lowercase 64-character digest of
  **canonical snapshot bytes**, each followed by LF; maximum 256 bytes.

The pin is read before and after authentication. Exact revision, deployment and
digest, root signature, distinct canonical purpose keys, time windows and absence
of revocation must all match. Input is decoded strictly and re-encoded byte-for-byte;
no trailing bytes, alternative key order, invalid nanos or noncanonical booleans.
The current snapshot and all keys must be valid across the read. The observation
expires at the earliest of start+15 seconds, snapshot expiration, or any key's
expiration. Every `read()` is fresh; exceptions, interruptions (interrupt restored),
missing files and drift deny. No cached fallback. `Observation.matches` checks an
already authenticated short-lived observation; it is not itself a fresh read.

Files must be maintained in operator-controlled, trusted local directories on
separate administrative boundaries; do not make those paths user configurable.
The adapter bounds bytes read, refuses final-component symlinks/nonregular files
and rejects an overlong completed observation. It is not a hard filesystem I/O
latency guarantee, a defense against a malicious local filesystem administrator,
or proof of actual independent administrative custody. A production transport needs
its own authenticated, bounded I/O and independently provisioned trust anchor.

An exact current external pin detects an old snapshot, future snapshot, and
same-generation equivocation. It cannot detect simultaneous rollback of both the
snapshot and the independently supplied pin, or a compromised external witness.
Durable monotonic external storage, attested provisioning, recovery and root
rotation remain open. No secret root material is included. Only tests generate
and use ephemeral private keys. No production verifier accepts a new permit domain.

## Integration boundary

The exact shared source is staged by offline javac, Maven, the Docker build and
V111 child compilation. Package validation requires the class and exact shared
source bytes. No Backend JAR, Spring dependency, or extra dependency is used.
The existing V111 four-case JDBC harness still uses its explicitly synthetic
Trust context; replacing that context at every read and before/after consumption
is Fix3.4, not claimed by this patch. Keep the existing diagnostic-only paths and
markers until separately accepted. Cryptographic Source Evidence V3 and signer
remain later steps.

## Acceptance

79 new checks with actual JCA Ed25519 signatures, including negative cases,
independently encoded malformed snapshots, separate temporary files, rotation,
all four revocations, exact pin drift, rollback, invalid timestamp and signature,
read failure, interruption and expiry. Tests run under offline javac and are
mandatory in the eighth JUnit wrapper. The CI report gate requires exact marker
in JUnit, offline and Maven logs and the new sources in coverage and package.
New reader coverage targets: LINE 85%, BRANCH 70%, INSTRUCTION 85% (not measured
here); all existing aggregate floors are also enforced on old classes separately.

Local verification in packaging environment: Java 21 strict javac `-Xlint:all
-Werror` and 536 autonomous checks (457 previous + 79 new); 94 CI Python tests;
20 infrastructure tests; 10 validation gates. Backend JUnit, full Maven,
JaCoCo, real PostgreSQL, Docker, and new CI must be executed by the operator.
No claim of production security or closure of the complete 200-scenario matrix.

From repository root:

```bash
bash attestation-service/run.sh test
python3 -m unittest discover -s .github/scripts -p 'test_attestation_ci.py' -v
set -o pipefail
python3 attestation-service/test_postgres.py | tee "$HOME/safeai-fix33-psql.log"
bash attestation-service/run.sh test | tee "$HOME/safeai-fix33-java.log"
bash attestation-service/maven.sh clean verify | tee "$HOME/safeai-fix33-maven.log"
python3 .github/scripts/check-attestation-reports.py --java-log "$HOME/safeai-fix33-java.log" --psql-log "$HOME/safeai-fix33-psql.log" --maven-log "$HOME/safeai-fix33-maven.log"
```

Then Backend `./mvnw clean verify` and existing V111 full gate, discovery, Maven
report and coverage gates. Expected Backend count 3287, 3281 passed, six reviewed
skips (one new TrustStore test). Do not push if any gate fails. Merge/production
NO-GO. Existing permanent V111 database untouched.
