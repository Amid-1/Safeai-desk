package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader.Observation;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Real disposable V1–V7 JDBC path. Only the Python container harness launches this class. */
final class LabCommittedReceiptJdbcIT {
    private static final Clock CLOCK=Clock.systemUTC();
    private static UUID id(long n) { return new UUID(0,n); }
    private static void require(boolean good,String message) {
        if (!good) throw new AssertionError(message);
    }
    private static String env(String name) {
        String value=System.getenv(name);
        if (value==null || value.isBlank()) throw new IllegalArgumentException("Missing disposable test environment");
        return value;
    }
    private static LocalDataSource source(String role,String secret) {
        String url=env("SAFEAI_RECEIPT_IT_URL");
        require(LocalDataSource.database(url).equals("safeai_attestation_lab"),"Wrong test database");
        return new LocalDataSource(url,role,env(secret).toCharArray());
    }
    private static JdbcCommittedReceiptReader.Observation requireRead(JdbcCommittedReceiptReader reader,
            LabSourceEvidenceV3.Prepared prepared, String stage) {
        var attempt=reader.attempt(prepared);
        return attempt.observation().orElseThrow(() -> new AssertionError(
            "RECEIPT JDBC DIAGNOSTIC: "+stage+" "+attempt.denial()));
    }

    public static void main(String[] args) throws Exception {
        require(args.length==1,"Expected fixture creation timestamp");
        Instant created=Instant.ofEpochSecond(Long.parseLong(args[0]));
        UUID org=id(201), ownerEvent=id(33002), approverEvent=id(33003);
        var pair=new IdentityBindingService.Pair(
            new IdentityBindingService.Active(new IdentityBindingService.Reference(id(13),
                IdentityBindingService.LAB_ISSUER,id(113).toString(),12),org,id(301)),
            new IdentityBindingService.Active(new IdentityBindingService.Reference(id(2),
                IdentityBindingService.LAB_ISSUER,id(102).toString(),2),org,id(302)),12);
        var b=new Binding(id(1901),org,id(301),id(1902),id(1903),id(302),1,2,3,4,5,6,7,8,9,10,
            "a".repeat(64),"b".repeat(64),id(1904),id(1905),id(1906));
        var state=new LabCandidateHandoff.State(b,pair,1,id(1910),1,created.plusSeconds(600),id(1911),1,"c".repeat(64));
        var intent=new LabCandidateHandoff.Intent(id(33000),id(33001),state,created,created.plusSeconds(300));
        var registry=new JdbcIdentityRegistry(source("safeai_idbind_reader","SAFEAI_RECEIPT_IT_REGISTRY"));
        var author=source("safeai_intent_lab","SAFEAI_RECEIPT_IT_AUTHOR");
        var verifier=source("safeai_stepup_lab","SAFEAI_RECEIPT_IT_VERIFIER");
        // Authority/inventory/trust admission is a later stage; this test deliberately uses synthetic authority.
        IdentityBindingService.Authority authority=(r,o,a)->Optional.of(new Observation(
            b.requestId(),b.organizationId(),b.executionApproverId(),state.grantId(),state.grantRevision(),
            state.grantExpiresAt(),CLOCK.instant(),b.ownerId(),b.reviewerId(),b.chatId(),b.caseVersion(),
            b.resourceVersion(),b.reviewVersion(),state.holdRevision(),b.ownerTokenVersion(),b.reviewerTokenVersion(),
            b.approverTokenVersion(),b.organizationAuthVersion(),b.policyVersion(),b.authorityEpoch(),b.allHoldsEpoch(),b.intakeDigest()));
        var prepared=LabSourceEvidenceV3.prepare(intent,ownerEvent,approverEvent,registry,authority,
            ()->new LabSourceEvidenceV3.Context(b,state.holdRevision(),state.deploymentId(),state.trustRevision(),state.trustDigest()),
            new JdbcPersistentIntentLab(author,verifier),CLOCK).orElseThrow();
        var reader=JdbcCommittedReceiptReader.local(env("SAFEAI_RECEIPT_IT_URL"),
            env("SAFEAI_RECEIPT_IT_READER").toCharArray(),CLOCK);
        // Parent first snapshots exact committed ledgers before any independent read.
        System.out.println("RECEIPT JDBC COMMITTED");
        try (var input=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            require("READ".equals(input.readLine()),"Missing disposable read barrier");
            var first=requireRead(reader,prepared,"FIRST_READ");
            var second=requireRead(reader,prepared,"SECOND_READ");
            require(first.receipt().equals(prepared.receipt()) && first.identity().equals(pair)
                && second.receipt().equals(first.receipt()) && second.identity().equals(pair),
                "RECEIPT JDBC DIAGNOSTIC: CROSS_READ RECEIPT_OR_IDENTITY_MISMATCH");
            require(!second.observedAt().isBefore(first.databaseCheckedAt())
                && !second.completedAt().isBefore(first.completedAt()),
                "RECEIPT JDBC DIAGNOSTIC: CROSS_READ CLOCK_ORDER");
            require(first.deadline().equals(prepared.expiresAt()) && second.deadline().equals(first.deadline()),
                "RECEIPT JDBC DIAGNOSTIC: CROSS_READ DEADLINE_MISMATCH");
            // Deliberately move only this test reader's JVM clock forward. The same
            // original Prepared and DB deadline must survive a fresh real JDBC read.
            var skewedReader=JdbcCommittedReceiptReader.local(env("SAFEAI_RECEIPT_IT_URL"),
                env("SAFEAI_RECEIPT_IT_READER").toCharArray(),Clock.offset(CLOCK,Duration.ofSeconds(1)));
            var skewed=requireRead(skewedReader,prepared,"SKEWED_READ");
            require(skewed.receipt().equals(first.receipt()) && skewed.identity().equals(first.identity())
                && !skewed.observedAt().isBefore(second.databaseCheckedAt())
                && skewed.deadline().equals(prepared.expiresAt()),
                "RECEIPT JDBC DIAGNOSTIC: SKEWED_READ SNAPSHOT_OR_DEADLINE_MISMATCH");
            require(new JdbcCommittedReceiptReader(verifier,CLOCK).observe(prepared).isEmpty(),
                "RECEIPT JDBC DIAGNOSTIC: NEGATIVE_WRITER UNEXPECTED_ALLOW");
            require(CLOCK.instant().isBefore(prepared.expiresAt()),
                "RECEIPT JDBC DIAGNOSTIC: NEGATIVE_WRITER DEADLINE");
            System.out.println("RECEIPT JDBC READY");
            require("REVOKED".equals(input.readLine()),"Missing disposable revocation barrier");
            require(CLOCK.instant().isBefore(prepared.expiresAt()),"Revocation fixture expired before read");
            require(reader.observe(prepared).isEmpty(),"Revoked identity accepted");
            require(CLOCK.instant().isBefore(prepared.expiresAt()),"Revocation assertion crossed deadline");
        }
        System.out.println("COMMITTED RECEIPT JDBC LIVE CASE PASS: exact receipt; fresh read; wrong role denied; revoked identity denied");
    }
}
