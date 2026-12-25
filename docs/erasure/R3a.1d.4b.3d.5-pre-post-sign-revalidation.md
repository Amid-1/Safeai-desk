# R3a.1d.4b.3d.5 — Pre-sign / Post-sign Revalidation

Status: candidate; LAB ONLY / NO RELEASED PERMIT / PRODUCTION HOLD.
Base: `611392f1bc8005f1a8d3c10cfaabde4e8c161491` (ten successful PR CI workflows).

## Functional increment

`LabSigningRevalidation` retains one strict Prepared, its original immutable
three-proof signed lab bundle, and a time ceiling no later than its existing
semantic admission window. It permits exactly the following sequence for
one in-memory attempt:

1. RESERVATION — read and reconcile the independent sources before the
   prospective reservation.
2. PRE_SIGN — repeat independent semantic verification immediately before
   the diagnostic signing operation.
3. POST_SIGN — revalidate after signing; a signature alone is not sufficient.
4. OUTCOME_CONFIRMATION — revalidate before confirming the diagnostic outcome.

Each checkpoint re-verifies the original proof chain, the committed receipt
and identity, authority/holds/grant, the independently read inventory, and
the separately pinned signed trust snapshot. No cached successful decision
is reused. The existing semantic gate applies the retained ceiling to fresh
observations, including both database clocks. The deadline can only shrink.
The state machine rejects out-of-order, duplicate, interrupted, expired,
failed and rolled-back observations and permanently burns that in-memory
attempt. Synchronization prevents two successful advances for the same
checkpoint, not durable or cross-process replay. Monotonic elapsed time
and independent samples of each database clock bound the observation;
server clocks are not treated as an atomic distributed snapshot.

The V111 two-database fixture exercises all four checkpoints around a
test-only ephemeral Ed25519 challenge, then confirms exact unchanged
Attestation ledgers before replay. A diagnostic signature is not a Backend
PERMIT. The existing three independently provisioned proof signer JVMs stay
separate. No new API, SQL, migration, key enrollment, runtime entry point
or production switch; previously reviewed migrations remain byte-for-byte.

## Acceptance

- 68 additional standalone Java checks, one additional JUnit wrapper:
  expected totals 1137 and 15. Existing 1069 scenarios remain intact.
  Includes all checkpoint failures, duplicate and concurrent attempts,
  signature-call denial before signing, valid signature plus post-sign
  denial, independent trust loss, deadline ceiling and separate clock
  domains. Real Ed25519 with simulated independent sources.
- Python report gate suite: 178 tests; new Java/JUnit/Maven marker,
  source-specific JaCoCo floors LINE 85%, BRANCH 75%, INSTRUCTION 85%,
  no reduction of previous floors, no masking legacy regression.
- V111 existing ten cases and prior live markers retained. New mandatory
  exact marker (only after the parent verifies unchanged ledger bytes):

```text
V111 TWO DB REVALIDATION PASS: four fresh checkpoints; lab diagnostic signature; unchanged ledgers; no PERMIT
```

- Reviewed source inventory: 272 files. Fresh Java, Python, disposable
  PostgreSQL, Maven/JaCoCo, OpenBao and Backend/V111 plus the final full gate
  are required on the reviewed candidate before Git audit and CI.
- Scope boundary: this is an ordered read-only lab gate, not a durable
  reservation, exactly-once signing primitive, real KMS integration, or
  authorization to release a PERMIT. The existing OpenBao and journal
  boundary tests remain mandatory and independent. 3d Final must combine
  the checkpoints and the actual isolated lab issuer/journal/KMS path
  with independently observed V6/V110/V111 and pinned trust, including
  loss/race/crash cases. A gate success does not eliminate a race after
  observation; external anti-rollback and runtime isolation remain
  later roadmap requirements. Production HOLD.
