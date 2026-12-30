package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single retained local PREAUTH. No HTTP DTO, token export, simulated browser or fallback. */
public final class LabCanonicalBrowserEvidence {
    private final AtomicBoolean attempted = new AtomicBoolean();
    private final LabCandidateHandoff.Intent intent;

    LabCanonicalBrowserEvidence(LabCandidateHandoff.Intent intent) {
        this.intent = Objects.requireNonNull(intent);
    }

    /** Created only after browser authentication, V6/V8 reads and signed witness publication. */
    public static final class Evidence {
        private final LabCanonicalAdmission admission;
        private final LabCanonicalMfaAdmission mfa;
        private final Sources sources;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private Evidence(LabCanonicalAdmission admission, LabCanonicalMfaAdmission mfa, Sources sources) {
            this.admission = admission;
            this.mfa = mfa;
            this.sources = sources;
        }

        public boolean claim() { return claimed.compareAndSet(false, true); }
        public LabCanonicalAdmission admission() { return admission; }
        public LabCanonicalMfaAdmission mfa() { return mfa; }
        public ChatExecutionAuthorityReader authority() { return sources.authority(); }

        public record Trust(ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot snapshot,
                            ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin pin) { }

        public Trust current() {
            var observation = sources.trust().read().orElseThrow();
            return new Trust(observation.signed(), observation.pin());
        }

        public ru.safeai.gateway.erasure.ChatExecutionFrozenManifest manifest() {
            var b = admission.envelope().binding();
            var start = java.time.Instant.now();
            try {
                var row = sources.inventory().observe(b.requestId(), b.organizationId()).orElseThrow();
                if (!row.matches(b, start, java.time.Instant.now())) throw new IllegalStateException("Inventory drift");
                return row.manifest(b.manifestRef());
            } catch (java.sql.SQLException denied) {
                throw new IllegalStateException("Inventory unavailable");
            }
        }
    }

    record Sources(JdbcIdentityRegistry registry, ChatExecutionAuthorityReader authority,
                   JdbcInventorySource inventory, IndependentTrustReader trust,
                   LabTrustedSemanticEvidence semantic, LabCanonicalMfaPolicy policy,
                   LabExternalTrustWitness witness) { }

    record Signers(LabCryptographicEvidenceV3.Signer identity,
                   LabCryptographicEvidenceV3.Signer manifest,
                   LabCryptographicEvidenceV3.Signer decision) { }

    Optional<Evidence> collect(String url, char[] authorPassword, char[] stepUpPassword,
                               char[] eventReaderPassword, Sources sources, Signers signers,
                               LabCanonicalWitnessPublisher publisher, LabExternalTrustWitness.Head previous) {
        if (!attempted.compareAndSet(false, true)) return Optional.empty();
        try {
            var clock = Clock.systemUTC();
            var now = clock.instant();
            if (Thread.currentThread().isInterrupted() || now.isBefore(intent.createdAt())
                || !now.isBefore(intent.expiresAt()) || intent.expiresAt().isAfter(intent.createdAt().plusSeconds(120))
                || !"safeai_attestation_lab".equals(LocalDataSource.database(url))
                || java.util.Arrays.equals(authorPassword, stepUpPassword)
                || java.util.Arrays.equals(eventReaderPassword, authorPassword)
                || java.util.Arrays.equals(eventReaderPassword, stepUpPassword)) return Optional.empty();
            var author = new LocalDataSource(url, "safeai_intent_lab", authorPassword);
            var writer = new LocalDataSource(url, "safeai_stepup_lab", stepUpPassword);
            var events = JdbcMfaEventReader.local(url, eventReaderPassword, clock);
            var jdbc = new JdbcPersistentIntentLab(author, writer);
            var actors = intent.state().pair();
            if (!actors.equals(sources.registry().readPair(actors.owner().reference().bindingId(),
                    actors.approver().reference().bindingId()).orElseThrow()) || !jdbc.register(intent))
                return Optional.empty();
            var session = LabCanonicalMfaSession.local(intent, sources.policy(), new JdbcStepUpLab(writer), clock);
            var pair = session.authenticate().orElseThrow();
            var prepared = LabSourceEvidenceV3.prepareTrusted(intent, pair.owner().event(), pair.approver().event(),
                sources.registry(), sources.authority()::observe, sources.trust(), sources.inventory()::observe,
                jdbc, clock).orElseThrow();
            var bundle = LabCryptographicEvidenceV3.collect(prepared, sources.trust(), clock,
                signers.identity(), signers.manifest(), signers.decision()).orElseThrow();
            var mfa = new LabCanonicalMfaAdmission(prepared, bundle, pair, sources.semantic(), sources.policy(),
                LabCanonicalMfaAdmission.jdbcEvents(events), clock);
            var view = sources.trust().read().orElseThrow();
            var envelope = new ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope(
                intent.permitId(), intent.state().binding(), intent.createdAt(), intent.expiresAt());
            // Retain a smaller ceiling than the server deadline. V8 subtracts JDBC latency at each read.
            var limit = LabCanonicalMfaPolicy.earliest(prepared.expiresAt().minusSeconds(1),
                clock.instant().plusSeconds(10));
            var first = mfa.observe(envelope, intent.state().holdRevision(), view.pin(), limit).orElseThrow();
            var head = publisher.publish(prepared, bundle, previous, first.deadline()).orElseThrow();
            if (!head.trust().equals(view.pin())) return Optional.empty();
            var admission = new LabCanonicalAdmission(prepared, bundle, sources.semantic(),
                sources.witness(), head.sequence(), clock, first.deadline());
            var second = mfa.observe(envelope, admission.holdRevision(), head.trust(), first.deadline()).orElseThrow();
            if (!first.sameEvidence(second) || second.observedAt().isBefore(first.observedAt())
                || second.deadline().isBefore(admission.deadline())
                || !clock.instant().isBefore(second.deadline()) || Thread.currentThread().isInterrupted())
                return Optional.empty();
            return Optional.of(new Evidence(admission, mfa, sources));
        } catch (Exception denied) {
            if (denied instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
