# Stage 3 — live witness and isolated Transit acceptance

This test joins the V111 two-database fixture to the persistent witness protocol and the
isolated laboratory Transit worker. Production issuance and deletion remain disabled.

Before consumption the launcher obtains a committed intent digest with no matching receipt.
The Backend fixture supplies the per-case frozen manifest digest. A dedicated publisher JVM
binds that digest and the scoped Transit public key to the intent and initial Trust pin.
The coordinator checks the anchor against the independently observed inventory and receipt.
The launcher retains the original anchor throughout the attempt.

Each checkpoint uses a fresh nonce and a separate witness reader JVM. The coordinator
requires a signed matching head and reads the current Trust pin again within the original
deadline. The launcher rejects repeated nonces and out-of-order frames. Invalid evidence
fails the run, including in the two cases that expect authentic Trust rotation.

| Scenario | Challenges | Transit calls | Journal |
| --- | ---: | ---: | --- |
| Stable Trust | 4 | 1 | VERIFIED |
| Rotation before signing | 2 | 0 | UNKNOWN |
| Rotation after signing | 3 | 1 | DENIED |

Run ChatExecutionV106MigrationIT and check-v111-inventory-reports.py on fresh reports.
The gate requires exactly one FINAL WITNESS marker alongside isolation, restore and journal
evidence. The marker alone does not establish full repository acceptance.

## Boundary

Each disposable case starts a separate witness history. The launcher, host account and
fixture filesystem are trusted. A simultaneous rollback of that host and all its anchors
is outside this test. The worker signs a lab envelope. It cannot issue a Backend PERMIT.
Production still requires an independently administered witness, a canonical issuer path
and an authorized transaction that rechecks the exact inventory, policy and legal holds.
A chat manifest covers title, message content and retrieval query redaction. It does not
authorize dropping databases, deleting accounts or erasing audit and usage history.
