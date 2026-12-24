# R3a.1d.4b.3d.4 — Trusted Semantic Evidence Integration

Status: candidate; LAB ONLY / NO RELEASED PERMIT / PRODUCTION HOLD.
Base: `a4990e1a666da8586aa9d8cfb248e41d7cdc10ac` (3d.3, full local lab pass,
Git tree `73c8cf806e8738ebb7711cde05dc325ba411251d`, ten successful PR CI workflows).

## Functional increment

The package-private `LabTrustedSemanticEvidence` combines the existing
cryptographic commitment verifier, independently configured V6/V110/V111
readers, externally pinned signed trust reader and 3d.1 admission contract
in one read-only operation. Inputs are the exact original retained strict
`Prepared` and three immutable signed *lab* commitments. Callers cannot supply
an accepted JDBC observation or a trust boolean to the concrete local factory.
The test-only injection seam does not claim process isolation.

1. Reverify the entire ordered IDENTITY / MANIFEST / INDEPENDENT_DECISION
   chain with its registered references, exact candidate digest, prior-link
   digests, original timestamps, key purpose, validity and independently
   authenticated pin. Missing, foreign, reordered, wrong-purpose or damaged
   proofs deny before attempting the database source reads.
2. Independently reread committed V6 receipt and active identity pair, V110
   authority and grant/holds, and V111 inventory; retain the existing fresh
   confirmation order and dedicated read-only roles. A valid signature cannot
   replace a missing source or excuse changed authority, receipt or inventory.
3. Reauthenticate signed public trust and its independent pin after source
   observations. The same candidate generation is mandatory. Reconstruct the
   actual binding from authority fields and computed manifest digest, identity
   from V6, and trust generation from the verified pin. Only the three
   correlation references remain from the registered intent; they are not
   V110/V111 database fields. Apply the 3d.1 contract to this observed State and
   the original retained handoff/envelope/receipt.
4. Retain the original Prepared, signed lab bundle and immutable contract
   window together. The returned diagnostic observation is not a bearer
   credential, wire proof, independent permission to call KMS or authorization
   to execute. The effective deadline is bounded by the initial source deadline,
   envelope, grant, every proof and the latest authenticated trust expiry.
   Reject wall-clock rollback at observed boundaries, expiry equality,
   interruption, invalid monotonic ordering or elapsed/tail overrun.
   Conservatively include the whole independent-source tail plus PostgreSQL
   microsecond precision against both server samples; no clock-skew grace or
   inferred cross-database atomic snapshot. Slow sources may safely deny.

No new signature domain or production proof encoding. The existing actual
Backend verifier domain-boundary tests remain mandatory: correctly signed
lab commitments cannot be transplanted into Backend proofs (even with a
valid synthetic test PERMIT), and vice versa. The new verifier never calls
any signer, never issues the fourth proof and never relabels a lab signature.
The original three separately provisioned lab signer JVMs are retained for
the live acceptance fixture only. Synthetic step-up is still not verified
production identity. No SQL writes, second consumption, reservation, API,
migration, signer wiring, production flag or worker change.

## Acceptance

- 60 new standalone Java checks, one additional JUnit wrapper; expected total
  1069 Java checks and 14 JUnit wrappers. Real Ed25519 with simulated independent
  sources: exact original objects and shorter signed window, foreign and
  same-trust/same-binding distinct intent, chain tampering, missing sources,
  changed receipt/grant/inventory despite intact signatures, final trust loss
  and authentic rotation, interruptions, clock domains, strict expiry/tail
  boundaries, local trust configuration. All 1009 preceding checks retained.
- Python report gate suite: 173 tests. Require the exact new Java/JUnit/Maven
  marker, presence of the verifier in the package, new source-specific JaCoCo
  floors LINE 85%, BRANCH 75%, INSTRUCTION 85%, and deny missing or forged live
  markers. New coverage cannot mask a prior legacy regression. No previous
  floor reduced.
- Existing V111 two-database case now admits the real three signed lab
  commitments only via the combined semantic gate. It also rejects tampering
  and a real wrong source login with valid signed commitments. Existing
  ten cases, isolated signer files, crash/restore, ACL checks, no-PERMIT
  checks and existing report markers retained. Parent fingerprints all
  Attestation ledgers from before independent admission through the semantic
  probes and signers, before replay. Mandatory new exact live marker:

```text
V111 TWO DB SEMANTIC EVIDENCE PASS: exact signed commitments; independent V6 V110 V111 and pinned trust; tamper and wrong credential denied; unchanged ledgers; no PERMIT
```

- Reviewed source inventory: 270 files, two added Java files. Full Mac/CI
  acceptance requires fresh Java, Python, PostgreSQL, Maven/JaCoCo, OpenBao,
  Backend including the real V111 fixture and final full gate; exact Git tree
  identity and remote CI 10/10. Offline checks are not a live acceptance.
- Next: 3d.5 — Pre-sign / Post-sign Revalidation, retaining the original
  attempt and the narrowed window. Revalidation at reservation, pre-sign,
  post-sign and outcome confirmation, external anti-rollback witness and
  signer runtime isolation remain mandatory. No production authorization.
