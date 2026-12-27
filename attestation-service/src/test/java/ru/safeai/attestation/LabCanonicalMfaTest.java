// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/LabCanonicalMfaTest.java
package ru.safeai.attestation;

import java.util.UUID;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import static ru.safeai.attestation.LabCanonicalMfaFixture.NOW;

/** Strict real RSA/Ed25519 verification, independent policy and event commitment contract. */
public final class LabCanonicalMfaTest {
    private static int checks;
    private LabCanonicalMfaTest() { }
    private static void check(boolean ok) {
        if(!ok) throw new AssertionError("Canonical MFA check "+(checks+1));
        checks++;
    }

    public static void main(String[] args) throws Exception { runChecks(); }

    static int runChecks() throws Exception {
        checks=0;
        for(var mode:LabCanonicalMfaFixture.Mode.values()) {
            try(var f=mode==LabCanonicalMfaFixture.Mode.VALID
                ? new LabCanonicalMfaFixture() : new LabCanonicalMfaFixture(mode)) {
                if(mode==LabCanonicalMfaFixture.Mode.VALID) {
                    check(f.admission!=null && f.records==2);
                    var e=f.base.admission.envelope(); long h=f.base.admission.holdRevision();
                    var result=f.admission.observe(e,h,f.base.pin,NOW.plusSeconds(5));
                    check(result.isPresent() && result.get().ownerEvent().equals(f.base.ownerEvent)
                        && result.get().approverEvent().equals(f.base.approverEvent)
                        && result.get().ownerAuth().equals(f.base.ownerAuth) && result.get().approverAuth().equals(f.base.approverAuth));
                    check(f.admission.observe(e,h+1,f.base.pin,NOW.plusSeconds(5)).isEmpty());
                    check(f.admission.observe(e,h,new ExternalPin(UUID.randomUUID(),1,"a".repeat(64)),NOW.plusSeconds(5)).isEmpty());
                    check(f.admission.observe(e,h,f.base.pin,NOW).isEmpty());
                    f.missingRows=true; check(f.admission.observe(e,h,f.base.pin,NOW.plusSeconds(5)).isEmpty()); f.missingRows=false;
                    f.mismatchRows=true; check(f.admission.observe(e,h,f.base.pin,NOW.plusSeconds(5)).isEmpty()); f.mismatchRows=false;
                    f.policyLost=true; check(f.admission.observe(e,h,f.base.pin,NOW.plusSeconds(5)).isEmpty()); f.policyLost=false;
                    f.realmChanged=true; check(f.admission.observe(e,h,f.base.pin,NOW.plusSeconds(5)).isEmpty()); f.realmChanged=false;
                    f.base.drift=true; check(f.admission.observe(e,h,f.base.pin,NOW.plusSeconds(5)).isEmpty()); f.base.drift=false;
                    boolean denied;
                    boolean interrupted;
                    try {
                        Thread.currentThread().interrupt();
                        denied=f.admission.observe(e,h,f.base.pin,NOW.plusSeconds(5)).isEmpty();
                    } finally {
                        interrupted=Thread.interrupted();
                    }
                    check(denied && interrupted && !Thread.currentThread().isInterrupted());
                } else {
                    int expected=(mode==LabCanonicalMfaFixture.Mode.AMBIGUOUS_RECORD
                        || mode==LabCanonicalMfaFixture.Mode.POST_RECORD_POLICY_LOSS)?1:0;
                    check(f.admission==null && f.records==expected);
                }
            }
        }
        System.out.println("CANONICAL MFA ADMISSION PASS: "+checks+" checks; signed RSA/Ed25519, simulated realm and event rows; no PERMIT");
        return checks;
    }
}
