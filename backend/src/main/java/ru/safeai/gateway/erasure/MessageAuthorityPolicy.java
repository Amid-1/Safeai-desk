package ru.safeai.gateway.erasure;

import org.jspecify.annotations.NonNull;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.Head;

/**
 * Independent pins come from deployment configuration. Reconstruct state from the pinned
 * genesis and the complete ordered, durably committed history. This verifies approvals
 * only. It never signs, assigns privileges or authorizes a worker.
 */
public final class MessageAuthorityPolicy {
    private static final String DOMAIN = "SAFEAI_MESSAGE_AUTHORITY_TRANSITION_V1";
    private static final HexFormat HEX = HexFormat.of();

    private final Head genesis;
    private final String witness;
    private final String proposer;
    private final String approver;
    private final Set<String> reserved;

    public MessageAuthorityPolicy(Head genesis, String witness, String proposer, String approver) {
        this.genesis = Objects.requireNonNull(genesis);
        require(genesis.sequence() == 1 && genesis.pin().revision() == 1);
        this.witness = witness;
        this.proposer = proposer;
        this.approver = approver;
        reserved = Set.of(genesis.pin().rootPublicKeyHex(), witness, proposer, approver);
        for (String key : reserved) require(key.matches("302a300506032b6570032100[0-9a-f]{64}"));
    }

    public String witness() { return witness; }
    public String proposer() { return proposer; }
    public String approver() { return approver; }
    public Head genesis() { return genesis; }

    public record Transition(Head next, Snapshot snapshot, Instant issuedAt, Instant expiresAt,
                             String proposal, String approval) {
        public Transition {
            Objects.requireNonNull(next);
            Objects.requireNonNull(snapshot);
            require(issuedAt.getNano() % 1000 == 0 && expiresAt.getNano() % 1000 == 0
                    && issuedAt.isBefore(expiresAt)
                    && Duration.between(issuedAt, expiresAt).compareTo(Duration.ofSeconds(30)) <= 0);
            require(proposal.matches("[0-9a-f]{128}") && approval.matches("[0-9a-f]{128}"));
        }

        @Override public @NonNull String toString() { return "Transition[private]"; }
    }

    /** Retired SPKIs and key IDs never return, even under a different proof purpose. */
    public static final class State {
        private final MessageAuthorityPolicy policy;
        private final Head head;
        private final Snapshot snapshot;
        private final Instant committedAt;
        private final Set<String> retired;
        private final Set<String> retiredIds;

        private State(MessageAuthorityPolicy policy, Head head, Snapshot snapshot, Instant committedAt,
                      Set<String> retired, Set<String> retiredIds) {
            this.policy = policy;
            this.head = head;
            this.snapshot = snapshot;
            this.committedAt = committedAt;
            this.retired = Set.copyOf(retired);
            this.retiredIds = Set.copyOf(retiredIds);
        }

        public Head head() { return head; }
        public Snapshot snapshot() { return snapshot; }
        public Set<String> retired() { return retired; }
    }

    /** Genesis is pinned out of band and may already have expired when replaying history. */
    public State initial(Snapshot snapshot) throws GeneralSecurityException {
        var keys = authenticatedKeys(snapshot, genesis.pin());
        for (TrustedKey key : keys.values()) {
            require(!reserved.contains(key.publicKeyHex()) && !key.revoked());
            covers(key, snapshot);
        }
        return new State(this, genesis, snapshot, snapshot.issuedAt(), Set.of(), Set.of());
    }

    /** For new admissions only. Historical confirmation must remain possible after revocation. */
    public void current(State state, Instant now) {
        require(state.policy == this && !now.isBefore(state.committedAt) && now.isBefore(state.snapshot.expiresAt())
                && state.snapshot.keys().stream().noneMatch(TrustedKey::revoked));
    }

    /** Use a trusted clock at publication and the independently recorded commit time on replay. */
    public State advance(State prior, Transition change, Instant now) throws GeneralSecurityException {
        Head next = change.next();
        Snapshot snapshot = change.snapshot();
        require(prior.policy == this && next.succeeds(prior.head) && next.sequence() - prior.head.sequence() == 1);
        require(!change.issuedAt().isBefore(prior.committedAt) && !now.isBefore(change.issuedAt())
                && now.isBefore(change.expiresAt()) && !change.issuedAt().isBefore(snapshot.issuedAt())
                && now.isBefore(snapshot.expiresAt()));
        byte[] frame = frame(prior.head, change);
        require(verifySignature(proposer, frame, change.proposal()) && verifySignature(approver, frame, change.approval()));
        if (next.pin().equals(prior.head.pin())) {
            require(snapshot.rootSignature().equals(prior.snapshot.rootSignature())
                    && Arrays.equals(snapshotBytes(snapshot), snapshotBytes(prior.snapshot))
                    && !next.journals().equals(prior.head.journals()));
            return new State(this, next, snapshot, now, prior.retired, prior.retiredIds);
        }
        require(next.pin().revision() - prior.head.pin().revision() == 1
                && !snapshot.issuedAt().isBefore(prior.snapshot.issuedAt()));
        var keys = authenticatedKeys(snapshot, next.pin());
        var retired = new HashSet<>(prior.retired);
        var retiredIds = new HashSet<>(prior.retiredIds);
        for (TrustedKey old : prior.snapshot.keys()) {
            TrustedKey key = keys.get(old.purpose());
            if (old.publicKeyHex().equals(key.publicKeyHex())) {
                require(old.keyId().equals(key.keyId()) && old.validFrom().equals(key.validFrom())
                        && old.validUntil().equals(key.validUntil()) && (!old.revoked() || key.revoked()));
                if (key.revoked()) {
                    retired.add(key.publicKeyHex());
                    retiredIds.add(key.keyId());
                }
            } else {
                // A separate published revocation must precede replacement.
                require(old.revoked() && !key.revoked());
            }
            if (!key.revoked()) {
                require(!reserved.contains(key.publicKeyHex()) && !retired.contains(key.publicKeyHex())
                        && !retiredIds.contains(key.keyId()));
                covers(key, snapshot);
            }
        }
        return new State(this, next, snapshot, now, retired, retiredIds);
    }

    private static void covers(TrustedKey key, Snapshot snapshot) {
        require(!snapshot.issuedAt().isBefore(key.validFrom()) && !snapshot.expiresAt().isAfter(key.validUntil()));
    }

    /** Both roles sign the exact same bytes. The next pin includes the canonical snapshot digest. */
    public byte[] frame(Head prior, Transition change) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeUTF(DOMAIN);
            out.write(HEX.parseHex(witness));
            out.write(HEX.parseHex(proposer));
            out.write(HEX.parseHex(approver));
            MessageWitnessCodec.writeHead(out, prior);
            MessageWitnessCodec.writeHead(out, change.next());
            out.write(HEX.parseHex(change.snapshot().rootSignature()));
            MessageWitnessCodec.time(out, change.issuedAt());
            MessageWitnessCodec.time(out, change.expiresAt());
        } catch (IOException failure) {
            throw new IllegalStateException("Message authority encoding failed", failure);
        }
        return bytes.toByteArray();
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid message authority transition");
    }
}
