package ru.safeai.attestation;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** A single retained PREAUTH attempt; not a request DTO or a legacy ACR diagnostic. */
final class LabCanonicalMfaSession {
    enum Role { OWNER, APPROVER }

    /** Test seams are internal; the actual local entry uses JDBC and the browser. */
    interface Recorder {
        Instant start(UUID event, UUID operation, String digest, IdentityBindingService.Pair pair,
                      String role, String nonceDigest) throws Exception;
        void record(UUID event, StepUpOidc.Verified verified) throws Exception;
    }
    @FunctionalInterface interface Browser {
        StepUpOidc.Verified authenticate(UUID subject, String nonce, Instant started, Clock clock) throws Exception;
    }

    /** Token contents are never retained; only digests and verified metadata. */
    record Event(UUID operation, String intentDigest, UUID event, Role role, UUID subject,
                 String nonceDigest, String tokenDigest, Instant authenticatedAt) {
        Event {
            Objects.requireNonNull(operation); Objects.requireNonNull(event); Objects.requireNonNull(role);
            Objects.requireNonNull(subject); Objects.requireNonNull(authenticatedAt);
            if (!validDigest(intentDigest) || !validDigest(nonceDigest) || !validDigest(tokenDigest))
                throw new IllegalArgumentException("Invalid event commitment");
        }
        private static boolean validDigest(String s) { return s!=null && s.matches("[0-9a-f]{64}"); }
    }

    /** Only the completed, policy-checked JDBC path can make a pair. */
    static final class Pair {
        private final LabCandidateHandoff.Intent intent;
        private final Recorded owner;
        private final Recorded approver;
        private final LabCanonicalMfaPolicy.Pin policy;
        private Pair(LabCandidateHandoff.Intent intent, Recorded owner, Recorded approver, LabCanonicalMfaPolicy.Pin policy) {
            this.intent=intent; this.owner=owner; this.approver=approver; this.policy=policy;
        }
        LabCandidateHandoff.Intent intent() { return intent; }
        Event owner() { return owner.event(); }
        Event approver() { return approver.event(); }
        LabCanonicalMfaPolicy.Pin policy() { return policy; }
        boolean accepts(LabCanonicalMfaPolicy.Observation current, Instant now) {
            return current!=null && policy.equals(current.pin()) && current.accepts(owner.verified(),now)
                && current.accepts(approver.verified(),now);
        }
    }

    private record Recorded(Event event, StepUpOidc.Verified verified) { }
    private final LabCandidateHandoff.Intent intent;
    private final LabCanonicalMfaPolicy policy;
    private final Recorder recorder;
    private final Browser browser;
    private final Clock clock;
    private final Supplier<UUID> ids;
    private final Supplier<String> nonces;
    private boolean attempted;
    private Instant sessionStart;
    private long startedTick;

    static LabCanonicalMfaSession local(LabCandidateHandoff.Intent intent, LabCanonicalMfaPolicy policy,
                                        JdbcStepUpLab writer, Clock clock) {
        return jdbc(intent, policy, writer, new LabBrowserOidc()::authenticate, clock);
    }

    /** Test-only browser substitution; the writer and challenge commitments remain real JDBC. */
    static LabCanonicalMfaSession jdbc(LabCandidateHandoff.Intent intent, LabCanonicalMfaPolicy policy,
                                      JdbcStepUpLab writer, Browser browser, Clock clock) {
        Objects.requireNonNull(writer);
        return new LabCanonicalMfaSession(intent,policy,new Recorder() {
            @Override public Instant start(UUID event,UUID operation,String digest,IdentityBindingService.Pair pair,
                                           String role,String nonceDigest) throws Exception {
                return writer.start(event,operation,digest,pair,role,nonceDigest);
            }
            @Override public void record(UUID event,StepUpOidc.Verified verified) throws Exception { writer.record(event,verified); }
        },browser,clock,UUID::randomUUID,LabBrowserOidc::random);
    }

    LabCanonicalMfaSession(LabCandidateHandoff.Intent intent, LabCanonicalMfaPolicy policy, Recorder recorder,
                           Browser browser, Clock clock,Supplier<UUID> ids,Supplier<String> nonces) {
        this.intent=Objects.requireNonNull(intent); this.policy=Objects.requireNonNull(policy);
        this.recorder=Objects.requireNonNull(recorder); this.browser=Objects.requireNonNull(browser);
        this.clock=Objects.requireNonNull(clock); this.ids=Objects.requireNonNull(ids); this.nonces=Objects.requireNonNull(nonces);
    }

