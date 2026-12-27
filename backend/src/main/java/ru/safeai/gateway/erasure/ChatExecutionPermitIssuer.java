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

    record SigningRequest(Envelope envelope, String keyId, UUID nonce, Instant issuedAt, Instant expiresAt,
                          ChatExecutionPermitVerifier.Profile profile) {
        SigningRequest(Envelope envelope, String keyId, UUID nonce, Instant issuedAt, Instant expiresAt) {
            this(envelope, keyId, nonce, issuedAt, expiresAt, ChatExecutionPermitVerifier.Profile.HISTORICAL);
        }
        SigningRequest {
            Objects.requireNonNull(envelope);
            Objects.requireNonNull(profile);
            new Proof(Purpose.PERMIT, keyId, nonce, issuedAt, expiresAt, EMPTY_SIGNATURE);
            if (issuedAt.isBefore(envelope.issuedAt()) || !expiresAt.equals(envelope.expiresAt()))
                throw new IllegalArgumentException("Invalid permit signing window");
        }
        byte[] bytes() {
            return ChatExecutionPermitVerifier.signingBytes(envelope, Purpose.PERMIT, keyId, nonce,
                issuedAt, expiresAt, profile);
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

    enum Checkpoint { RESERVATION, PRE_SIGN, POST_SIGN, OUTCOME_CONFIRMATION }

    /** Exact, retained attempt; no caller-supplied digest or unsigned replacement is accepted. */
    record SigningContext(TrustView trust, VerifiedSource source, List<Proof> preProofs,
                          SigningRequest request, Reservation reservation) {
        SigningContext { preProofs = List.copyOf(preProofs); }
    }

    /**
     * Internal independent-service boundary. A checkpoint must freshly verify committed
     * identity/receipt evidence and the independently maintained trust floor, not merely
     * repeat an HTTP request or the earlier source response. begin/verified must return
     * only after durable commit and fresh confirmation. An uncertain terminal write is
     * never retried. No default implementation or Spring binding.
     */
    interface ConfirmedLifecycle {
        boolean check(Checkpoint phase, SigningContext context) throws SQLException;
        void begin(SigningContext context) throws SQLException;
        void verified(SigningContext context, IssuedCandidate candidate) throws SQLException;
        void rejected(SigningContext context, boolean responseObserved) throws SQLException;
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

    /** Historical offline core probe, not the confirmed independent issuer path. */
    Optional<IssuedCandidate> issue(Candidate candidate, List<Proof> preProofs) {
        return issue(candidate, preProofs, Instant.MAX, null);
    }

    /** Canonical candidate only, even after a confirmed outcome. No runtime release. */
    Optional<IssuedCandidate> issueConfirmed(Candidate candidate, List<Proof> preProofs,
                                             Instant deadlineCeiling, ConfirmedLifecycle lifecycle) {
        if (deadlineCeiling == null || lifecycle == null) return Optional.empty();
        return issue(candidate, preProofs, deadlineCeiling, lifecycle);
    }

    private Optional<IssuedCandidate> issue(Candidate candidate, List<Proof> preProofs,
                                            Instant deadlineCeiling, ConfirmedLifecycle lifecycle) {
        if (candidate == null || preProofs == null) return Optional.empty();
        try {
            var envelope = candidate.envelope();
            var proofs = List.copyOf(preProofs);
            Instant started = clock.instant();
            long startedTick = System.nanoTime();
            if (lifecycle != null && Thread.currentThread().isInterrupted()) return Optional.empty();
            var profile = lifecycle == null ? ChatExecutionPermitVerifier.Profile.HISTORICAL
                : ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND;
            var view = trust.current();
            if (view == null || !store.verifyPreIssuerProofs(view.snapshot(), view.pin(), envelope,
                proofs, envelope.binding(), profile)) return Optional.empty();
            var verified = sourceGate.verifyFresh(candidate, view.snapshot(), view.pin(), proofs, source,
                inventory, deadlineCeiling, profile).orElse(null);
            if (verified == null || isRecheckRejected(view, verified, proofs, started, profile)) return Optional.empty();
            Instant now = clock.instant();
            var key = view.snapshot().snapshot().keys().stream().filter(k -> k.purpose() == Purpose.PERMIT)
                .findFirst().orElseThrow();
            if (key.revoked() || now.isBefore(key.validFrom()) || envelope.expiresAt().isAfter(key.validUntil())
                || isOutsideWindow(verified, started, now)) return Optional.empty();
            var request = new SigningRequest(envelope, key.keyId(), UUID.randomUUID(), now, envelope.expiresAt(), profile);
            var reservation = reservation(verified, proofs, request);
            if (lifecycle != null) {
                var context = new SigningContext(view, verified, proofs, request, reservation);
                return issueConfirmed(context, lifecycle, started, startedTick);
            }
            // A committed reservation is burned even if signing fails or the process crashes.
            if (!journal.reserve(reservation) || isRecheckRejected(view, verified, proofs, now, profile)) return Optional.empty();
            Instant beforeSign = clock.instant();
            if (isOutsideWindow(verified, now, beforeSign)) return Optional.empty();
            String signature = signer.sign(request);
            var permitProof = new Proof(Purpose.PERMIT, request.keyId(), request.nonce(), request.issuedAt(),
                request.expiresAt(), signature);
            var complete = new ArrayList<>(proofs);
            complete.add(permitProof);
            if (isRecheckRejected(view, verified, proofs, beforeSign, profile)
                || store.verify(view.snapshot(), view.pin(), envelope, complete, envelope.binding(), profile)
                    != Result.VERIFIED_ENVELOPE_ONLY) return Optional.empty();
            Instant end = clock.instant();
            if (isOutsideWindow(verified, beforeSign, end)) return Optional.empty();
            return Optional.of(new IssuedCandidate(envelope, complete, verified, view.pin(), reservation, end));
        } catch (SQLException | RuntimeException failure) {
            return Optional.empty();
        }
    }

    private Optional<IssuedCandidate> issueConfirmed(SigningContext context, ConfirmedLifecycle lifecycle,
                                                     Instant started, long startedTick) throws SQLException {
        var window = new AttemptWindow(started, startedTick, context.reservation().deadline());
        if (!checkpoint(Checkpoint.RESERVATION, context, lifecycle, window)
            || !journal.reserve(context.reservation()) || !window.fresh()) return Optional.empty();
        // If commit acknowledgement is ambiguous, don't sign or write another terminal outcome.
        lifecycle.begin(context);
        boolean terminalAttempted = false;
        boolean responseObserved = false;
        try {
            if (!checkpoint(Checkpoint.PRE_SIGN, context, lifecycle, window)) return Optional.empty();
            var request = context.request();
            String signature = signer.sign(request);
            responseObserved = true;
            var complete = new ArrayList<>(context.preProofs());
            complete.add(new Proof(Purpose.PERMIT, request.keyId(), request.nonce(), request.issuedAt(),
                request.expiresAt(), signature));
            if (!checkpoint(Checkpoint.POST_SIGN, context, lifecycle, window)
                || store.verify(context.trust().snapshot(), context.trust().pin(), request.envelope(), complete,
                    request.envelope().binding(), request.profile()) != Result.VERIFIED_ENVELOPE_ONLY || !window.fresh()) {
                return Optional.empty();
            }
            var candidate = new IssuedCandidate(request.envelope(), complete, context.source(),
                context.trust().pin(), context.reservation(), window.last);
            terminalAttempted = true;
            lifecycle.verified(context, candidate);
            // A committed VERIFIED observation is not permission. Re-read all sources
            // after commit confirmation. Never overwrite/retry a possibly committed terminal.
            if (!checkpoint(Checkpoint.OUTCOME_CONFIRMATION, context, lifecycle, window)
                || store.verify(context.trust().snapshot(), context.trust().pin(), request.envelope(), complete,
                    request.envelope().binding(), request.profile()) != Result.VERIFIED_ENVELOPE_ONLY || !window.fresh()) {
                return Optional.empty();
            }
            return Optional.of(new IssuedCandidate(request.envelope(), complete, context.source(),
                context.trust().pin(), context.reservation(), window.last));
        } finally {
            if (!terminalAttempted) {
                // The reservation is already burned. A failure during this one write
                // also denies the candidate; reconciliation owns any incomplete start.
                lifecycle.rejected(context, responseObserved);
            }
        }
    }

    private boolean checkpoint(Checkpoint phase, SigningContext context, ConfirmedLifecycle lifecycle,
                               AttemptWindow window) throws SQLException {
        return window.fresh() && lifecycle.check(phase, context) && window.fresh()
            && !isRecheckRejected(context.trust(), context.source(), context.preProofs(), window.last,
                context.request().profile())
            && window.fresh();
    }

    private final class AttemptWindow {
        private final Instant started;
        private final long startedTick;
        private final Instant deadline;
        private Instant last;
        private long lastTick;

        private AttemptWindow(Instant started, long startedTick, Instant deadline) {
            this.started = started;
            this.startedTick = startedTick;
            this.deadline = deadline;
            this.last = started;
            this.lastTick = startedTick;
        }

        private boolean fresh() {
            Instant now = clock.instant();
            long tick = System.nanoTime();
            long elapsed = tick - startedTick;
            if (Thread.currentThread().isInterrupted() || now.isBefore(last) || tick - lastTick < 0
                || elapsed < 0 || !now.isBefore(deadline) || !started.plusNanos(elapsed).isBefore(deadline)) {
                return false;
            }
            last = now;
            lastTick = tick;
            return true;
        }
    }

    private boolean isRecheckRejected(TrustView view, VerifiedSource verified, List<Proof> proofs, Instant lower,
                                      ChatExecutionPermitVerifier.Profile profile) throws SQLException {
        var q = verified.query();
        var b = q.candidate().envelope().binding();
        var signed = verified.response().authority();
        if (isOutsideWindow(verified, lower, clock.instant()) || !view.equals(trust.current())
            || !sourceGate.recheck(verified, view.snapshot(), view.pin(), proofs, inventory, profile)) return true;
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
                    p.nonce(), p.issuedAt(), p.expiresAt(), request.profile()));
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
