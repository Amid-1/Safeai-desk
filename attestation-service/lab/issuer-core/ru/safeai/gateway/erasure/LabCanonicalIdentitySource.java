package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabCanonicalMfaAdmission;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Profile;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Identity;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Query;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** LAB V2 identity Source Evidence; no caller-supplied assurance or event IDs. */
final class LabCanonicalIdentitySource {
    /** Provision an isolated identity-purpose signing service, never a PERMIT key. */
    @FunctionalInterface interface Signer { String sign(byte[] bytes) throws Exception; }
    private final LabCanonicalMfaAdmission admission;
    private final ChatExecutionTrustStore trust;
    private final ChatExecutionSourceEvidence verifier;
    private final Clock clock;
    private final String keyId;
    private final Signer signer;

    LabCanonicalIdentitySource(LabCanonicalMfaAdmission admission,ChatExecutionTrustStore trust,
                               Clock clock,String keyId,Signer signer) {
        this.admission=Objects.requireNonNull(admission); this.trust=Objects.requireNonNull(trust);
        this.clock=Objects.requireNonNull(clock); this.verifier=new ChatExecutionSourceEvidence(clock,trust);
        if(keyId==null || !keyId.matches("[A-Za-z0-9._-]{1,64}")) throw new IllegalArgumentException("Invalid identity key");
        this.keyId=keyId; this.signer=Objects.requireNonNull(signer);
    }

    /** Source response is returned only after independently verified pre/post measurements and signature. */
    Optional<Identity> attest(Query q,SignedSnapshot snapshot) {
        try {
            long startedTick=System.nanoTime();
            Instant start=clock.instant();
            if(q==null || q.profile()!=Profile.CHALLENGE_BOUND || !current(q,start)
                || snapshot==null || !trust.verifySnapshot(snapshot,q.pin())) return Optional.empty();
            var active=snapshot.snapshot().keys().stream().filter(k->k.purpose()==Purpose.IDENTITY && keyId.equals(k.keyId()))
                .findFirst().orElseThrow();
            if(active.revoked() || start.isBefore(active.validFrom()) || q.expiresAt().isAfter(active.validUntil())
                || q.expiresAt().isAfter(snapshot.snapshot().validUntil())) return Optional.empty();
            var first=admission.observe(q.candidate().envelope(),q.candidate().holdRevision(),q.pin(),q.expiresAt()).orElseThrow();
            Instant issued=clock.instant();
            if(first.observedAt().isBefore(start) || issued.isBefore(first.observedAt())
                || !current(q,issued) || !elapsedWithin(start,startedTick,q.expiresAt()) || first.deadline().isBefore(q.expiresAt())
                || first.ownerEvent().equals(q.nonce()) || first.approverEvent().equals(q.nonce())) return Optional.empty();
            var unsigned=new Identity(first.ownerEvent(),first.ownerAuth(),first.approverEvent(),first.approverAuth(),
                ChatExecutionSourceEvidence.Assurance.PHISHING_RESISTANT_MFA,issued,keyId,"0".repeat(128));
            String signature=signer.sign(ChatExecutionSourceEvidence.identityBytes(q,unsigned)); // one attempt
            Instant afterSign=clock.instant();
            if(afterSign.isBefore(issued) || !current(q,afterSign) || !elapsedWithin(start,startedTick,q.expiresAt())) return Optional.empty();
            var signed=new Identity(unsigned.ownerEvent(),unsigned.ownerAuthenticatedAt(),unsigned.approverEvent(),
                unsigned.approverAuthenticatedAt(),unsigned.assurance(),issued,keyId,signature);
            if(verifier.isIdentityInvalid(q,signed,snapshot)) return Optional.empty();
            var second=admission.observe(q.candidate().envelope(),q.candidate().holdRevision(),q.pin(),q.expiresAt()).orElseThrow();
            Instant end=clock.instant();
            if(second.observedAt().isBefore(afterSign) || end.isBefore(second.observedAt())
                || !current(q,end) || !elapsedWithin(start,startedTick,q.expiresAt()) || second.deadline().isBefore(q.expiresAt()) || !first.sameEvidence(second)
                || verifier.isIdentityInvalid(q,signed,snapshot)) return Optional.empty();
            return Optional.of(signed);
        } catch(Exception failure) {
            if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static boolean elapsedWithin(Instant start,long startedTick,Instant deadline) {
        long elapsed=System.nanoTime()-startedTick;
        return elapsed>=0 && start.plusNanos(elapsed).isBefore(deadline);
    }

    private static boolean current(Query q,Instant now) {
        return !now.isBefore(q.issuedAt()) && now.isBefore(q.expiresAt()) && !Thread.currentThread().isInterrupted();
    }
}
