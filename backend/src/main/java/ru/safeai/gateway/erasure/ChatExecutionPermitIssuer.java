package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Candidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Result;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.VerifiedSource;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Offline issuer core. No bean, endpoint, production signer, execution or application DB writes. */
final class ChatExecutionPermitIssuer {
    private static final UUID NIL = new UUID(0, 0);
    private static final String EMPTY_SIGNATURE = "00".repeat(64);

    record TrustView(SignedSnapshot snapshot, ExternalPin pin) {
        TrustView {
            Objects.requireNonNull(snapshot);
            Objects.requireNonNull(pin);
        }
    }

    /** All inputs must originate inside the independent service, never from HTTP deserialization. */
    @FunctionalInterface
    interface TrustSource { TrustView current(); }

    /** Atomic, durable, globally unique reservation; true ONLY after commit. Never release on failure. */
    @FunctionalInterface
    interface Journal { boolean reserve(Reservation reservation) throws SQLException; }

    /** Dedicated PERMIT signer port; only invoked after all checks and durable reservation. */
    @FunctionalInterface
    interface Signer { String sign(SigningRequest request); }

    record SigningRequest(Envelope envelope, String keyId, UUID nonce, Instant issuedAt, Instant expiresAt) {
        SigningRequest {
            Objects.requireNonNull(envelope);
            new Proof(Purpose.PERMIT, keyId, nonce, issuedAt, expiresAt, EMPTY_SIGNATURE);
            if (issuedAt.isBefore(envelope.issuedAt()) || !expiresAt.equals(envelope.expiresAt()))
                throw new IllegalArgumentException("Invalid permit signing window");
        }
        byte[] bytes() {
            return ChatExecutionPermitVerifier.signingBytes(envelope, Purpose.PERMIT, keyId, nonce,
                issuedAt, expiresAt);
        }
    }

    record Reservation(UUID permitId, String digest, List<UUID> references, Instant deadline) {
        Reservation {
            Objects.requireNonNull(permitId);
            Objects.requireNonNull(deadline);
            references = List.copyOf(references);
            if (digest == null || !digest.matches("[0-9a-f]{64}") || references.size() != 11
                || new HashSet<>(references).size() != references.size() || references.contains(NIL)
                || !references.contains(permitId)) throw new IllegalArgumentException("Invalid reservation");
            references = references.stream().sorted(Comparator.comparing(UUID::toString)).toList();
        }
    }

    /** Cryptographic candidate only; a later consuming transaction must revalidate everything. */
    record IssuedCandidate(Envelope envelope, List<Proof> proofs, VerifiedSource source,
                           ExternalPin pin, Reservation reservation, Instant checkedAt) {
        IssuedCandidate { proofs = List.copyOf(proofs); }
    }

    private final Clock clock;
    private final ChatExecutionTrustStore store;
    private final ChatExecutionSourceEvidence sourceGate;
    private final TrustSource trust;
    private final ChatExecutionSourceEvidence.Source source;
    private final ChatExecutionAuthorityAttestor.Lookup authority;
    private final Supplier<ChatExecutionInventoryReader.Observation> inventory;
    private final Journal journal;
    private final Signer signer;

    ChatExecutionPermitIssuer(Clock clock, ChatExecutionTrustStore store, TrustSource trust,
                              ChatExecutionSourceEvidence.Source source,
                              ChatExecutionAuthorityAttestor.Lookup authority,
                              Supplier<ChatExecutionInventoryReader.Observation> inventory,
                              Journal journal, Signer signer) {
        this.clock = Objects.requireNonNull(clock);
        this.store = Objects.requireNonNull(store);
        this.sourceGate = new ChatExecutionSourceEvidence(clock, store);
        this.trust = Objects.requireNonNull(trust);
        this.source = Objects.requireNonNull(source);
        this.authority = Objects.requireNonNull(authority);
        this.inventory = Objects.requireNonNull(inventory);
        this.journal = Objects.requireNonNull(journal);
        this.signer = Objects.requireNonNull(signer);
    }

