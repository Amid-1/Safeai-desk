package ru.safeai.attestation;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

/** Incompatible with every production proof domain, deliberately. Never accepted by SafeAI. */
record LabEvidence(UUID operation, String contextDigest, UUID ownerEvent, UUID approverEvent,
                   JdbcStepUpLab.Consumed consumed, Instant signedAt) {
    LabEvidence {
        if (operation == null || ownerEvent == null || approverEvent == null
            || java.util.stream.Stream.of(operation, ownerEvent, approverEvent).distinct().count() != 3
            || List.of(operation, ownerEvent, approverEvent).contains(new UUID(0, 0))
            || contextDigest == null || !contextDigest.matches("[0-9a-f]{64}") || consumed == null
            || consumed.epoch() <= 0 || consumed.ownerAuth() == null || consumed.approverAuth() == null
            || consumed.consumedAt() == null || consumed.ownerAuth().isAfter(consumed.approverAuth())
            || consumed.approverAuth().isAfter(consumed.consumedAt()) || signedAt == null
            || signedAt.isBefore(consumed.consumedAt()) || !signedAt.isBefore(consumed.consumedAt().plusSeconds(15))) {
            throw new IllegalArgumentException("Invalid diagnostic evidence");
        }
    }

    static String context(UUID operation, IdentityBindingService.Pair pair, Binding binding,
                          long holdRevision) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            contextBytes(operation, pair, binding, holdRevision)));
    }

    static byte[] contextBytes(UUID operation, IdentityBindingService.Pair pair, Binding binding,
                               long holdRevision) throws Exception {
        if (operation == null || operation.equals(new UUID(0, 0)) || holdRevision < 0
            || !pair.owner().organizationId().equals(binding.organizationId())
            || !pair.approver().organizationId().equals(binding.organizationId())
            || !pair.owner().userId().equals(binding.ownerId())
            || !pair.approver().userId().equals(binding.executionApproverId())) {
            throw new IllegalArgumentException("Binding does not match operation");
        }
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SAFEAI_LAB_SYNTHETIC_OPERATION_V1");
            out.writeUTF(operation.toString());
            out.writeLong(pair.registryEpoch());
            out.writeLong(holdRevision);
            for (UUID id : List.of(binding.requestId(), binding.organizationId(), binding.ownerId(),
                binding.chatId(), binding.reviewerId(), binding.executionApproverId(), binding.identityProofRef(),
                binding.manifestRef(), binding.decisionRef())) out.writeUTF(id.toString());
            for (long version : new long[]{binding.caseVersion(), binding.resourceVersion(), binding.reviewVersion(),
                binding.ownerTokenVersion(), binding.reviewerTokenVersion(), binding.approverTokenVersion(),
                binding.organizationAuthVersion(), binding.policyVersion(), binding.authorityEpoch(),
                binding.allHoldsEpoch()}) out.writeLong(version);
            out.writeUTF(binding.intakeDigest()); out.writeUTF(binding.manifestDigest());
            for (var a : List.of(pair.owner(), pair.approver())) {
                out.writeUTF(a.reference().bindingId().toString());
                out.writeUTF(a.reference().issuer());
                out.writeUTF(a.reference().subject());
                out.writeLong(a.reference().enrolledEpoch());
                out.writeUTF(a.organizationId().toString());
                out.writeUTF(a.userId().toString());
            }
        }
        return buffer.toByteArray();
    }

    byte[] bytes() throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SAFEAI_LAB_STEP_UP_DIAGNOSTIC_V1");
            out.writeUTF("lab-identity");
            out.writeInt(1);
            out.writeUTF(operation.toString()); out.writeUTF(contextDigest);
            out.writeUTF(ownerEvent.toString()); out.writeUTF(approverEvent.toString());
            out.writeLong(consumed.epoch());
            for (Instant t : List.of(consumed.ownerAuth(), consumed.approverAuth(), consumed.consumedAt(), signedAt)) {
                out.writeLong(t.getEpochSecond()); out.writeInt(t.getNano());
            }
        }
        return buffer.toByteArray();
    }
}
