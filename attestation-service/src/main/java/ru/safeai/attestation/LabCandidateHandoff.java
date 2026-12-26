package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Diagnostic handoff only; no trusted Source Evidence, production proof or authorization. */
final class LabCandidateHandoff {
    private static final UUID NIL = new UUID(0, 0);

    record State(Binding binding, IdentityBindingService.Pair pair, long holdRevision,
                 UUID grantId, long grantRevision, Instant grantExpiresAt,
                 UUID deploymentId, long trustRevision, String trustDigest) {
        State {
            Objects.requireNonNull(binding);
            Objects.requireNonNull(pair);
            Objects.requireNonNull(grantExpiresAt);
            if (holdRevision < 0 || grantRevision <= 0 || trustRevision <= 0
                || NIL.equals(grantId) || grantId == null || NIL.equals(deploymentId)
                || deploymentId == null || trustDigest == null || !trustDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid diagnostic state");
            }
        }
    }

    record Intent(UUID operation, UUID permitId, State state, Instant createdAt, Instant expiresAt) {
        Intent {
            Objects.requireNonNull(state);
            Objects.requireNonNull(createdAt);
            Objects.requireNonNull(expiresAt);
            var b = state.binding();
            List<UUID> ids = List.of(operation, permitId, b.requestId(), b.organizationId(), b.ownerId(),
                b.chatId(), b.reviewerId(), b.executionApproverId(), b.identityProofRef(),
                b.manifestRef(), b.decisionRef(), state.grantId(), state.deploymentId(),
                state.pair().owner().reference().bindingId(), state.pair().approver().reference().bindingId());
            if (ids.contains(NIL) || new HashSet<>(ids).size() != ids.size()
                || !createdAt.isBefore(expiresAt) || expiresAt.isAfter(createdAt.plusSeconds(300))
                || expiresAt.isAfter(state.grantExpiresAt())
                || !state.pair().owner().organizationId().equals(b.organizationId())
                || !state.pair().approver().organizationId().equals(b.organizationId())
                || !state.pair().owner().userId().equals(b.ownerId())
                || !state.pair().approver().userId().equals(b.executionApproverId())) {
                throw new IllegalArgumentException("Invalid diagnostic intent");
            }
        }

