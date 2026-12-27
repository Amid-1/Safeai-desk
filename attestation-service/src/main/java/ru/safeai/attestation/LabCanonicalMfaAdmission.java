package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Independent V2 identity admission. V6 verifies the retained receipt and
 * semantic path; a separate event reader MUST additionally read exact nonce
 * and token digests from committed step-up rows. V6 alone is insufficient.
 * No signing, runtime entry or automatic promotion of diagnostic evidence.
 */
public final class LabCanonicalMfaAdmission {
    /** Observation from a separately provisioned read-only event source, never from the retained pair. */
    record EventRows(LabCanonicalMfaSession.Event owner, LabCanonicalMfaSession.Event approver,
                     Instant observedAt, Instant deadline) { }
    @FunctionalInterface interface EventReader {
        Optional<EventRows> read(UUID operation, String intentDigest, UUID owner, UUID approver) throws Exception;
    }

    /** Immutable output has no public constructor and is not a bearer credential. */
    public static final class Observation {
        private final UUID ownerEvent, approverEvent;
        private final Instant ownerAuth, approverAuth, observedAt, deadline;
        private final String policyDigest;
        private Observation(LabCanonicalMfaSession.Pair pair,Instant observedAt,Instant deadline) {
            ownerEvent=pair.owner().event(); approverEvent=pair.approver().event();
            ownerAuth=pair.owner().authenticatedAt(); approverAuth=pair.approver().authenticatedAt();
            policyDigest=pair.policy().digest(); this.observedAt=observedAt; this.deadline=deadline;
        }
        public UUID ownerEvent() { return ownerEvent; }
        public UUID approverEvent() { return approverEvent; }
        public Instant ownerAuth() { return ownerAuth; }
        public Instant approverAuth() { return approverAuth; }
        public Instant observedAt() { return observedAt; }
        public Instant deadline() { return deadline; }
        public boolean sameEvidence(Observation other) {
            return other!=null && ownerEvent.equals(other.ownerEvent) && approverEvent.equals(other.approverEvent)
                && ownerAuth.equals(other.ownerAuth) && approverAuth.equals(other.approverAuth)
                && policyDigest.equals(other.policyDigest);
        }
    }

    private final LabSourceEvidenceV3.Prepared prepared;
    private final LabCryptographicEvidenceV3.Bundle bundle;
    private final LabCanonicalMfaSession.Pair pair;
    private final LabTrustedSemanticEvidence semantic;
    private final LabCanonicalMfaPolicy policy;
    private final EventReader events;
    private final Clock clock;
    private final Envelope envelope;

    /** Concrete local V8 source; no sharing of writer or V6 credentials. */
    static LabCanonicalMfaAdmission local(LabSourceEvidenceV3.Prepared prepared,
            LabCryptographicEvidenceV3.Bundle bundle, LabCanonicalMfaSession.Pair pair,
            LabTrustedSemanticEvidence semantic, LabCanonicalMfaPolicy policy,
            String readerUrl, char[] readerPassword, Clock clock) {
        return new LabCanonicalMfaAdmission(prepared,bundle,pair,semantic,policy,
            jdbcEvents(JdbcMfaEventReader.local(readerUrl,readerPassword,clock)),clock);
    }

    static EventReader jdbcEvents(JdbcMfaEventReader reader) {
        Objects.requireNonNull(reader);
        return (operation,digest,owner,approver) -> reader.read(operation,digest,owner,approver)
            .map(rows -> new EventRows(project(operation,digest,rows.owner(),LabCanonicalMfaSession.Role.OWNER),
                project(operation,digest,rows.approver(),LabCanonicalMfaSession.Role.APPROVER),
                rows.observedAt(),rows.deadline()));
    }

    private static LabCanonicalMfaSession.Event project(UUID operation,String digest,JdbcMfaEventReader.Event event,
                                                       LabCanonicalMfaSession.Role role) {
        return new LabCanonicalMfaSession.Event(operation,digest,event.event(),role,event.subject(),
            event.nonceDigest(),event.tokenDigest(),event.authenticatedAt());
    }

