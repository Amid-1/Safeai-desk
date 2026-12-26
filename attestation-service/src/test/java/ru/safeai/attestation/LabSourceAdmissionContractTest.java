package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;

import java.time.Instant;
import java.util.UUID;

/** Synthetic test data checks contract consistency, not source provenance. */
final class LabSourceAdmissionContractTest {
    private static final Instant START = Instant.parse("2026-11-28T12:00:00Z");
    private static final Instant CONSUMED = START.plusSeconds(240);
    private static final Instant ISSUED = CONSUMED.plusSeconds(1);
    private static final Instant CHECKED = ISSUED.plusSeconds(1);
    private static final Instant DEADLINE = CONSUMED.plusSeconds(15);
    private static final Instant SHORT = CONSUMED.plusSeconds(9);
    private static final Instant QUERY = CHECKED.plusSeconds(1);
    private static final UUID OWNER_EVENT = UUID.randomUUID();
    private static final UUID APPROVER_EVENT = UUID.randomUUID();

    private record Fixture(LabCandidateHandoff.Intent intent, LabCandidateHandoff.Diagnostic handoff,
                           JdbcPersistentIntentLab.Receipt receipt) {
        Envelope candidate() { return handoff.envelope(); }
        LabCandidateHandoff.State state() { return intent.state(); }
        JdbcPersistentIntentLab.Receipt receipt(UUID operation, UUID permit, String digest, UUID owner,
                UUID approver, JdbcStepUpLab.Consumed consumed) {
            return new JdbcPersistentIntentLab.Receipt(operation, permit, digest, owner, approver, consumed);
        }
        LabCandidateHandoff.State state(long epoch, long hold, long grant, String trust) {
            var s = state();
            return new LabCandidateHandoff.State(s.binding(),
                new IdentityBindingService.Pair(s.pair().owner(), s.pair().approver(), epoch),
                hold, s.grantId(), grant, s.grantExpiresAt(), s.deploymentId(), s.trustRevision(), trust);
        }
    }

