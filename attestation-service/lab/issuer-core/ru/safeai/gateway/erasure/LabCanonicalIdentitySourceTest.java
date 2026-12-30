package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabCanonicalMfaFixture;
import ru.safeai.attestation.LabCanonicalAdmissionFixture;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Candidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Profile;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Query;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

public final class LabCanonicalIdentitySourceTest {
    private static int checks;
    private LabCanonicalIdentitySourceTest() { }
    private static void check(boolean ok) {
        if(!ok) throw new AssertionError("Canonical identity source check "+(checks+1));
        checks++;
    }

    private enum Fault { NONE, AFTER_START, AFTER_KMS, AFTER_TERMINAL }

    private static void pipeline(Fault fault) throws Exception {
        try(var f=new LabCanonicalMfaFixture()) {
            var b=f.base;
            var e=b.admission.envelope();
            var binding=e.binding();
            var now=f.clock().instant();
            var proofs=new java.util.ArrayList<ChatExecutionPermitVerifier.Proof>();
            for(var key:b.signed.snapshot().keys()) {
                var purpose=key.purpose(); if(purpose==Purpose.PERMIT) continue;
                UUID nonce=UUID.randomUUID();
                proofs.add(new ChatExecutionPermitVerifier.Proof(purpose,key.keyId(),nonce,now,e.expiresAt(),
                    LabCanonicalAdmissionFixture.sign(b.keys.get(purpose),ChatExecutionPermitVerifier.signingBytes(
                        e,purpose,key.keyId(),nonce,now,e.expiresAt(),Profile.CHALLENGE_BOUND))));
            }
            java.util.function.Supplier<ChatExecutionInventoryReader.Observation> inventory=()->new ChatExecutionInventoryReader.Observation(
                new ChatExecutionAssessment.Binding(binding.requestId(),binding.organizationId(),binding.ownerId(),binding.chatId(),
                    binding.caseVersion(),binding.resourceVersion(),binding.reviewVersion(),b.admission.holdRevision(),
                    binding.reviewerId(),binding.reviewerTokenVersion(),binding.ownerTokenVersion(),binding.organizationAuthVersion(),
                    binding.policyVersion(),binding.intakeDigest()),b.inventory.manifest(binding.manifestRef()));
            var identity=new LabCanonicalIdentitySource(f.admission,b.store,f.clock(),"IDENTITY-v1",
                bytes->LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.IDENTITY),bytes));
            var authority=new ChatExecutionAuthorityAttestor(f.clock(),b.store,(r,o,a)->java.util.Optional.of(b.authority),
                "INDEPENDENT_DECISION-v1",bytes->LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.INDEPENDENT_DECISION),bytes));
            var trace=new java.util.ArrayList<String>();
            var issuer=new ChatExecutionPermitIssuer(f.clock(),b.store,()->new ChatExecutionPermitIssuer.TrustView(b.signed,b.pin),
                q->{
                    var id=identity.attest(q,b.signed).orElseThrow();
                    return new ChatExecutionSourceEvidence.Response(id,authority.attestChallengeBound(q,id,b.signed,b.pin,proofs,inventory).orElseThrow());
                },(r,o,a)->java.util.Optional.of(b.authority),inventory,
                reservation->{trace.add("reserve"); return true;},
                request->{
                    trace.add("sign");
                    if(fault==Fault.AFTER_KMS) f.policyLost=true;
                    return LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.PERMIT),request.bytes());
                });
            var journal=new LabSigningOutcomeJournal.Sink() {
                @Override public void begin(LabSigningOutcomeJournal.Attempt attempt) {
                    trace.add("start");
                    if(fault==Fault.AFTER_START) f.policyLost=true;
                }
                @Override public void finish(LabSigningOutcomeJournal.Attempt attempt,LabSigningOutcomeJournal.State state,
                                             LabSigningOutcomeJournal.VerifiedObservation proof) {
                    trace.add(state.name());
                    if(state==LabSigningOutcomeJournal.State.VERIFIED) {
                        if(proof==null) throw new AssertionError("Missing observation");
                        proof.digestFor(attempt);
                    }
                    if(fault==Fault.AFTER_TERMINAL) f.policyLost=true;
                }
            };
            var lifecycle=LabConfirmedPermitLifecycle.strict(b.admission,journal,b.store,b.keys.get(Purpose.PERMIT).getPublic(),f.admission);
            var result=lifecycle.issue(issuer,proofs);
            var expected=switch(fault) {
                case NONE, AFTER_TERMINAL -> java.util.List.of("reserve","start","sign","VERIFIED");
                case AFTER_START -> java.util.List.of("reserve","start","UNKNOWN");
                case AFTER_KMS -> java.util.List.of("reserve","start","sign","DENIED");
            };
            check(result.isPresent()==(fault==Fault.NONE) && trace.equals(expected));
        }
    }

    public static void main(String[] args) throws Exception {
        try(var f=new LabCanonicalMfaFixture()) {
            var b=f.base;
            Instant now=f.clock().instant();
            var candidate=new Candidate(b.admission.envelope(),b.admission.holdRevision());
            var q=new Query(candidate,b.pin,UUID.randomUUID(),now,now.plusSeconds(5),Profile.CHALLENGE_BOUND);
            var calls=new AtomicInteger();
            var source=new LabCanonicalIdentitySource(f.admission,b.store,f.clock(),"IDENTITY-v1",bytes->{
                calls.incrementAndGet();
                return LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.IDENTITY),bytes);
            });
            var identity=source.attest(q,b.signed).orElseThrow();
            check(calls.get()==1 && identity.ownerEvent().equals(b.ownerEvent) && identity.approverEvent().equals(b.approverEvent));
            check(!new ChatExecutionSourceEvidence(f.clock(),b.store).isIdentityInvalid(q,identity,b.signed));
            check(source.attest(new Query(candidate,b.pin,q.nonce(),now,now.plusSeconds(5)),b.signed).isEmpty() && calls.get()==1);
            check(source.attest(new Query(candidate,b.pin,b.ownerEvent,now,now.plusSeconds(5),Profile.CHALLENGE_BOUND),b.signed).isEmpty()
                && calls.get()==1);
            f.mismatchRows=true; check(source.attest(q,b.signed).isEmpty() && calls.get()==1); f.mismatchRows=false;
            f.policyLost=true; check(source.attest(q,b.signed).isEmpty() && calls.get()==1); f.policyLost=false;
            var wrongKey=new LabCanonicalIdentitySource(f.admission,b.store,f.clock(),"PERMIT-v1",bytes->{
                calls.incrementAndGet(); return LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.PERMIT),bytes);
            });
            check(wrongKey.attest(q,b.signed).isEmpty() && calls.get()==1);
            var badSigner=new LabCanonicalIdentitySource(f.admission,b.store,f.clock(),"IDENTITY-v1",bytes->{
                calls.incrementAndGet(); return LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.PERMIT),bytes);
            });
            check(badSigner.attest(q,b.signed).isEmpty() && calls.get()==2);
            var drift=new LabCanonicalIdentitySource(f.admission,b.store,f.clock(),"IDENTITY-v1",bytes->{
                calls.incrementAndGet(); f.policyLost=true;
                return LabCanonicalAdmissionFixture.sign(b.keys.get(Purpose.IDENTITY),bytes);
            });
            check(drift.attest(q,b.signed).isEmpty() && calls.get()==3); f.policyLost=false;
            var ambiguous=new LabCanonicalIdentitySource(f.admission,b.store,f.clock(),"IDENTITY-v1",bytes->{
                calls.incrementAndGet(); throw new java.io.IOException("Simulated signing acknowledgement loss");
            });
            check(ambiguous.attest(q,b.signed).isEmpty() && calls.get()==4);
        }
        for(var fault:Fault.values()) pipeline(fault);
        System.out.println("CANONICAL IDENTITY SOURCE PASS: "+checks+" checks; signed V2 source, simulated event rows and signer; no PERMIT");
    }
}
