// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/ChatExecutionFrozenManifest.java
package ru.safeai.gateway.erasure;

import ru.safeai.gateway.chat.service.ChatErasureLimits;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * R3a.1d.2a: canonical metadata-only candidate for FULL_CHAT_CONTENT redaction.
 * Not a trusted inventory reader, signature, authorization, receipt or executor.
 * A later trusted collector must prove completeness and current scope; a later
 * consuming transaction must recheck the exact inventory and security fences.
 */
public record ChatExecutionFrozenManifest(
    Scope scope, List<UUID> messageIds, List<UUID> retrievalRunIds
) {
    private static final String DOMAIN = "SAFEAI_CHAT_EXECUTION_FROZEN_MANIFEST_V1";
    private static final UUID NIL = new UUID(0, 0);
    private static final Comparator<UUID> UUID_ORDER = Comparator.comparing(UUID::toString);

    // Wire constants are part of V1. Never reorder or edit without a new format.
    private static final List<String> REDACTION = List.of(
        "CHAT_SESSIONS.TITLE:V86_REDACTED_MESSAGE",
        "CHAT_MESSAGES.CONTENT:V86_REDACTED_MESSAGE",
        "KNOWLEDGE_RETRIEVAL_RUNS.QUERY_TEXT:V86_SHA256_ONLY"
    );
    private static final List<String> PRESERVATION = List.of(
        "ROW_IDENTITIES_AND_RELATIONSHIPS",
        "CHAT_TURN_AND_PROVIDER_EXECUTION_EVIDENCE",
        "USAGE_QUOTA_PRICING_AND_SPEND_EVIDENCE",
        "AUDIT_AND_REQUIRED_HISTORY",
        "RAG_PROVENANCE_AND_QUERY_HASH",
        "KNOWLEDGE_DOCUMENTS_CHUNKS_AND_INDEXES",
        "ALL_OTHER_DATA_EXCEPT_AUTHORIZED_V86_LIFECYCLE_METADATA"
    );
    private static final List<String> OBLIGATIONS = List.of(
        "BACKUPS_AND_RESTORES_REQUIRE_SEPARATE_EVIDENCE",
        "EXTERNAL_PROVIDER_RETENTION_REQUIRES_SEPARATE_EVIDENCE",
        "PHYSICAL_STORAGE_RESIDUE_REQUIRES_SEPARATE_EVIDENCE"
    );

    /** Exact resource and case identity; review/epochs remain in the signed Binding. */
    public record Scope(UUID manifestRef, UUID requestId, UUID organizationId, UUID ownerId,
                        UUID chatId, long caseVersion, long resourceVersion, String intakeDigest) {
        public Scope {
            requireId(manifestRef);
            requireId(requestId);
            requireId(organizationId);
            requireId(ownerId);
            requireId(chatId);
            if (caseVersion < 0 || resourceVersion < 0) {
                throw new IllegalArgumentException("Invalid manifest version");
            }
            if (intakeDigest == null || !intakeDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid intake digest");
            }
        }
    }

    public ChatExecutionFrozenManifest {
        Objects.requireNonNull(scope);
        messageIds = canonicalIds(messageIds);
        retrievalRunIds = canonicalIds(retrievalRunIds);
    }

    /** Title is always in scope; the two lists contain only rows requiring redaction. */
    public static List<String> redactionRules() {
        return REDACTION;
    }

    public static List<String> preservationRules() {
        return PRESERVATION;
    }

    /** These are required evidence categories, NOT observed completion statuses. */
    public static List<String> externalObligations() {
        return OBLIGATIONS;
    }

    /** No user content, title, retrieval text or per-content hash enters the wire format. */
    public byte[] canonicalBytes() {
        try (var bytes = new ByteArrayOutputStream(); var out = new DataOutputStream(bytes)) {
            out.writeUTF(DOMAIN);
            out.writeUTF("CHAT");
            out.writeUTF("REDACT_CONTENT");
            out.writeUTF("FULL_CHAT_CONTENT");
            for (UUID id : List.of(scope.manifestRef(), scope.requestId(), scope.organizationId(),
                scope.ownerId(), scope.chatId())) {
                writeId(out, id);
            }
            out.writeLong(scope.caseVersion());
            out.writeLong(scope.resourceVersion());
            out.writeUTF(scope.intakeDigest());
            writeRules(out, REDACTION);
            writeIds(out, messageIds);
            writeIds(out, retrievalRunIds);
            writeRules(out, PRESERVATION);
            writeRules(out, OBLIGATIONS);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException("Manifest canonicalization failed", failure);
        }
    }

    public String digest() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(canonicalBytes()));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    /** Metadata equality only, never a substitute for proof or live authorization. */
    public boolean matchesBinding(Binding binding) {
        return binding != null
            && scope.manifestRef().equals(binding.manifestRef())
            && scope.requestId().equals(binding.requestId())
            && scope.organizationId().equals(binding.organizationId())
            && scope.ownerId().equals(binding.ownerId())
            && scope.chatId().equals(binding.chatId())
            && scope.caseVersion() == binding.caseVersion()
            && scope.resourceVersion() == binding.resourceVersion()
            && scope.intakeDigest().equals(binding.intakeDigest())
            && digest().equals(binding.manifestDigest());
    }

    private static List<UUID> canonicalIds(List<UUID> ids) {
        Objects.requireNonNull(ids);
        if (ids.size() > ChatErasureLimits.MAX_ROWS_PER_KIND) {
            throw new IllegalArgumentException("Manifest row limit exceeded");
        }
        List<UUID> copy = List.copyOf(ids);
        if (copy.size() > ChatErasureLimits.MAX_ROWS_PER_KIND) {
            throw new IllegalArgumentException("Manifest row limit exceeded");
        }
        var unique = new HashSet<UUID>();
        for (UUID id : copy) {
            requireId(id);
            if (!unique.add(id)) throw new IllegalArgumentException("Duplicate manifest row");
        }
        return copy.stream().sorted(UUID_ORDER).toList();
    }

    private static void requireId(UUID id) {
        if (id == null || NIL.equals(id)) throw new IllegalArgumentException("Invalid manifest identity");
    }

    private static void writeId(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static void writeIds(DataOutputStream out, List<UUID> ids) throws IOException {
        out.writeInt(ids.size());
        for (UUID id : ids) writeId(out, id);
    }

    private static void writeRules(DataOutputStream out, List<String> rules) throws IOException {
        out.writeInt(rules.size());
        for (String rule : rules) out.writeUTF(rule);
    }
}
