# R3a.1d.4b.3d Final — Full Live Laboratory Acceptance

Status: candidate for laboratory acceptance; Production HOLD / no released PERMIT.
Baseline: 3d.5 accepted; no changes to Backend runtime, migrations V1–V7 or V110/V111.

## Functional outcome

The existing isolated Backend V111 integration test now includes three additional
attempts against the same disposable Backend PostgreSQL 16 source and a separate
Attestation PostgreSQL 16 instance. Each attempt has a fresh committed intent,
two distinct synthetic step-up events, a consumed V6 receipt, unique references,
and three exact signed commitments from independently launched Java processes.

The new **test-only** `LabFullLiveSigningIT` links the previously implemented
components in one attempt:

1. Verify the signed lab bundle, independently reread committed receipt and active
   identity, V110 authority and V111 inventory, and the separately pinned trust.
2. Freeze the original deadline (rounding down to PostgreSQL microseconds only).
   The reservation binds the SHA-256 of dedicated-domain canonical KMS bytes.
   These bytes cover the exact prepared receipt, all three statement/signature
   pairs, KMS public pin, nonce, eleven references and deadline.
3. Revalidate at RESERVATION; commit V7 reservation; demonstrate exact replay
   rejection with SQLSTATE 23505; commit and freshly confirm signing start.
4. Revalidate at PRE_SIGN; if still valid, send one request to the pinned,
   non-exportable Ed25519 OpenBao test key using a one-use scoped token.
   Verify the exact returned signature locally with the public pin. The wire
   request uses the ACL-pinned JSON string `"key_version":"1"`. Before live
   admission, a loopback-only regression checks the actual request bytes,
   Ed25519 verification, and non-retried HTTP denial. It makes no OpenBao
   request and writes no journal rows. A failed real exchange is terminal
   UNKNOWN, without printing its response body or retrying.
5. Revalidate at POST_SIGN and OUTCOME_CONFIRMATION. Only if both pass,
   record VERIFIED_TEST_ENVELOPE with the distinct verifier database role.
   Freshly confirm exact committed journal binding. A denied attempt is terminal.
6. Independent Python observer checks the committed receipt, consumption,
   references, reservation/start/outcome linkage, deadlines, outcome actor,
   signature digest and scoped token use. The backup/restore gate verifies the
   complete ledger fingerprint and ACL/function definitions.

| Fresh attempt | Expected result | KMS calls |
|---|---|---:|
| Success, no drift | VERIFIED (test envelope only) | 1 |
| Authentic trust rotation after committed start, before PRE_SIGN | UNKNOWN, no signature | 0 |
| Authentic trust rotation after real KMS signature, before POST_SIGN | DENIED, no verified outcome | 1 |

UNKNOWN here uses the existing V7 conservative terminal outcome for a started
attempt with no verified envelope; the token observer additionally proves no KMS
use for that particular negative case. It does not label a pre-sign denial as
POST_SIGN_REJECTED.

Final diagnostic journal: three reservations, 33 unique references, three
starts, one VERIFIED, one UNKNOWN, one DENIED; two successful KMS exchanges.
Exact replays do not create another reservation. The earlier ten read-only cases
remain independently required, including unchanged ledgers at the original 3d.5
checkpoint, fresh JVM crash recovery after consumption, hold denial, concurrency
and trust rotation. The separate issuer-core/OpenBao regression suite remains
mandatory and covers actual issuer boundary, journal recovery, response loss,
crash, verifier/reconciler and other prior failure modes.

## Boundaries

* Backend and Attestation are distinct disposable databases; KMS is a new
  loopback-only pinned OpenBao container, not the user's OpenBao instance.
  The launcher retains root token and administrator secrets; the diagnostic JVM
  receives scoped one-use token, limited reader credentials and three separate
  journal-role credentials. This is not yet a production runtime isolation proof.
* Key and signed message domain are dedicated to this test. No Backend-compatible
  PERMIT, signer input accepted by the execution worker, production API, real
  deletion, identity JWT acceptance, or external witness is claimed.
* The existing Backend issuer core is separately exercised by the existing live
  gate. This integration deliberately does not convert laboratory commitments
  into its production proof type. That boundary must remain closed until the
  remaining Independent PERMIT stages are accepted.
* Distinct reader calls are not a cross-database atomic snapshot. Restore equality
  is against the external **lab** checkpoint; neither restore nor SQL timestamps
  constitute an external anti-rollback witness.
* No weakening of migration immutability, deadlines, coverage floors, test
  counts, trust pins, or prior required markers. Lab probe is test-only and
  excluded from the runtime artifact.

## Acceptance

Run all existing Java/Python suites, PostgreSQL and Flyway checks, disposable
OpenBao issuer tests, full Backend Maven verification (including V111 live
integration), and the unchanged full source/report gate. New V111 markers are
mandatory exactly once; edited/missing/duplicate evidence fails. The old restore
must contain no signing journal rows, the latest restore must match all exact
rows and ACLs. Require local FULL LAB PASS, patch/tree audit, remote commit identity
and CI 10/10 before acceptance. Then proceed to 3e External Trust Witness &
Anti-Rollback, not a cosmetic rework of accepted components.
