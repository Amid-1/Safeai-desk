# R3a.1d.4b.3d.3 — Independent Authority & Inventory Admission

Status: candidate; LAB ONLY / NO RELEASED PERMIT / PRODUCTION HOLD.
Base: 9863085ba79f5ccdbb55504d3ea40c7014576ff7 (3d.2b, FULL LAB PASS + CI 10/10).

## Functional increment

`LabIndependentAdmission` now independently assesses the exact original, strict
`Prepared` after committed consumption. The lab-only factory binds to two
explicit IPv4 loopback database endpoints and three distinct source credentials:
`safeai_receipt_reader` (Attestation V6), `safeai_erasure_authority_source`
(Backend V110), and `safeai_erasure_inventory_source` (Backend V111). Backend
reader sessions use `readOnly=true` and `readOnlyMode=always`. No fallback to
application/author/verifier credentials. No caller-supplied receipt or authority
assertion at the concrete factory boundary.

Order is receipt, Backend clock, authority, inventory, authority confirmation,
Backend clock, receipt confirmation. Each source call opens a fresh connection.
The V110 observations must match *every* binding/hold field and the exact
registered grant ID, revision and expiry. V111 reconstructs the manifest from
the scope and actual UUID lists; missing, additional or substituted rows deny.
The second authority observation must still match after the inventory read.
The two V6 observations match the exact committed receipt and active identity
pair; registration and original deadline do not change. Both databases are
observed independently, not atomically.

Backend statement timestamps are bracketed by fresh clock samples on its fixed
endpoint; they are not compared to the JVM clock or the Attestation DB sample.
Both server and JVM deadlines must be strictly before the original Prepared
expiry; no grace, retry, cache, reconstructed Prepared or renewed window. The
monotonic check bounds the entire read and the final Backend sample through the
last receipt and resource closure. A missing row, changed scope, source failure,
expired window or interruption denies. This stage does not claim privilege
isolation against arbitrary in-process code or a malicious SQL administrator.

An `Observation` is internal metadata only. It is not signed evidence, an
admission credential, an execution permit or permission to invoke KMS.
Existing cryptographic commitments and signer code are unchanged; connecting
trusted semantic evidence is 3d.4, and final pre/post-sign revalidation is 3d.5.
No SQL migrations, Backend runtime code, API, worker, release flag or signing
ledger behavior changed.

## Acceptance

- 111 autonomous Java checks (including one additional JUnit wrapper): precise
  read ordering; original Prepared; every authority/inventory field changed
  independently; missing data; source and resource close failures; clock
  domains, exact expiry and monotonic checks; factory isolation; no retry.
- Previous 898 checks remain; expected aggregate 1009 Java checks and 13 JUnit
  wrappers. Python report-gate suite: 168 tests. New source coverage floors
  LINE 85%, BRANCH 75%, INSTRUCTION 85%, prior floors retained and prior aggregate
  excludes new source coverage. These are required thresholds, not claimed
  measurements until Maven/JaCoCo on the real acceptance environment.
- Existing V111 two-database fixture now runs admission against real V6, V110,
  V111 after the valid strict preparation. Wrong authority/inventory credentials
  deny; a fresh positive control follows. The parent test snapshots every
  Attestation ledger before and after the independent reads; exact equality is
  mandatory. Existing ten cases, grants/holds, restore/anti-replay, database
  migration, cryptographic commitments and no-PERMIT checks remain unchanged.
- Mandatory Backend real-test report marker (expected, not yet measured locally):

```text
V111 TWO DB ADMISSION PASS: committed V6 receipt; V110 authority; V111 manifest; wrong credentials denied; unchanged ledgers; no PERMIT
```

Full local lab acceptance, exact reviewed file SHA256 set, staged Git tree
identity and remote CI 10/10 remain mandatory. No production authorization.
Next: 3d.4 Trusted Semantic Evidence Integration. Do not invent additional
sub-stages for cosmetic IDE warnings or speculative perfection.