    /** No second attempt after a browser, policy, JDBC commit or interruption failure. */
    synchronized Optional<Pair> authenticate() {
        if (attempted) return Optional.empty();
        attempted=true;
        try {
            startedTick=System.nanoTime();
            Instant start=clock.instant();
            sessionStart=start;
            if (!within(start) || intent.expiresAt().isAfter(intent.createdAt().plusSeconds(120))) return Optional.empty();
            var initial=policy.read().orElseThrow();
            if (!initial.pin().deployment().equals(intent.state().deploymentId())) return Optional.empty();
            var owner=authenticate(Role.OWNER,initial.pin(),start);
            var approver=authenticate(Role.APPROVER,initial.pin(),owner.event().authenticatedAt());
            var current=policy.read().orElseThrow();
            Instant end=clock.instant();
            var pair=new Pair(intent,owner,approver,initial.pin());
            if (!within(end) || !pair.accepts(current,end)
                || owner.event().event().equals(approver.event().event())
                || owner.event().subject().equals(approver.event().subject())
                || owner.event().nonceDigest().equals(approver.event().nonceDigest())
                || owner.event().tokenDigest().equals(approver.event().tokenDigest())
                || approver.event().authenticatedAt().isBefore(owner.event().authenticatedAt())) return Optional.empty();
            return Optional.of(pair);
        } catch(Exception failure) {
            if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private Recorded authenticate(Role role, LabCanonicalMfaPolicy.Pin expected, Instant floor) throws Exception {
        Instant before=clock.instant();
        var current=policy.read().orElseThrow();
        if (!within(before) || before.isBefore(floor) || !current.pin().equals(expected))
            throw new IllegalStateException("MFA policy or clock changed");
        UUID id=Objects.requireNonNull(ids.get());
        String nonce=Objects.requireNonNull(nonces.get());
        if (id.equals(new UUID(0,0)) || !nonce.matches("[A-Za-z0-9_-]{43}")) throw new IllegalStateException("Invalid challenge");
        var actors=intent.state().pair();
        var actor=role==Role.OWNER?actors.owner():actors.approver();
        UUID subject=UUID.fromString(actor.reference().subject());
        String nonceDigest=StepUpOidc.digest(nonce), digest=intent.digest();
        Instant started=recorder.start(id,intent.operation(),digest,actors,role.name(),nonceDigest);
        Instant afterStart=clock.instant();
        if (started==null || started.isBefore(before) || afterStart.isBefore(started) || !within(afterStart))
            throw new IllegalStateException("Invalid committed challenge");
        var verified=browser.authenticate(subject,nonce,started,clock);
        var fresh=policy.read().orElseThrow();
        Instant checked=clock.instant();
        if (verified==null || !subject.equals(verified.subject()) || !nonceDigest.equals(verified.nonceDigest())
            || checked.isBefore(afterStart) || !within(checked) || verified.authenticatedAt().isBefore(started.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
            || verified.authenticatedAt().isBefore(intent.createdAt()) || !fresh.pin().equals(expected)
            || !fresh.accepts(verified,checked)) throw new IllegalStateException("MFA refused");
        recorder.record(id,verified); // exact digest committed once; exception/ambiguous ack denies
        var post=policy.read().orElseThrow();
        Instant end=clock.instant();
        if (end.isBefore(checked) || !within(end) || !post.pin().equals(expected) || !post.accepts(verified,end))
            throw new IllegalStateException("MFA commitment no longer current");
        return new Recorded(new Event(intent.operation(),digest,id,role,subject,nonceDigest,verified.tokenDigest(),
            verified.authenticatedAt()),verified);
    }

    private boolean within(Instant now) {
        long elapsed=System.nanoTime()-startedTick;
        return sessionStart!=null && elapsed>=0 && !now.isBefore(sessionStart) && !now.isBefore(intent.createdAt())
            && now.isBefore(intent.expiresAt()) && sessionStart.plusNanos(elapsed).isBefore(intent.expiresAt())
            && !Thread.currentThread().isInterrupted();
    }
}
