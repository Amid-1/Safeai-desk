# R3a.1d.4b.3b — Independent Issuer Core Integration (lab candidate)

## Boundary

This acceptance bridge invokes the existing, unmodified `ChatExecutionPermitIssuer` and its source gate with test-only fixtures. The pre-proofs are synthetic, generated for the existing Backend canonical contract under an ephemeral root. They are NOT an admission adapter for Trusted Source Evidence V3 lab commitments. A foreign-domain signature made using the correct identity key is rejected before source access or reservation. No real MFA, persistent journal, production trust anchor, API, worker, signer credential or execution authority is provisioned. The test verifies an `IssuedCandidate` and `VERIFIED_ENVELOPE_ONLY` internally and releases neither the envelope nor its signature.

The existing 3a boundary challenge and key `lab-permit-boundary` are retained. The new `lab-issuer-core` key in the same disposable OpenBao instance is non-exportable Ed25519 V1 and has a distinct one-use scoped token. Eleven extra ACL denials include both cross-key directions. The adapter signs the actual existing canonical `SigningRequest.bytes()` after checking domain, purpose and fixture key ID, verifies the response against the ephemeral pin, and returns it only to the offline core for full rechecks. Domain-header checks in the adapter are not a semantic verifier or a KMS-side payload policy. The core gates reservation before KMS; ambiguity burns the in-memory reservation. No application-level retry. A separate durable journal and independent semantic admission remain required.

## Compilation and tests

`test_permit_openbao.py --offline` retains 19 boundary checks and adds 18 issuer checks. The new part compiles actual Backend main Java sources in a temporary directory with the existing Maven wrapper and a pinned Maven dependency-plugin version (3.8.1) to obtain the runtime dependency classpath. Only selected compiled core classes are copied alongside the already compiled lab contract classes; dependencies are ordinary libraries, not the Backend application JAR. The backend is never started. Original `backend/target` reports are untouched. No Maven subprocess receives a KMS credential; compile finishes before creation of the disposable OpenBao. The new probe is outside both ordinary Java build source roots and is not included in the Attestation JAR or Docker image. Full Java and CI report thresholds are unchanged.

Executed in the packaging environment: existing 744 autonomous Java checks, existing 19 boundary checks, 18 issuer checks using actual core source compiled with exact record projections of the two Spring-dependent types (projections only in disposable validation environment, NOT included in the patch), real Ed25519 HTTP mock test (one request to dedicated path, exact domain, purpose and key ID), 124 Python Attestation tests, 20 infra policy tests, 10 validation tests. Actual full Maven compilation, actual OpenBao ACL/live acceptance, PostgreSQL and JaCoCo NOT performed in packaging environment. The full acceptance script requires the real classes compiled by Maven, never the projections. The local mock transcript is not an acceptance report and must not be passed to the final gate.

## Local acceptance

1. Install cumulative patch over accepted 3a with `python3 install.py --audit`, `--apply`, `--audit`. Expected eight changes then zero.
2. From repository root run `python3 attestation-service/test_permit_openbao.py --offline` and `python3 -m unittest discover -s .github/scripts -p 'test_attestation_ci.py' -v`.
3. Run `python3 attestation-service/test_permit_openbao.py --live` and save output with pipefail to `$HOME/safeai-permit3b.log`. Requires local Docker and Maven dependency access. 3a and 3b markers must be present in exact order. The new final gate rejects the old 3a log.
4. Clean verify Attestation and Backend, plus autonomous Java and psql; invoke `check-trusted-source-final.py --scope full` with fresh logs and the new permit log. Expected `TRUSTED SOURCE FINAL FULL LAB PASS: 251 reviewed files; no PERMIT; Production HOLD`. Source manifest additionally covers the wrapper and its configuration. All 124 migration files remain unchanged.

## Pending

3c durable reservation/signing journal (including restart, ambiguous commit and lost response); 3d admission of independently and semantically verified production-domain sources and real step-up evidence; 3e external anti-rollback witness; 3f administrative runtime/TLS/key isolation. No production issuance or execution. Merge and Production NO-GO.
