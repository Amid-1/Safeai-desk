# R3a.1d.3b — independent identity/authority source evidence (candidate)

Baseline: V108, 3187 tests, six skipped. No SQL, runtime ACL, HTTP or Spring wiring.
This is the verified consumer contract, not a deployed independent identity provider.
A positive result remains PRE_ISSUER_EVIDENCE_ONLY. Never use it to execute or record a permit.

## Protocol

The application-side verifier creates a fresh random query nonce. Query TTL is at most
15 seconds and never extends the original two-minute challenge. The source is a trusted-side
transport port, not a controller, request DTO, cached boolean or local signer. The transport
must have a hard network deadline (the verifier rejects late responses but cannot interrupt
an arbitrary Source implementation). No private key may enter the main application.

Identity signs domain SAFEAI_CHAT_STEP_UP_SOURCE_V1 under the current IDENTITY key. It must
independently verify owner and execution approver through challenge-specific phishing-resistant
MFA. Authentication events are distinct, tied to the precise envelope and recorded externally.
The assertion includes event IDs, actual authentication instants, assurance and signing time.
The verifier checks timestamp order; it does not independently implement MFA. The V105 review
remains a separate authenticated decision. An IDENTITY signer must never sign supplied claims
without verifying them using the independent authentication system.

Authority signs domain SAFEAI_CHAT_EXECUTION_AUTHORITY_SOURCE_V2 using INDEPENDENT_DECISION.
The V2 assertion binds the actual grant expiry from V109; the grant must cover the entire
challenge validity window. V1 authority attestations are no longer accepted.
It must independently check a current explicit execution grant, its ID and monotonic revision,
live user/organization state and V106 epochs, review and hold revision. It signs the exact
identity attestation including its signature. It must reject stale, revoked, missing or ambiguous
grants; REVIEW/LEGAL/ADMIN/SUPER_ADMIN alone are insufficient. No caller-provided boolean is used
by the new verifier. The existing low-level 3a API remains for existing tests; it is not an
alternative authorization path. All future issuer call sites must use the reviewed trusted path.

Both statements include deployment, externally trusted pin revision/digest, original envelope,
query nonce and window, and observed hold revision. Canonical bytes use the existing permit
binary binding inside distinct length-prefixed domains. The existing four-key root-signed trust
snapshot is reused; wrong-purpose and revoked keys fail. The independent identity and authority
services must control different signing keys, inaccessible to the backend. The assertion key
purposes are reused intentionally; this introduces no new trust anchor or permit format.

After source verification, the coordinator collects fresh inventory and checks the existing
three proofs and live Assessment binding again. The source observation and inventory are not
an atomic PostgreSQL observation: the result is preliminary. A source can attest only facts
it independently checked. Cryptography cannot prove that a compromised trusted signer actually
performed MFA or read the database. The exact pin must be obtained independently, not from the
response. Revalidation at registration is mandatory, including current independent grant state.

## Mandatory remaining integration (not implemented by this package)

1. Provision independent IdP with explicit step-up assurance, issuer/audience and subject mapping
   to immutable SafeAI user UUID and tenant. Select supported hardware/WebAuthn or equivalent
   phishing-resistant MFA. No password/token forwarding or custom claim injection.
2. Create dedicated execution-grant registry with grant identity, tenant, subject, monotonic
   revision, validity, revocation, independent provisioning and immutable audit. No inferred grant.
   Changes must invalidate permits durably, including revoke/regrant and recovery ABA.
3. Review forward-only V109 or later for an isolated least-privilege reader, live private V106
   epochs and consistent scope observations. Do not grant SELECT on private epochs to safeai_app,
   use migrator credentials in a service, or edit V1–V108. Update migration inventory, bootstrap,
   ACL tests and reviewed boundary together only after review. Default-deny before provisioning.
4. Implement authenticated signer/transport, bounded timeouts, independent pin source and
   durable external authentication/authority evidence retention. Require same deployment.
5. Full schema V108/V109 PostgreSQL acceptance: actual Assessment, InventoryReader, independent
   authority reads, active hold and role/epoch races, revoke/regrant, cross-tenant and negative ACL.
   Add real IdP and signer tests. Recheck before registry write and atomically before consumption.
6. Until the above passes, issuance/consumption and destructive flags remain disabled. No GO.

## Test evidence

Ten new JUnit-style scenarios and nine prior evidence tests executed in a local Java 21 harness
with actual Ed25519 and exact source classes except the Spring-dependent Assessment and reader
record stubs. Full Maven and Testcontainers must run on the actual project. No database changes.
