package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabCanonicalAdmission;
import ru.safeai.attestation.LabCanonicalMfaAdmission;
import ru.safeai.attestation.LabIssuerCoreTransit;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;

import javax.sql.DataSource;
import java.security.PublicKey;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Strict LAB path. Only an observation leaves this class. Never expose the candidate or proofs. */
final class LabCanonicalAttempt {
    private final AtomicBoolean attempted = new AtomicBoolean();
    private final LabCanonicalAdmission admission;
    private final LabCanonicalMfaAdmission mfa;
    private final ChatExecutionTrustStore store;
    private final ChatExecutionPermitIssuer.TrustSource trust;
    private final ChatExecutionAuthorityAttestor.Lookup authority;
    private final Supplier<ChatExecutionInventoryReader.Observation> inventory;
    private final PublicKey pin;

    LabCanonicalAttempt(LabCanonicalAdmission admission, LabCanonicalMfaAdmission mfa,
                        ChatExecutionTrustStore store, ChatExecutionPermitIssuer.TrustSource trust,
                        ChatExecutionAuthorityAttestor.Lookup authority,
                        Supplier<ChatExecutionInventoryReader.Observation> inventory, PublicKey pin) {
        this.admission = Objects.requireNonNull(admission);
        this.mfa = Objects.requireNonNull(mfa);
        this.store = Objects.requireNonNull(store);
        this.trust = Objects.requireNonNull(trust);
        this.authority = Objects.requireNonNull(authority);
        this.inventory = Objects.requireNonNull(inventory);
        this.pin = Objects.requireNonNull(pin);
    }

    static LabCanonicalAttempt fromBrowser(ru.safeai.attestation.LabCanonicalBrowserEvidence.Evidence evidence,
                                           ChatExecutionTrustStore store, PublicKey pin) {
        if (!evidence.claim()) throw new IllegalStateException("Browser evidence already claimed");
        var admission = evidence.admission();
        var b = admission.envelope().binding();
        return new LabCanonicalAttempt(admission, evidence.mfa(), store, () -> {
            var view = evidence.current();
            return new ChatExecutionPermitIssuer.TrustView(view.snapshot(), view.pin());
        }, evidence.authority()::observe, () -> new ChatExecutionInventoryReader.Observation(
            new ChatExecutionAssessment.Binding(b.requestId(), b.organizationId(), b.ownerId(), b.chatId(),
                b.caseVersion(), b.resourceVersion(), b.reviewVersion(), admission.holdRevision(), b.reviewerId(),
                b.reviewerTokenVersion(), b.ownerTokenVersion(), b.organizationAuthVersion(), b.policyVersion(),
                b.intakeDigest()), evidence.manifest()), pin);
    }

    boolean verifyOnce(List<Proof> proofs, LabCanonicalIdentitySource.Signer identity,
                       ChatExecutionAuthorityAttestor.Signer decision, DataSource reserver,
                       DataSource writer, DataSource verifier, Process isolatedWorker) {
        try (var channel = new LabCanonicalProcessTransit(isolatedWorker)) {
            if (reserver == writer || reserver == verifier) return false;
            var reservations = new ChatExecutionPermitJournalLab(reserver);
            return verify(proofs, identity, decision, reservation -> {
                if (!reservations.reserve(reservation)) return false;
                channel.bind(reservation.deadline());
                return true;
            },
                LabSigningOutcomeJournal.jdbc(writer, verifier), channel, Clock.systemUTC());
        }
    }

    // Package-private seam for deterministic failure injection. Same core, strict MFA and witness checks.
    boolean verify(List<Proof> proofs, LabCanonicalIdentitySource.Signer identity,
                   ChatExecutionAuthorityAttestor.Signer decision, ChatExecutionPermitIssuer.Journal reservations,
                   LabSigningOutcomeJournal.Sink journal, LabIssuerCoreTransit.Transport transport, Clock clock) {
        if (!attempted.compareAndSet(false, true)) return false;
        try {
            var retained = List.copyOf(proofs);
            var view = trust.current();
            if (!store.verifySnapshot(view.snapshot(), view.pin()) || !admission.proofsAfterReceipt(retained)
                || !clock.instant().isBefore(admission.deadline()) || Thread.currentThread().isInterrupted()) return false;
            var keys = view.snapshot().snapshot().keys();
            var permit = keys.stream().filter(k -> k.purpose() == Purpose.PERMIT).findFirst().orElseThrow();
            if (permit.revoked() || !"lab-issuer-core".equals(permit.keyId())
                || !permit.publicKeyHex().equals(HexFormat.of().formatHex(pin.getEncoded()))) return false;
            var identityKey = keys.stream().filter(k -> k.purpose() == Purpose.IDENTITY).findFirst().orElseThrow();
            var decisionKey = keys.stream().filter(k -> k.purpose() == Purpose.INDEPENDENT_DECISION).findFirst().orElseThrow();
            var ids = new LabCanonicalIdentitySource(mfa, store, clock, identityKey.keyId(), identity);
            var decisions = new ChatExecutionAuthorityAttestor(clock, store, authority, decisionKey.keyId(), decision);
            var transit = LabIssuerCoreTransit.challengeBound(pin, transport);
            var lifecycle = LabConfirmedPermitLifecycle.strict(admission, journal, store, pin, mfa);
            var issuer = new ChatExecutionPermitIssuer(clock, store, () -> {
                if (!view.equals(trust.current())) throw new IllegalStateException("Trust changed");
                return view;
            }, query -> {
                var signed = ids.attest(query, view.snapshot()).orElseThrow();
                var current = trust.current();
                if (!view.equals(current)) throw new IllegalStateException("Trust changed");
                var grant = decisions.attestChallengeBound(query, signed, current.snapshot(), current.pin(),
                    retained, inventory).orElseThrow();
                return new ChatExecutionSourceEvidence.Response(signed, grant);
            }, authority, inventory, reservations, request -> transit.sign(request.bytes()));
            return lifecycle.issue(issuer, retained).isPresent();
        } catch (RuntimeException denied) {
            return false;
        }
    }
}