        String digest() throws Exception {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalBytes()));
        }

        byte[] canonicalBytes() throws Exception {
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                out.writeUTF("SAFEAI_LAB_PREAUTH_INTENT_V1");
                out.writeUTF(LabEvidence.context(operation, state.pair(), state.binding(), state.holdRevision()));
                out.writeUTF(permitId.toString());
                out.writeUTF(state.grantId().toString()); out.writeLong(state.grantRevision());
                out.writeUTF(state.deploymentId().toString()); out.writeLong(state.trustRevision());
                out.writeUTF(state.trustDigest());
                for (Instant t : List.of(createdAt, expiresAt, state.grantExpiresAt())) instant(out, t);
            }
            return buffer.toByteArray();
        }
    }

    /** A callback must read independently observed state, not repeat client-provided metadata. */
    @FunctionalInterface interface Current { State read() throws Exception; }
    /** The real adapter commits the consumption; a failure never releases the events. */
    @FunctionalInterface interface Consume {
        JdbcStepUpLab.Consumed commit(UUID operation, String digest, UUID owner, UUID approver) throws Exception;
    }

    record Diagnostic(Intent intent, String intentDigest, UUID ownerEvent, UUID approverEvent,
                      JdbcStepUpLab.Consumed consumed, Envelope envelope, Instant sourceDeadline) {
        Diagnostic {
            Objects.requireNonNull(intent);
            Objects.requireNonNull(consumed);
            Objects.requireNonNull(envelope);
            Objects.requireNonNull(sourceDeadline);
            try {
                if (!intent.digest().equals(intentDigest) || !intent.permitId().equals(envelope.permitId())
                    || !intent.state().binding().equals(envelope.binding())
                    || invalidEventIds(intent, ownerEvent, approverEvent)
                    || consumed.epoch() != intent.state().pair().registryEpoch()
                    || consumed.ownerAuth().isBefore(intent.createdAt())
                    || consumed.approverAuth().isBefore(consumed.ownerAuth())
                    || consumed.consumedAt().isBefore(consumed.approverAuth())
                    || envelope.issuedAt().isBefore(consumed.consumedAt())
                    || !sourceDeadline.equals(earliest(intent.expiresAt(), consumed.consumedAt().plusSeconds(15)))
                    || !envelope.issuedAt().isBefore(sourceDeadline)
                    || !envelope.expiresAt().equals(earliest(intent.expiresAt(), envelope.issuedAt().plusSeconds(120)))) {
                    throw new IllegalArgumentException("Invalid diagnostic handoff");
                }
            } catch (Exception failure) {
                throw new IllegalArgumentException("Invalid diagnostic handoff", failure);
            }
        }

        byte[] bytes() throws Exception {
            var buffer = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(buffer)) {
                out.writeUTF("SAFEAI_LAB_PERMIT_HANDOFF_DIAGNOSTIC_V1");
                out.writeUTF("lab-permit"); out.writeInt(1);
                out.writeUTF(intentDigest);
                out.writeUTF(envelope.permitId().toString());
                out.writeUTF(ownerEvent.toString()); out.writeUTF(approverEvent.toString());
                out.writeLong(consumed.epoch());
                for (Instant t : List.of(consumed.ownerAuth(), consumed.approverAuth(), consumed.consumedAt(),
                    envelope.issuedAt(), envelope.expiresAt(), sourceDeadline)) instant(out, t);
            }
            return buffer.toByteArray();
        }
    }

    static Optional<Diagnostic> handoff(Intent intent, UUID owner, UUID approver,
                                        Current current, Consume consume, Clock clock) {
        try {
            var b = intent.state().binding();
            if (invalidEventIds(intent, owner, approver)) return Optional.empty();
            Instant start = clock.instant();
            if (outsideIntent(intent, start) || !intent.state().equals(current.read())) return Optional.empty();
            String digest = intent.digest();
            Instant before = clock.instant();
            if (before.isBefore(start) || outsideIntent(intent, before)) return Optional.empty();
            var c = consume.commit(intent.operation(), digest, owner, approver);
            if (c == null || c.epoch() != intent.state().pair().registryEpoch()
                || c.ownerAuth().isBefore(intent.createdAt()) || c.approverAuth().isBefore(c.ownerAuth())
                || c.consumedAt().isBefore(c.approverAuth()) || c.consumedAt().isBefore(before)
                || outsideIntent(intent, c.consumedAt())) return Optional.empty();
            if (!intent.state().equals(current.read())) return Optional.empty();
            Instant now = clock.instant();
            Instant end = earliest(intent.expiresAt(), c.consumedAt().plusSeconds(15));
            if (now.isBefore(c.consumedAt()) || !now.isBefore(end)) return Optional.empty();
            var envelope = new Envelope(intent.permitId(), b, now,
                earliest(intent.expiresAt(), now.plusSeconds(120)));
            return Optional.of(new Diagnostic(intent, digest, owner, approver, c, envelope, end));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static boolean invalidEventIds(Intent intent, UUID owner, UUID approver) {
        if (owner == null || approver == null) return true;
        var b = intent.state().binding();
        List<UUID> ids = List.of(intent.operation(), intent.permitId(), owner, approver,
            b.requestId(), b.organizationId(), b.ownerId(), b.chatId(), b.reviewerId(),
            b.executionApproverId(), b.identityProofRef(), b.manifestRef(), b.decisionRef(),
            intent.state().grantId(), intent.state().deploymentId(),
            intent.state().pair().owner().reference().bindingId(),
            intent.state().pair().approver().reference().bindingId());
        return ids.contains(NIL) || new HashSet<>(ids).size() != ids.size();
    }

    private static boolean outsideIntent(Intent intent, Instant now) {
        return now.isBefore(intent.createdAt()) || !now.isBefore(intent.expiresAt());
    }

    private static Instant earliest(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
    private static void instant(DataOutputStream out, Instant t) throws Exception {
        out.writeLong(t.getEpochSecond()); out.writeInt(t.getNano());
    }
}