    private static Fixture fixture() throws Exception {
        UUID org = UUID.randomUUID();
        var owner = new IdentityBindingService.Active(new IdentityBindingService.Reference(UUID.randomUUID(),
            StepUpOidc.ISSUER, UUID.randomUUID().toString(), 1), org, UUID.randomUUID());
        var approver = new IdentityBindingService.Active(new IdentityBindingService.Reference(UUID.randomUUID(),
            StepUpOidc.ISSUER, UUID.randomUUID().toString(), 2), org, UUID.randomUUID());
        var pair = new IdentityBindingService.Pair(owner, approver, 2);
        var binding = new Binding(UUID.randomUUID(), org, owner.userId(), UUID.randomUUID(),
            UUID.randomUUID(), approver.userId(), 1, 2, 3, 4, 5, 6, 7, 8, 9, 10,
            "a".repeat(64), "b".repeat(64), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var state = new LabCandidateHandoff.State(binding, pair, 1, UUID.randomUUID(), 1,
            START.plusSeconds(600), UUID.randomUUID(), 1, "c".repeat(64));
        var intent = new LabCandidateHandoff.Intent(UUID.randomUUID(), UUID.randomUUID(), state,
            START, START.plusSeconds(300));
        var consumed = new JdbcStepUpLab.Consumed(2, START.plusSeconds(90), START.plusSeconds(230), CONSUMED);
        var candidate = new Envelope(intent.permitId(), binding, ISSUED, intent.expiresAt());
        var handoff = new LabCandidateHandoff.Diagnostic(intent, intent.digest(), OWNER_EVENT, APPROVER_EVENT,
            consumed, candidate, DEADLINE);
        return new Fixture(intent, handoff, new JdbcPersistentIntentLab.Receipt(intent.operation(), intent.permitId(),
            intent.digest(), OWNER_EVENT, APPROVER_EVENT, consumed));
    }

    private static Binding changedBinding(Binding b, UUID organization, String manifest, UUID identityRef) {
        return new Binding(b.requestId(), organization, b.ownerId(), b.chatId(), b.reviewerId(),
            b.executionApproverId(), b.caseVersion(), b.resourceVersion(), b.reviewVersion(),
            b.ownerTokenVersion(), b.reviewerTokenVersion(), b.approverTokenVersion(), b.organizationAuthVersion(),
            b.policyVersion(), b.authorityEpoch(), b.allHoldsEpoch(), b.intakeDigest(), manifest,
            identityRef, b.manifestRef(), b.decisionRef());
    }

    private static void require(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        System.out.println("PASS SOURCE ADMISSION CONTRACT " + label);
    }

    static int runChecks() throws Exception {
        var f = fixture();
        var r = f.receipt();
        var c = f.candidate();
        var s = f.state();
        var b = c.binding();
        var h = f.handoff();
        var w = LabSourceAdmissionContract.check(h, r, c, s, DEADLINE, CHECKED).orElseThrow();
        var narrow = LabSourceAdmissionContract.check(h, r, c, s, SHORT, CHECKED).orElseThrow();
        // Each case must execute; the marker is derived from the exact list length.
        record Case(String label, boolean passed) { }
        var cases = java.util.List.of(
            new Case("human authentication precedes candidate", w.deadline().equals(DEADLINE)
                && r.consumed().ownerAuth().isBefore(c.issuedAt()) && r.consumed().approverAuth().isBefore(c.issuedAt())),
            new Case("earlier source deadline retained", narrow.deadline().equals(SHORT)),
            new Case("later source deadline cannot extend receipt", LabSourceAdmissionContract.check(h,r,c,s,DEADLINE.plusSeconds(100),CHECKED).orElseThrow().deadline().equals(DEADLINE)),
            new Case("null handoff denied", LabSourceAdmissionContract.check(null,r,c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("null receipt denied", LabSourceAdmissionContract.check(h,null,c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("null candidate denied", LabSourceAdmissionContract.check(h,r,null,s,DEADLINE,CHECKED).isEmpty()),
            new Case("null state denied", LabSourceAdmissionContract.check(h,r,c,null,DEADLINE,CHECKED).isEmpty()),
            new Case("null deadline denied", LabSourceAdmissionContract.check(h,r,c,s,null,CHECKED).isEmpty()),
            new Case("null clock denied", LabSourceAdmissionContract.check(h,r,c,s,DEADLINE,null).isEmpty()),
            new Case("different permit denied", LabSourceAdmissionContract.check(h,r,new Envelope(UUID.randomUUID(),c.binding(),c.issuedAt(),c.expiresAt()),s,DEADLINE,CHECKED).isEmpty()),
            new Case("renewed envelope denied", LabSourceAdmissionContract.check(h,r,new Envelope(c.permitId(),c.binding(),c.issuedAt().plusSeconds(1),c.expiresAt()),s,DEADLINE,CHECKED).isEmpty()),
            new Case("same permit with other tenant denied", LabSourceAdmissionContract.check(h,r,
                new Envelope(c.permitId(),changedBinding(b,UUID.randomUUID(),b.manifestDigest(),b.identityProofRef()),
                    c.issuedAt(),c.expiresAt()),s,DEADLINE,CHECKED).isEmpty()),
            new Case("same permit with other manifest denied", LabSourceAdmissionContract.check(h,r,
                new Envelope(c.permitId(),changedBinding(b,b.organizationId(),"d".repeat(64),b.identityProofRef()),
                    c.issuedAt(),c.expiresAt()),s,DEADLINE,CHECKED).isEmpty()),
            new Case("same permit with new identity reference denied", LabSourceAdmissionContract.check(h,r,
                new Envelope(c.permitId(),changedBinding(b,b.organizationId(),b.manifestDigest(),UUID.randomUUID()),
                    c.issuedAt(),c.expiresAt()),s,DEADLINE,CHECKED).isEmpty()),
            new Case("same permit with extended envelope denied", LabSourceAdmissionContract.check(h,r,
                new Envelope(c.permitId(),b,c.issuedAt(),c.expiresAt().plusSeconds(1)),s,DEADLINE,CHECKED).isEmpty()),
            new Case("wrong operation receipt denied", LabSourceAdmissionContract.check(h,f.receipt(UUID.randomUUID(),r.permit(),r.digest(),r.owner(),r.approver(),r.consumed()),c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("wrong permit receipt denied", LabSourceAdmissionContract.check(h,f.receipt(r.operation(),UUID.randomUUID(),r.digest(),r.owner(),r.approver(),r.consumed()),c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("wrong digest receipt denied", LabSourceAdmissionContract.check(h,f.receipt(r.operation(),r.permit(),"0".repeat(64),r.owner(),r.approver(),r.consumed()),c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("swapped events denied", LabSourceAdmissionContract.check(h,f.receipt(r.operation(),r.permit(),r.digest(),r.approver(),r.owner(),r.consumed()),c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("changed epoch receipt denied", LabSourceAdmissionContract.check(h,f.receipt(r.operation(),r.permit(),r.digest(),r.owner(),r.approver(),new JdbcStepUpLab.Consumed(3,r.consumed().ownerAuth(),r.consumed().approverAuth(),CONSUMED)),c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("changed auth time receipt denied", LabSourceAdmissionContract.check(h,f.receipt(r.operation(),r.permit(),r.digest(),r.owner(),r.approver(),new JdbcStepUpLab.Consumed(2,r.consumed().ownerAuth().plusSeconds(1),r.consumed().approverAuth(),CONSUMED)),c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("auth before intent denied", LabSourceAdmissionContract.check(h,f.receipt(r.operation(),r.permit(),r.digest(),r.owner(),r.approver(),new JdbcStepUpLab.Consumed(2,START.minusSeconds(1),r.consumed().approverAuth(),CONSUMED)),c,s,DEADLINE,CHECKED).isEmpty()),
            new Case("registry drift denied", LabSourceAdmissionContract.check(h,r,c,f.state(3,1,1,s.trustDigest()),DEADLINE,CHECKED).isEmpty()),
            new Case("hold drift denied", LabSourceAdmissionContract.check(h,r,c,f.state(2,2,1,s.trustDigest()),DEADLINE,CHECKED).isEmpty()),
            new Case("grant drift denied", LabSourceAdmissionContract.check(h,r,c,f.state(2,1,2,s.trustDigest()),DEADLINE,CHECKED).isEmpty()),
            new Case("trust drift denied", LabSourceAdmissionContract.check(h,r,c,f.state(2,1,1,"d".repeat(64)),DEADLINE,CHECKED).isEmpty()),
            new Case("check before candidate denied", LabSourceAdmissionContract.check(h,r,c,s,DEADLINE,ISSUED.minusNanos(1)).isEmpty()),
            new Case("deadline equality denied", LabSourceAdmissionContract.check(h,r,c,s,DEADLINE,DEADLINE).isEmpty()),
            new Case("earlier deadline equality denied", LabSourceAdmissionContract.check(h,r,c,s,SHORT,SHORT).isEmpty()),
            new Case("query in original window", w.matchesQuery(c,r,s,QUERY,DEADLINE,QUERY)),
            new Case("query at narrowed deadline permitted as expiry only", narrow.matchesQuery(c,r,s,QUERY,SHORT,SHORT.minusNanos(1))),
            new Case("query cannot restart window", !w.matchesQuery(c,r,s,QUERY,QUERY.plusSeconds(15),QUERY)),
            new Case("narrowed window cannot reopen", !narrow.matchesQuery(c,r,s,QUERY,DEADLINE,QUERY)),
            new Case("query before admission denied", !w.matchesQuery(c,r,s,ISSUED,DEADLINE,QUERY)),
            new Case("empty query window denied", !w.matchesQuery(c,r,s,QUERY,QUERY,QUERY)),
            new Case("query clock rollback denied", !w.matchesQuery(c,r,s,QUERY,DEADLINE,QUERY.minusNanos(1))),
            new Case("query expiry equality denied", !w.matchesQuery(c,r,s,QUERY,DEADLINE,DEADLINE)),
            new Case("recheck missing receipt denied", !w.matchesQuery(c,null,s,QUERY,DEADLINE,QUERY)),
            new Case("recheck substituted receipt denied", !w.matchesQuery(c,
                f.receipt(r.operation(),r.permit(),r.digest(),UUID.randomUUID(),r.approver(),r.consumed()),s,QUERY,DEADLINE,QUERY)),
            new Case("recheck missing state denied", !w.matchesQuery(c,r,null,QUERY,DEADLINE,QUERY)),
            new Case("recheck changed state denied", !w.matchesQuery(c,r,f.state(3,1,1,s.trustDigest()),QUERY,DEADLINE,QUERY)),
            new Case("recheck missing candidate denied", !w.matchesQuery(null,r,s,QUERY,DEADLINE,QUERY)),
            new Case("recheck missing query start denied", !w.matchesQuery(c,r,s,null,DEADLINE,QUERY)),
            new Case("recheck missing query expiry denied", !w.matchesQuery(c,r,s,QUERY,null,QUERY)),
            new Case("recheck missing current time denied", !w.matchesQuery(c,r,s,QUERY,DEADLINE,null))
        );
        for (Case test : cases) require(test.passed(), test.label());
        System.out.println("SOURCE ADMISSION CONTRACT JAVA PASS: " + cases.size() + " checks; diagnostic only; no PERMIT");
        return cases.size();
    }

    public static void main(String[] args) throws Exception {
        if (runChecks() != 45) throw new AssertionError("Unexpected check count");
    }
}
