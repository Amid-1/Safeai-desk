# R3a.1d.4b.3d.1 — Trusted Source Admission Contract

## Scope and trust boundary

Base: `45ef0764c4edee32fd4dae5e852670c6f7afddc5` (3c.2b, accepted CI 10/10).
This change introduces an executable **diagnostic consistency contract**, not an admission credential.
It is package-private, has no source transport, no signing capability, no serialization, no database writes,
no endpoint, and no path to execution. Neither the old Issuer nor the lab KMS path is wired to it.
Existing fixtures and their cryptographic domains remain unchanged. A successful match on fabricated but
internally consistent inputs is possible; this is intentional for the pure contract and is not source trust.
Do not treat a Java type, boolean, or matching diagnostic record as evidence of provenance.
Independent receipt/source provisioning, signature admission and issuer revalidation remain separate gates.

## Contract

* Reuse the existing `LabCandidateHandoff.Diagnostic`, `JdbcPersistentIntentLab.Receipt`, exact Backend
  `Envelope` and immutable `State` contracts. Do not generate a replacement permit ID, identity proof
  reference, manifest reference or decision reference after the intent has been registered.
* `Diagnostic` checks the canonical intent digest and chronology. `Receipt.checked` validates exact
  operation, permit, intent digest, both event references, registry epoch and authentication chronology.
  The contract additionally requires exact receipt consumption metadata, exact candidate envelope and
  equality of independently observed state with the state bound to the intent. Equality is necessary,
  not sufficient for trust; the independent observation itself must be obtained at later integration.
* Preserve the human window (intent TTL at most 300 seconds) and machine window (handoff deadline at
  most 15 seconds from consumption), not the legacy issuer fixture convention of equal auth/issue times.
  Required order: intent creation <= owner auth <= approver auth <= consumption <= candidate issuance
  <= initial check time < effective deadline. Existing Diagnostic enforces the earlier part of this order.
* Effective deadline is the minimum of the original handoff deadline, the original source deadline
  (future caller must use the exact retained `Prepared.expiresAt()` or earlier verified source expiry),
  envelope expiry and authority grant expiry. Handoff already includes the intent expiry. Trust/source
  expiry provenance is checked in later stages, not inferred from a supplied timestamp.
* Retain a single immutable `Window` for the whole attempt. For a proposed query: initial check time
  <= query issuance < query expiry <= retained deadline, and query issuance <= now < query expiry.
  All state and receipt fields must still match. A shorter initial deadline cannot be reopened by a
  query. The future orchestrator must not mint another Window on retry and must enforce nondecreasing
  observation time between separate checks. This pure function cannot enforce orchestration or replay.
* No new crypto domain, signing bytes, SQL role, schema, production Java, API, or migration. No executable
  PERMIT. The existing lab commitment domain and reservation/journal algorithms remain untouched.

## Mandatory integration still open

| TSA requirement | Status in this change |
|---|---|
| 01 registered intent | Independent persistent read pending 3d.2 |
| 02–04 digest, receipt, permit ID | Exact diagnostic consistency enforced; provenance pending |
| 05–06 independent actors and registry epoch | Existing binding contract + exact state comparison; live source pending |
| 07 chronology | Checked against actual handoff/receipt contracts |
| 08–10 grant, holds, inventory | Metadata equality only; protected JDBC observations pending 3d.3 |
| 11 scope and versions | Exact binding/state equality |
| 12 trust pin and snapshot | State equality only; verified source integration pending 3d.4 |
| 13 domains | Existing domains unchanged, no conversion or signing |
| 14 deadline | Fixed within retained Window; orchestration enforcement pending 3d.5 |
| 15 reject synthetic source | No trusted entry point introduced; genuine source admission pending |
| 16 fail closed | Invalid contract data is rejected; source failure handling pending integration |
| 17 no repeated consumption | Contract cannot consume; persistent replay controls unchanged |
| 18 no executable permit | Contract has no signing or execution capability |

3d.2 must independently load committed intent, receipt and active identity pair without consuming a second
pair. 3d.3 must use protected Authority and Inventory observations rather than caller-provided State.
3d.4 must reconcile signature semantics and domain separation with the existing backend verifier; never
promote a lab signature by relabeling it. 3d.5 must revalidate all sources at reservation, pre-sign,
post-sign and outcome confirmation while retaining the original deadline. 3e/3f retain anti-rollback
and process/credential isolation as separate mandatory gates. No cross-database atomic snapshot is claimed.

## Acceptance

* Existing 744 standalone checks plus 45 diagnostic contract checks: 789 total. New checks cover
  non-equal human/issuance timestamps, substitutions of operation/permit/digest/event/epoch/auth time,
  changed tenant/manifest/identity reference/envelope, hold/grant/trust drift, null data, strict
  deadline boundaries and attempted extension. The data are fixtures; no live source trust is claimed.
* Require eleven JUnit cases, the new exact marker once in Java and Maven output, and independent
  contract coverage floors (LINE 90%, BRANCH 80%, INSTRUCTION 90%). Exclude the new class when checking
  previous package/legacy coverage floors; no existing threshold is reduced. Package verification
  requires the contract class but retains the existing ban on test classes in the runtime JAR.
* Existing Python CI tests plus five negative report/coverage tests: 147. Existing PostgreSQL and
  OpenBao acceptance markers and all historical migration bytes unchanged. The reviewed source manifest
  grows from 258 to 260 entries, solely by the two new Java files; changed reviewed files have new hashes.
* Run fresh `bash attestation-service/run.sh test`, the Python CI suite, `bash attestation-service/maven.sh
  clean verify`, real `test_postgres.py` and `test_permit_openbao.py --live`, then the full reviewed-source
  gate and remote CI on the new commit. This patch is a candidate until all of these are confirmed.

Production HOLD. No merge or deployment authorized.
