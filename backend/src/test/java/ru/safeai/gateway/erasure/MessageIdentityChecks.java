package ru.safeai.gateway.erasure;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageIdentityAuthority.*;

/** Real Ed25519 attestation signatures, deliberately simulated IdP and committed read. */
final class MessageIdentityChecks {
    static final String ISSUER = "http://localhost:18881/realms/safeai-erasure-lab";
    static final String A = "11".repeat(32), B = "22".repeat(32), C = "33".repeat(32), D = "44".repeat(32);
    static UUID id(int number) { return new UUID(0, number); }
    static Binding binding() {
        return new Binding(id(1), id(2), id(3), id(4), id(5), id(6), id(7), id(8), Scope.MESSAGE_CONTENT,
                id(9), id(10), new Versions(1,2,3,4,5,6,7,8,9,10), A,B,C);
    }
    static Receipt receipt(Binding b, UUID permit, Instant consumed, Instant auth) throws Exception {
        return new Receipt(context(b,permit), b.tenantId(), b.ownerId(), b.approverId(), ISSUER, 2,
                new Event(id(11),id(12),id(13),A,B,auth),
                new Event(id(14),id(15),id(16),C,D,auth), consumed);
    }
    static SignedPair sign(Binding b, Receipt receipt, Instant issued, Instant expires) throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var policy = new Policy(b.deploymentId(),ISSUER,"message-test",1,A,B,
                HexFormat.of().formatHex(keys.getPublic().getEncoded()), issued.minusSeconds(600),issued.plusSeconds(600));
        var sig = Signature.getInstance("Ed25519");
        sig.initSign(keys.getPrivate());
        sig.update(frame(policy,receipt,issued,expires));
        return new SignedPair(policy,receipt,"mfa,pwd,webauthn",HexFormat.of().formatHex(sig.sign()));
    }
    static MessageIdentityAuthority fixture(Binding b, UUID permit, Instant issued, Instant expires, Instant now) {
        try {
            var receipt = receipt(b, permit,issued,issued.truncatedTo(ChronoUnit.SECONDS));
            var proof = sign(b, receipt, issued, expires);
            return new MessageIdentityAuthority(proof, proof::policy, (operation, context, until) -> receipt,
                    Clock.fixed(now, ZoneOffset.UTC));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("MFA contract mismatch");
    }

    static void run() throws Exception {
        Binding b = binding();
        Instant issued = Instant.parse("2030-01-01T00:00:00Z");
        Instant expires = issued.plusSeconds(14);
        UUID permit = id(20);
        Clock clock = Clock.fixed(issued,ZoneOffset.UTC);
        var receipt = receipt(b,permit,issued,issued);
        var proof = sign(b,receipt,issued,expires);
        var count = new AtomicInteger();
        var check = new MessageIdentityAuthority(proof,proof::policy,
                (op, digest, until) -> count.getAndIncrement() == 0 ? receipt : null, clock);
        check(check.current(b,permit,issued,expires,issued));
        check(!check.current(b,permit,issued,expires,issued));
        var ready = fixture(b,permit,issued,expires,issued);
        check(ready.current(b,permit,issued,expires,issued));
        check(!ready.current(b,id(21),issued,expires,issued));
        check(!ready.current(b,permit,issued,expires.minusSeconds(1),issued));
        check(!ready.current(b,permit,issued,expires,issued.plusSeconds(1)));
        check(!fixture(b,permit,issued,expires,issued.plusSeconds(15))
                .current(b,permit,issued,expires,issued.plusSeconds(15)));
        // A correctly signed permit may never extend the consumed pair's deadline.
        var late = issued.plusSeconds(15).plusNanos(1000);
        check(!fixture(b,permit,issued,late,issued).current(b,permit,issued,late,issued));
        var changed = new Binding(b.deploymentId(), b.operationId(), b.requestId(), b.caseId(), b.tenantId(),
                b.ownerId(), b.chatId(), id(90), b.scope(), b.reviewerId(), b.approverId(), b.versions(), A,B,C);
        check(!ready.current(changed,permit,issued,expires,issued));
        var invalid = new SignedPair(proof.policy(),receipt,proof.methods(),"00".repeat(64));
        check(!new MessageIdentityAuthority(invalid,proof::policy,(op,d,until) -> receipt, clock)
                .current(b,permit,issued,expires,issued));
        var calls = new AtomicInteger();
        check(!new MessageIdentityAuthority(proof, () -> calls.getAndIncrement()==0 ? proof.policy() : null,
                (op,d,until) -> receipt, clock).current(b,permit,issued,expires,issued));
        var substituted = new Receipt(receipt.context(),b.tenantId(),b.ownerId(),b.approverId(),ISSUER,3,
                receipt.first(),receipt.second(),issued);
        check(!new MessageIdentityAuthority(proof,proof::policy,(op,d,until) -> substituted,clock)
                .current(b,permit,issued,expires,issued));
        try {
            new SignedPair(proof.policy(),receipt,"pwd",proof.signature());
            throw new AssertionError("Missing WebAuthn accepted");
        } catch (IllegalArgumentException expected) { /* Exact method set required. */ }
        try {
            new Receipt(receipt.context(),b.tenantId(),b.ownerId(),b.approverId(),ISSUER,2,
                    receipt.first(),receipt.first(),issued);
            throw new AssertionError("Duplicate event accepted");
        } catch (IllegalArgumentException expected) { /* Distinct events required. */ }
    }
    public static void main(String[] args) throws Exception {
        run();
        System.out.println("MESSAGE IDENTITY OFFLINE PASS: signed MFA attestation; simulated IdP and registry");
    }
}