    LabCanonicalMfaAdmission(LabSourceEvidenceV3.Prepared prepared, LabCryptographicEvidenceV3.Bundle bundle,
                             LabCanonicalMfaSession.Pair pair, LabTrustedSemanticEvidence semantic,
                             LabCanonicalMfaPolicy policy, EventReader events, Clock clock) {
        this.prepared=Objects.requireNonNull(prepared); this.bundle=Objects.requireNonNull(bundle);
        this.pair=Objects.requireNonNull(pair); this.semantic=Objects.requireNonNull(semantic);
        this.policy=Objects.requireNonNull(policy); this.events=Objects.requireNonNull(events);
        this.clock=Objects.requireNonNull(clock);
        var i=prepared.intent();
        if (!prepared.trustedContext() || !pair.intent().equals(i) || i.expiresAt().isAfter(i.createdAt().plusSeconds(120)))
            throw new IllegalArgumentException("Independent V2 intent required");
        envelope=new Envelope(i.permitId(),i.state().binding(),i.createdAt(),i.expiresAt());
    }

    public Optional<Observation> observe(Envelope expected,long holdRevision,ExternalPin trustPin,Instant ceiling) {
        try {
            long startedTick=System.nanoTime();
            Instant start=clock.instant();
            var state=prepared.intent().state();
            var receipt=prepared.receipt();
            Instant deadline=LabCanonicalMfaPolicy.earliest(ceiling,prepared.expiresAt());
            if (!envelope.equals(expected) || state.holdRevision()!=holdRevision || trustPin==null
                || !state.deploymentId().equals(trustPin.deploymentId()) || state.trustRevision()!=trustPin.revision()
                || !state.trustDigest().equals(trustPin.snapshotSha256()) || !start.isBefore(deadline)
                || start.isBefore(receipt.consumed().consumedAt())
                || !receipt.owner().equals(pair.owner().event()) || !receipt.approver().equals(pair.approver().event())
                || !receipt.consumed().ownerAuth().equals(pair.owner().authenticatedAt())
                || !receipt.consumed().approverAuth().equals(pair.approver().authenticatedAt())
                || Thread.currentThread().isInterrupted()) return Optional.empty();
            var first=semantic.verify(prepared,bundle,deadline).orElseThrow();
            deadline=LabCanonicalMfaPolicy.earliest(deadline,first.deadline());
            Instant beforeEvent=clock.instant();
            var rows=events.read(receipt.operation(),receipt.digest(),receipt.owner(),receipt.approver()).orElseThrow();
            Instant afterEvent=clock.instant();
            if (beforeEvent.isBefore(first.checkedAt()) || rows.observedAt()==null || rows.deadline()==null
                || rows.observedAt().isBefore(beforeEvent) || afterEvent.isBefore(rows.observedAt())
                || !rows.deadline().isAfter(afterEvent) || rows.deadline().isAfter(rows.observedAt().plusSeconds(15))
                || !pair.owner().equals(rows.owner()) || !pair.approver().equals(rows.approver())) return Optional.empty();
            deadline=LabCanonicalMfaPolicy.earliest(deadline,rows.deadline());
            var current=policy.read().orElseThrow();
            Instant afterPolicy=clock.instant();
            if (current.observedAt().isBefore(afterEvent) || !pair.accepts(current,afterPolicy)) return Optional.empty();
            deadline=LabCanonicalMfaPolicy.earliest(deadline,current.deadline());
            var second=semantic.verify(prepared,bundle,deadline).orElseThrow();
            Instant beforeFinalPolicy=clock.instant();
            var finalPolicy=policy.read().orElseThrow();
            Instant end=clock.instant();
            deadline=LabCanonicalMfaPolicy.earliest(deadline,LabCanonicalMfaPolicy.earliest(second.deadline(),finalPolicy.deadline()));
            long elapsed=System.nanoTime()-startedTick;
            if (second.checkedAt().isBefore(afterPolicy) || beforeFinalPolicy.isBefore(second.checkedAt())
                || finalPolicy.observedAt().isBefore(beforeFinalPolicy) || end.isBefore(finalPolicy.observedAt())
                || elapsed<0 || !start.plusNanos(elapsed).isBefore(deadline) || !end.isBefore(deadline)
                || !pair.accepts(finalPolicy,end) || Thread.currentThread().isInterrupted()) return Optional.empty();
            return Optional.of(new Observation(pair,end,deadline));
        } catch(Exception failure) {
            if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
