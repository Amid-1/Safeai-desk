# R3a.1d.3c.2 — Independent Identity Binding registry/core checkpoint

- Basis: V110 Review B and Identity Lab contracts from the reconstructed source snapshot.
- Main migrations V1–V110 and ACL remain byte-identical. No V111 in this checkpoint.
- Independent PostgreSQL registry with two-person enrollment workflow; offline provisioning.
- Independent Java 21 metadata evaluator reuses V110 reader and existing Binding contract.
- Identity reference is issuer, subject, binding ID, enrollment epoch; never username or email.
- Two active bindings must match owner and execution approver and their current organization.
- Revocation is append-only; old subject is retired; new binding requires fresh subject and ID.
- Registry epoch, fresh authority observation and a second registry read reject observed drift.
- Result is only METADATA_MATCH_ONLY or DENIED. No verified identity, signing, permit or execution.
- Standalone test/diagnostic process; no changes to normal user login and no new runtime routes.
- 31 standalone Java checks executed on JDK 21. Disposable SQL suite included, not executed here.
- Actual PostgreSQL/JDBC/IdP/KMS end-to-end, provisioned operator authentication and CI are pending.
- No external monotonic registry pin or transaction-atomic cross-database consumption yet.
- Next: R3a.1d.3c.3 durable verified OIDC events, challenge binding and external signing.
- Before real integration: verify LoA/WebAuthn configuration and replace exposed lab secrets.
- Production HOLD. See `attestation-service/README.md` for commands and exact threat model.
