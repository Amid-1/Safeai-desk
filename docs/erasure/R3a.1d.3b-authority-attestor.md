# R3a.1d.3b — V109 authority attestation adapter (candidate)

Baseline: 3198 tests, six skipped, V109 source installed and local regression passed.
No SQL or ACL modification, no Spring wiring, no private keys and no permit issuance.

- `ChatExecutionAuthorityAttestor` is an authority-side Java adapter, not a deployed service.
  Its concrete constructor uses `ChatExecutionAuthorityReader` with a dedicated V109 login.
  The lookup interface permits isolated unit testing. Deploy it only outside the requesting
  application's trust boundary; the supplied pin, snapshot and inventory must come from
  authenticated, current, independently reviewed sources. Never take these from HTTP DTOs.
- Verify signed identity assertion, three preliminary proofs, fresh inventory and all live V109
  versions before calling an external signing adapter. The returned Ed25519 signature must
  verify against the current `INDEPENDENT_DECISION` trust key. Failure or late response denies.
- Authority source wire domain is V2: adds `grantExpiresAt` immediately after `observedAt`
  (canonical instant: epoch seconds long, nanos int). All other signed fields remain unchanged.
  Grant expiry must not precede challenge expiry; the consumer independently enforces this.
  V1 signatures cannot verify in V2. No compatibility fallback is allowed. Deploy the two sides
  together before any real signing service is enabled. Permit verifier's four-proof wire format
  and snapshot canonical format are unchanged.
- V109 remains a metadata observation, not a lock through signing or registration. A concurrent
  revoke, hold, policy change or resource mutation after the observation can still invalidate it.
  Registration/atomic consumption must revalidate current grant and its expiry, all epochs,
  ledger uniqueness, cutover and independent rollback witness. No destructive activation.
- V109's organization scope counter covers user/organization changes and user role membership;
  role catalogue changes and some bulk operations bump only the V107 PLATFORM scope. Old permits
  are invalidated by global epochs, but an old grant may become usable for fresh evidence after
  restoring a catalogue role. Before activation, add reviewed forward-only grant invalidation
  for those changes (or enforce immutable role catalogue and explicit grant invalidation at DB
  level). Do not silently modify an applied migration. A separate catalogue epoch is preferable
  to binding all grants to the V107 PLATFORM counter, which V109 itself bumps for each grant event.
- V109 stores operator/approval references, not independently authenticated operator identity.
  Production grant administration needs verified independent approval, isolated credentials and
  external append-only audit/witness. DBA/schema owner is still trusted and can alter DDL.
- V109 role ACL verifies many capabilities but not database CREATE explicitly; add that to
  future reviewed ACL/bootstrap verification along with other non-public schema privileges.

## Pending production gates

Real IdP with immutable issuer/subject-to-user mapping, tenant binding, challenge-specific
phishing-resistant MFA, validated `auth_time` and assurance; independently authenticated
transport with enforced deadlines; external KMS/Ed25519 key isolation and fresh pin retrieval;
independent approval provenance; full V109 database integration and rollback rehearsal;
registration/consumption rechecks. No production GO.
