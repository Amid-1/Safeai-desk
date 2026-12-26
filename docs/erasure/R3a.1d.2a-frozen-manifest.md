# R3a.1d.2a — canonical frozen manifest candidate

Status: additive candidate; no Spring wiring, SQL, new permissions, issuance or execution.
Baseline: V108; R3a.1d.1 corrected TrustStore. The owner reported 3158 tests, 6 skipped,
zero failures/errors on 28 November 2026. Full Maven for this new candidate is pending.

## Scope

The manifest describes only CHAT / REDACT_CONTENT / FULL_CHAT_CONTENT under V86 semantics:
- chat_sessions.title, always in scope;
- chat_messages.content for exact rows that still require redaction;
- knowledge_retrieval_runs.query_text for exact rows that still require redaction.

The existing worker uses `[СОДЕРЖИМОЕ УДАЛЕНО]` for title and content and
`[REDACTED:SHA256_ONLY]` for retrieval text. No changes to the worker are included.
The candidate preserves row identities, links, provider execution, spend, audit, RAG
provenance, query hashes, Knowledge data and all other data except authorized V86
lifecycle metadata. Backup, provider retention and physical storage residue are distinct
unresolved evidence categories, not claims of completion. No physical deletion is implied.

## Format V1

All strings are constrained ASCII and encoded by DataOutputStream.writeUTF (unsigned
16-bit length and bytes). Integers are big endian: int32 counts, int64 versions, UUID as
two int64 bit patterns. Field sequence: domain; resource, operation, scope codes;
manifestRef, requestId, organizationId, ownerId, chatId; caseVersion, resourceVersion;
intakeDigest; redaction rules; message UUIDs; retrieval UUIDs; preservation rules;
external obligation categories. Each list begins with int32 size. Rules use fixed order
from source; UUIDs are sorted lexicographically by lowercase canonical UUID text.
No null, nil, duplicate within a row kind or count above ChatErasureLimits is accepted.
A zero-row list is allowed; title remains in scope. UUIDs may coincide across tables.
Digest is lowercase SHA-256 of exact canonical bytes. Golden vector: scope UUIDs 1..5,
versions 6,7, intake ab repeated 32, messages 10,20, retrieval 30 (UUID high bits zero):
`00d0afeb3b460cc819d5c0e8c0ea307f0adc5732ca138030d614eb4c4518a8e6`.

`matchesBinding` compares all scope fields and manifestDigest against the existing
permit Binding. It is metadata equality only; the MANIFEST proof will sign the existing
full envelope, including this digest. There is no second signature format. Review,
policy, identity and hold epochs remain in the signed permit Binding, not duplicated here.
No content-derived digest of individual rows or raw content is collected. Row identity
alone cannot detect content changes with unchanged IDs and versions.

## Required next acceptance: R3a.1d.2b

Build a trusted bounded PostgreSQL reader, not a client supplied list. Prove tenant,
owner, request, scope, archive state, current version, complete inventory and consistency
at one transaction snapshot. Query rows still requiring redaction using existing V86
predicates, LIMIT max+1 per kind; reject overflow, unknowns, mismatches, incomplete reads.
Never assume a valid empty list means the database has no remaining rows. Test exact
limits, cross-tenant/owner, changed resource, stale observations, title-only, and rollback.
A later signing service must validate the trusted reader and versioned data policy.
A later R3a.2 consumer must re-read the exact inventory and security state under the
approved locks and enforce the manifest scope transactionally. No TOCTOU guarantee is
provided by this value object. Keep execution flags OFF, cutover unchanged.

## Verification

Run ChatExecutionFrozenManifestTest, ChatExecutionTrustStoreTest and
ChatExecutionPermitVerifierTest, then full clean verify. Verify migration count is 108.
No production acceptance is claimed. Do not reduce previous tests or skip new cases.
