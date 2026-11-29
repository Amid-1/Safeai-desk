# R3a.1d.4b.2a — Persistent Intent and atomic receipt (lab)

## Scope and contract

The patch builds on 4a and 4b.1 without changing production Java or migrations.
The old Source Evidence V1 requires auth_time >= candidate issuedAt. Do not
relax that requirement or reinterpret any signed V1 byte string. The current
persistent Intent and handoff are diagnostic only and cannot satisfy it.

The database uses a fresh independent PostgreSQL 16 cluster. The author and
verifier roles are separate. Their owner role is NOLOGIN; public grants are
revoked. Registration takes the same epoch row lock as enrollment and challenge
creation. It rejects any existing challenge for that operation. A receipt is
written in the same transaction as existing step-up consumption; a collision,
expiry, revoked binding, malformed context, SQL failure or timeout fails closed.
Legacy laboratory consumption cannot create a persistent receipt. It may burn
an operation, which is a safe denial rather than a bypass.

Canonical bytes use the previous laboratory domains and preserve old SHA-256
values. The SQL parser checks the canonical prefix, operation and epoch, permit,
context hash and the encoded created/expiry timestamps; explicit binding IDs
are checked against current rows. Other canonical fields are not fully parsed
by SQL. The registrar must be trusted to construct a valid Intent; it is not
an arbitrary client or a production authority. Whole-second registration and
expiry timestamps avoid JDBC timestamp rounding and match OIDC auth_time.

## Future 4b.2b — trusted source contract (not implemented)

Use a distinct signed intent domain with a versioned verifier. Bind the entire
frozen manifest and authority grant, both identity references and their epochs,
trust revision/pin and intended permit ID before either step-up. A later trusted
source assertion must include the exact committed intent and receipt digest,
separate event references and observed auth times, and current V110 observations.
Use a short fresh query nonce and source signature; preserve 15-second machine
window and the candidate TTL cap. Do not accept raw SQL receipts, a client-supplied
snapshot, a legacy diagnostic signature or pre-auth data alone as proof.

Production needs independent anti-rollback storage and provisioned trust roots,
real OIDC policy and key rotation acceptance, explicit action confirmation,
independent validation of current V110 authority and inventory, and a separate
PERMIT signer. All must be checked before signing; recheck again after signing.
The later consuming application transaction must verify current fences and
consume once. No delete endpoint, runtime flags or actual permit are added here.
