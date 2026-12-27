package ru.safeai.gateway.erasure;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ru.safeai.attestation.LabCanonicalAdmissionFixture;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Identity;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Authority;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Response;

import static ru.safeai.attestation.LabCanonicalAdmissionFixture.NOW;
import static ru.safeai.attestation.LabCanonicalAdmissionFixture.sign;

/** Actual bridge + core and signed lab witnesses; simulated DB, journal and step-up. */
public final class LabCanonicalBridgeTest {
    private static final String EMPTY = "00".repeat(64);
    private static int checks;
    private LabCanonicalBridgeTest() { }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Canonical bridge check " + (checks+1));
        checks++;
    }

    private static void run(boolean driftAfterFinish, boolean wrongEvent) throws Exception {
        try (var f = new LabCanonicalAdmissionFixture()) {
            var e=f.admission.envelope(); var b=e.binding(); var a=f.authority;
            var proofs=new ArrayList<Proof>();
            for(var key:f.signed.snapshot().keys()) {
                var p=key.purpose(); if(p==Purpose.PERMIT) continue;
                UUID nonce=UUID.randomUUID();
                proofs.add(new Proof(p,key.keyId(),nonce,e.issuedAt(),e.expiresAt(),sign(f.keys.get(p),
                    ChatExecutionPermitVerifier.signingBytes(e,p,key.keyId(),nonce,e.issuedAt(),e.expiresAt()))));
            }
            var trace=new ArrayList<String>(); var burned=new HashSet<UUID>();
            var issuer=new ChatExecutionPermitIssuer(Clock.fixed(NOW,ZoneOffset.UTC),f.store,
                ()->new ChatExecutionPermitIssuer.TrustView(f.signed,f.pin),q->{
                    // Synthetic proof is solely for this test; never an assertion about a real human.
                    var i=new Identity(wrongEvent?UUID.randomUUID():f.ownerEvent,f.ownerAuth,f.approverEvent,f.approverAuth,
                        ChatExecutionSourceEvidence.Assurance.PHISHING_RESISTANT_MFA,NOW,"IDENTITY-v1",EMPTY);
                    i=new Identity(i.ownerEvent(),i.ownerAuthenticatedAt(),i.approverEvent(),i.approverAuthenticatedAt(),
                        i.assurance(),i.signedAt(),i.keyId(),sign(f.keys.get(Purpose.IDENTITY),ChatExecutionSourceEvidence.identityBytes(q,i)));
                    var grant=new Authority(a.grantId(),a.grantRevision(),NOW,a.grantExpiresAt(),"INDEPENDENT_DECISION-v1",EMPTY);
                    return new Response(i,new Authority(grant.grantId(),grant.grantRevision(),grant.observedAt(),grant.grantExpiresAt(),
                        grant.keyId(),sign(f.keys.get(Purpose.INDEPENDENT_DECISION),ChatExecutionSourceEvidence.authorityBytes(q,i,grant))));
                },(r,o,actor)->Optional.of(a),()->new ChatExecutionInventoryReader.Observation(new ChatExecutionAssessment.Binding(
                    b.requestId(),b.organizationId(),b.ownerId(),b.chatId(),b.caseVersion(),b.resourceVersion(),b.reviewVersion(),
                    f.admission.holdRevision(),b.reviewerId(),b.reviewerTokenVersion(),b.ownerTokenVersion(),b.organizationAuthVersion(),
                    b.policyVersion(),b.intakeDigest()),f.inventory.manifest(b.manifestRef())),reservation->{
                    if(reservation.references().stream().anyMatch(burned::contains)) return false;
                    burned.addAll(reservation.references()); trace.add("reserve"); return true;
                },req->{trace.add("sign"); return sign(f.keys.get(Purpose.PERMIT),req.bytes());});
            var journal=new LabSigningOutcomeJournal.Sink() {
                @Override public void begin(LabSigningOutcomeJournal.Attempt attempt) { trace.add("start"); }
                @Override public void finish(LabSigningOutcomeJournal.Attempt attempt,LabSigningOutcomeJournal.State state,
                                             LabSigningOutcomeJournal.VerifiedObservation proof) {
                    if(state!=LabSigningOutcomeJournal.State.VERIFIED || proof==null) throw new AssertionError("unexpected terminal "+state);
                    proof.digestFor(attempt); trace.add("finish");
                    f.drift=driftAfterFinish;
                }
            };
            var lifecycle=new LabConfirmedPermitLifecycle(f.admission,journal,f.store,f.keys.get(Purpose.PERMIT).getPublic());
            var result=lifecycle.issue(issuer,proofs);
            if(wrongEvent) check(result.isEmpty() && trace.isEmpty());
            else {
                check(result.isPresent()!=driftAfterFinish && trace.equals(List.of("reserve","start","sign","finish")) && burned.size()==11);
                check(lifecycle.issue(issuer,proofs).isEmpty() && trace.size()==4);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        run(false,false); run(true,false); run(false,true);
        System.out.println("CANONICAL BRIDGE OFFLINE PASS: "+checks+" checks; simulated identity and DB; signed sources; no released PERMIT");
    }
}
