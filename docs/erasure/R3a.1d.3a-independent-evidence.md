# R3a.1d.3a — Pre-issuer independent evidence gate

Baseline: V108; local 3178 tests, six skipped. No SQL, runtime ACL, HTTP or Spring changes.

The existing four-proof verifier remains the only full-envelope verifier. A package-private
pre-issuer branch accepts exactly IDENTITY, MANIFEST and INDEPENDENT_DECISION. The result
PRE_ISSUER_EVIDENCE_ONLY is not a permit. Both branches share canonical bytes, key purpose,
expiry and signature checks. All proof references and nonces must be distinct within an
attempt, consistent with the V106 global identifier namespace. Cross-attempt replay remains
unresolved until durable registration. No private signing keys enter this component.

The trusted coordinator prepares a two-minute challenge with server-generated permit ID and
proof references. The manifest reference comes from the inventory. All three independent
signers must attest the same immutable envelope, including permit ID and all actor IDs,
versions, digest and references. V1 proof validity windows must contain the entire envelope
window. The challenge timestamps are fixed protocol window bounds; independently audit the
actual authentication and signing instants. A signer must not sign after expiration or
pretend a previous human authorization applies to a new challenge.

An independent source must attest current explicit execution authority, tenant and live
security epochs. The V105 REVIEW and LEGAL grants are not execution grants. The current
AuthorityObservation is an internal value contract, not a trusted source or authentication.
Never bind it to HTTP input. A trusted caller must use one consistent observation of current
inventory and authority/epochs. The gate compares the current scope, case, review, resource,
actor and policy versions, hold revision, authority and all-holds epochs, and manifest digest.
It rebases only the fresh inventory's generated manifest reference before computing the digest.
The existing manifest records row identities, not content hashes. This is not a proof of
unchanged content independent of the V86 immutability guarantees.

Both the trust snapshot and external pin must come from the independently trusted source.
The gate and trust store must share a trusted clock. No stale fallback. Issuance must repeat
checks at registration, including the PERMIT key and complete four-proof verification.

Remaining R3a.1d.3b: independent step-up identity and explicit execution-grant provisioning,
trusted live read of private epochs with least privilege, authenticated signer interfaces,
consistent full-schema observation and tests against real V108. No assumption that runtime
safeai_app can access private epochs. No implicit grants to ADMIN/SUPER_ADMIN. Design any
necessary V109 only after review. Durable challenge references, decision evidence, trusted
pin freshness, recovery witness and registration belong to subsequent acceptance gates.
No executor or destructive flags are enabled. No production GO.
