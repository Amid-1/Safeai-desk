# R3a.1d.4b.2b — Trusted Source Evidence V3 laboratory acceptance candidate

## Scope and baseline

Fix4 baseline: `6934d5d16282a313d52199041373e946acd441c6`. This patch is a final **laboratory** acceptance candidate, not approval of production issuance or deletion. It leaves Backend and Attestation main Java, SQL migrations, Runtime ACL and signing behavior unchanged. The new tests exercise the real existing Backend verifier; the private PERMIT key used for the positive control is an ephemeral test fixture, not a signer service. No live permit, DB write or destructive operation is performed by that test.

## Findings and controls

| Area | Reviewed control | Remaining limitation |
|---|---|---|
| Canonical contract | Existing canonical golden vector, decoding and roundtrip; actual Backend verifier cross-domain control | Not a production Evidence V3 wire contract |
| Authority/Inventory | V110/V111 independent readers, full report gate, exact inventory, ACL, drift, performance | No atomic execution guarantee across the two databases |
| Trust | Signed snapshot, external lab pin, revision/digest, freshness, key revocation | No independent durable witness, joint rollback detection or root rotation |
| Chain | Three Ed25519 signatures, chained canonical digests, exact Prepared/Intent/Receipt commitment | Per-purpose signers sign supplied bytes; do not independently establish semantics |
| Signer boundary | Separate ephemeral test JVMs, public-only verifier, runtime fixture exclusion | Shared OS principal; not administrative or hardware key isolation |
| Production boundary | Nine new real-signature tests: one positive Backend envelope control, three single lab signature transplants, three reverse transplants, all three lab signatures plus valid test PERMIT signature, missing PERMIT | The existing verifier checks envelope metadata/signatures only; no authority to execute |
| Step-up | Synthetic lab events, existing journal and receipt checks | Actual independent authentication/MFA proof not established by these commitments |
| Replay/crash/restore | Existing ten V111 two-database cases, duplicate consumption, separate restart after confirmed COMMIT, restored checkpoints | Ambiguous COMMIT and full runtime replay/rollback model remain future work |
| Reports | Exact per-suite marker ownership and single system-out, both existing report gates and package verification | No cryptographically authenticated report provenance or proof of freshness |

## Final acceptance gate

`.github/scripts/check-trusted-source-final.py` checks the versioned SHA-256 manifest `.github/trusted-source-v3-lab.sha256.json`: 245 files in explicitly scoped source directories and named security/build/test files, including all 124 migration files. It rejects missing/extra/modified files in scope, symlink paths, duplicate JSON keys, and a production scope. This is a reviewed source inventory, **not an external signature** and not a complete repository inventory. Future intentional changes require explicit review/update of the manifest. Do not regenerate it merely to silence a mismatch. Both existing CI jobs invoke the appropriate scope on their checked-out commit. The full local mode composes both report checks; it does not run Maven or prove that reports are from a clean build. Always run clean builds on unchanged sources and check remote CI on the same commit.

The Backend scope requires the existing V111 full regression gate, standard report check, discovery, coverage. The Attestation scope requires all three logs, existing JUnit/SQL/JDBC/coverage gate and re-verifies the actual JAR/CLI package. Existing earlier checks remain mandatory. No production mode exists.

## Installation and verification

Install cumulative source patch over Fix4 with `python3 install.py --audit`, `python3 install.py --apply`, `python3 install.py --audit`. Expected nine changes, then zero. Do not use V110 source recovery on an applied V111 database.

From repository root, run `bash attestation-service/run.sh test`, `python3 -m unittest discover -s .github/scripts -p test_attestation_ci.py -v`, `python3 attestation-service/test_postgres.py`, `bash attestation-service/maven.sh clean verify`; retain fresh logs named `safeai-final-java.log`, `safeai-final-psql.log`, `safeai-final-maven.log` in HOME. Then run Backend `./mvnw --batch-mode --no-transfer-progress clean verify` from backend. From root:

```bash
python3 .github/scripts/check-trusted-source-final.py --scope full \
  --java-log "$HOME/safeai-final-java.log" \
  --psql-log "$HOME/safeai-final-psql.log" \
  --maven-log "$HOME/safeai-final-maven.log"
```

Expected: 744 autonomous Java checks, 141 crypto checks, 119 Python gate tests, 10 JUnit cases, previous 202 SQL, 19 Flyway, 12 JDBC, 5 V111 real PostgreSQL cases with ten two-database scenarios, 3287 Backend tests with six reviewed skips; all coverage gates. Final marker `TRUSTED SOURCE FINAL FULL LAB PASS: 245 reviewed files; no PERMIT; Production HOLD`. These are expected local acceptance values, not new integration results from packaging environment.

## Executed locally during patch construction

Real Java 21 strict compilation and 744 checks (including nine cross-domain checks), 119 Python Attestation gate tests, 20 infra policy tests, ten validation gate tests, Java style and YAML parsing. PostgreSQL, Maven, JaCoCo and Docker unavailable here. No historical migration change. Full local/remote acceptance still required.

## Next stage criteria

R3a.1d.4b.3 may proceed as development, but production authorization must never rely on the lab bundle. Require actual authenticated evidence and semantic checks per signer, independent durable trust witness, real purpose-restricted external signer, explicit replay/atomic execution gates, and production boundary review. Merge/production remain NO-GO.