    Optional<IssuedCandidate> issue(Candidate candidate, List<Proof> preProofs) {
        if (candidate == null || preProofs == null) return Optional.empty();
        try {
            var envelope = candidate.envelope();
            var proofs = List.copyOf(preProofs);
            Instant started = clock.instant();
            var view = trust.current();
            if (view == null || !store.verifyPreIssuerProofs(view.snapshot(), view.pin(), envelope,
                proofs, envelope.binding())) return Optional.empty();
            var verified = sourceGate.verifyFresh(candidate, view.snapshot(), view.pin(), proofs, source,
                inventory).orElse(null);
            if (verified == null || isRecheckRejected(view, verified, proofs, started)) return Optional.empty();
            Instant now = clock.instant();
            var key = view.snapshot().snapshot().keys().stream().filter(k -> k.purpose() == Purpose.PERMIT)
                .findFirst().orElseThrow();
            if (key.revoked() || now.isBefore(key.validFrom()) || envelope.expiresAt().isAfter(key.validUntil())
                || isOutsideWindow(verified, started, now)) return Optional.empty();
            var request = new SigningRequest(envelope, key.keyId(), UUID.randomUUID(), now, envelope.expiresAt());
            var reservation = reservation(verified, proofs, request);
            // A committed reservation is burned even if signing fails or the process crashes.
            if (!journal.reserve(reservation) || isRecheckRejected(view, verified, proofs, now)) return Optional.empty();
            Instant beforeSign = clock.instant();
            if (isOutsideWindow(verified, now, beforeSign)) return Optional.empty();
            String signature = signer.sign(request);
            var permitProof = new Proof(Purpose.PERMIT, request.keyId(), request.nonce(), request.issuedAt(),
                request.expiresAt(), signature);
            var complete = new ArrayList<>(proofs);
            complete.add(permitProof);
            if (isRecheckRejected(view, verified, proofs, beforeSign)
                || store.verify(view.snapshot(), view.pin(), envelope, complete, envelope.binding())
                    != Result.VERIFIED_ENVELOPE_ONLY) return Optional.empty();
            Instant end = clock.instant();
            if (isOutsideWindow(verified, beforeSign, end)) return Optional.empty();
            return Optional.of(new IssuedCandidate(envelope, complete, verified, view.pin(), reservation, end));
        } catch (SQLException | RuntimeException failure) {
            return Optional.empty();
        }
    }

    private boolean isRecheckRejected(TrustView view, VerifiedSource verified, List<Proof> proofs, Instant lower)
        throws SQLException {
        var q = verified.query();
        var b = q.candidate().envelope().binding();
        var signed = verified.response().authority();
        if (isOutsideWindow(verified, lower, clock.instant()) || !view.equals(trust.current())
            || !sourceGate.recheck(verified, view.snapshot(), view.pin(), proofs, inventory)) return true;
        var observed = authority.observe(b.requestId(), b.organizationId(), b.executionApproverId()).orElse(null);
        Instant checked = clock.instant();
        return observed == null || !observed.matches(b, q.candidate().holdRevision(), checked)
            || !observed.grantId().equals(signed.grantId()) || observed.grantRevision() != signed.grantRevision()
            || !observed.grantExpiresAt().equals(signed.grantExpiresAt())
            || observed.observedAt().isBefore(signed.observedAt()) || isOutsideWindow(verified, lower, checked)
            || !view.equals(trust.current()) || isOutsideWindow(verified, checked, clock.instant());
    }

    private static boolean isOutsideWindow(VerifiedSource verified, Instant lower, Instant now) {
        return now.isBefore(lower) || now.isBefore(verified.query().issuedAt())
            || !now.isBefore(verified.query().expiresAt());
    }

    private static Reservation reservation(VerifiedSource verified, List<Proof> proofs, SigningRequest request) {
        var q = verified.query();
        var response = verified.response();
        var b = request.envelope().binding();
        var ids = new ArrayList<>(List.of(request.envelope().permitId(), b.identityProofRef(), b.manifestRef(),
            b.decisionRef(), q.nonce(), response.identity().ownerEvent(), response.identity().approverEvent(), request.nonce()));
        proofs.forEach(p -> ids.add(p.nonce()));
        try (var buffer = new ByteArrayOutputStream(); var out = new DataOutputStream(buffer)) {
            out.writeUTF("SAFEAI_PERMIT_ISSUANCE_RESERVATION_V1");
            write(out, request.bytes());
            write(out, ChatExecutionSourceEvidence.identityBytes(q, response.identity()));
            out.writeUTF(response.identity().signature());
            write(out, ChatExecutionSourceEvidence.authorityBytes(q, response.identity(), response.authority()));
            out.writeUTF(response.authority().signature());
            for (Proof p : proofs.stream().sorted(Comparator.comparing(x -> x.purpose().name())).toList()) {
                write(out, ChatExecutionPermitVerifier.signingBytes(request.envelope(), p.purpose(), p.keyId(),
                    p.nonce(), p.issuedAt(), p.expiresAt()));
                out.writeUTF(p.signature());
            }
            out.flush();
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(buffer.toByteArray()));
            return new Reservation(request.envelope().permitId(), digest, ids, q.expiresAt());
        } catch (IOException | GeneralSecurityException failure) {
            throw new IllegalStateException("Reservation digest unavailable", failure);
        }
    }

    private static void write(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }
}
