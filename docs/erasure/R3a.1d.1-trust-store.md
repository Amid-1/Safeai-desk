# R3a.1d.1 — Cryptographic Trust Store (candidate)

Baseline: `62d11a0d0d28d9434ab796f201d1fa6903937b56`, Flyway V108.
Reported baseline: 3145 tests, 0 failures, 0 errors, 6 skipped.
This stage is a non-executable public-key verification foundation, not permit issuance.

## Contract

`ChatExecutionTrustStore` verifies an immutable full snapshot and passes its four
public keys to the unchanged `ChatExecutionPermitVerifier`. Its only successful
result is `VERIFIED_ENVELOPE_ONLY`. No Spring bean, HTTP route, scheduled process,
DB write, new role, migration, runtime configuration, or destructive flag is added.

An independently provisioned deployment UUID, Ed25519 public root key and its
SHA-256 SPKI fingerprint establish the trust root. The root signs the complete
snapshot, not individual keys. An external trusted pin must contain the same
UUID, exact positive revision, and SHA-256 of the canonical snapshot bytes.
The application cannot use a pin derived from the presented snapshot as authority.

Each snapshot contains exactly one key for IDENTITY, MANIFEST,
INDEPENDENT_DECISION and PERMIT. Key IDs and public key bytes are distinct;
the root cannot also serve as a purpose key. Key entries have validity windows
and explicit revocation. Private signing material never enters this component.
Public keys use lowercase hex of the exact 44-byte Ed25519 X.509 SPKI encoding.
Signatures use 128 lowercase hex characters. Digests use 64.

## Canonical bytes (version 1)

Use Java DataOutputStream big-endian encoding. UTF fields are length-prefixed
modified UTF-8 restricted to ASCII. Instants are signed 64-bit epoch seconds
followed by signed 32-bit nanoseconds. The sequence is:

1. UTF `SAFEAI_CHAT_EXECUTION_TRUST_SNAPSHOT_V1`.
2. Deployment UUID most and least significant signed 64-bit halves.
3. Positive signed 64-bit revision.
4. Snapshot validFrom and validUntil.
5. Signed 32-bit key count (4).
6. For each key sorted by lexicographic purpose name: UTF purpose, UTF key ID,
   UTF lowercase SPKI hex, validFrom, validUntil, boolean revoked (one byte).

Ed25519 signs these bytes directly; SHA-256 of the same bytes is the pin digest.
The signature is not part of the hashed snapshot. No JSON serialization is signed.

## Rotation and revocation

Snapshot lifetime is capped at 24 hours as a proposed conservative policy.
The snapshot and all envelope/proof intervals must be within its validity range.
Validity is half-open; exact expiry is a denial. The verifier retains its original
5-minute proof/envelope ceiling. Clock is captured once per verification.

Rotation publishes a completely signed new snapshot with a higher revision,
then an independent authority accepts its exact digest in the external pin.
A revoked purpose denies verification. Old proofs cannot use a replaced key.
An old snapshot presented with the current new pin is rejected. No fallback,
cache, or previous-key grace interval exists in this component. Root replacement
is deliberately not automated: it requires independent re-provisioning and review.

## Remaining boundaries (mandatory before production)

This class does not implement a pin registry, pin fetching, freshness/authentication
of the pin, durable CAS, monotonic recovery witness, or an independent signer.
The supplied pin is a trust input. Replaying both an old snapshot and its old pin
can still succeed within validity. Do not wire this class into a runtime path until
an independent monotonic registry, restore protocol and authenticated current-pin
reader are accepted. Pin unavailable, stale or unverified must mean no operation.

The future external authority must prohibit historical key-ID reuse, key-material
reuse across purposes or deployments and unauthorized root changes. Snapshot-local
uniqueness does not prove independence of operators or history-wide key uniqueness.
Existing V1 envelope bytes do not explicitly include deployment UUID or trust
revision. Require separate signing keys per deployment and design explicit binding
before a trusted issuer is activated; do not silently change the current V1 format.
No actual actor identity, authority, legal hold or resource version is proved by
this component; the trusted binding reader and later transactional gate must do so.
No snapshot or permit is issued, persisted or consumed by this stage.

## Acceptance

From backend, run:

```bash
./mvnw -Dtest=ChatExecutionTrustStoreTest,ChatExecutionPermitVerifierTest test
./mvnw clean verify
```

From repository root, run the existing Java hygiene, migration and coverage gates.
Retain all existing migration bytes, runtime grants and coverage baselines.
Check six existing skipped tests separately; no new skipped tests are permitted.
Before merge, collect final SHA and full CI. Production GO remains closed.

Next: R3a.1d.2 canonical frozen manifest, with independent registry / signer
contracts and operational trust prerequisites explicitly tracked through R3a.1d.6.
