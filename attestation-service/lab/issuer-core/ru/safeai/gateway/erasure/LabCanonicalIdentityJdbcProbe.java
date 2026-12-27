package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabCanonicalMfaJdbcFixture;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Candidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Profile;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Query;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual canonical identity signer + actual PostgreSQL V6/V8; no PERMIT release. */
public final class LabCanonicalIdentityJdbcProbe {
    private LabCanonicalIdentityJdbcProbe() { }

    private static void require(boolean condition, String stage) {
        if (!condition) throw new AssertionError("MFA JDBC DIAGNOSTIC: " + stage);
    }

    private static Query query(LabCanonicalMfaJdbcFixture f) {
        Instant now = f.clock().instant();
        Instant expires = now.plusSeconds(5);
        if (f.deadline().isBefore(expires)) expires = f.deadline();
        require(now.isBefore(expires), "SOURCE_WINDOW");
        return new Query(new Candidate(f.envelope, f.holdRevision), f.pin, UUID.randomUUID(), now, expires,
            Profile.CHALLENGE_BOUND);
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 0, "NO_ARGUMENTS");
        var f = new LabCanonicalMfaJdbcFixture();
        var calls = new AtomicInteger();
        LabCanonicalIdentitySource.Signer signer = bytes -> {
            calls.incrementAndGet();
            return f.signIdentity(bytes);
        };
        var source = new LabCanonicalIdentitySource(f.admission(), f.store, f.clock(), "IDENTITY-v1", signer);
        var q = query(f);
        var identity = source.attest(q, f.signed)
            .orElseThrow(() -> new AssertionError("MFA JDBC DIAGNOSTIC: SIGNED_IDENTITY"));
        require(calls.get() == 1 && identity.ownerEvent().equals(f.ownerEvent) && identity.approverEvent().equals(f.approverEvent)
            && !new ChatExecutionSourceEvidence(f.clock(), f.store).isIdentityInvalid(q, identity, f.signed), "IDENTITY_VERIFY");
        var denied = new LabCanonicalIdentitySource(f.deniedReader(), f.store, f.clock(), "IDENTITY-v1", signer);
        require(denied.attest(query(f), f.signed).isEmpty() && calls.get() == 1, "WRITER_SECRET_SIGNED");
        // Parent removes the exact V8 role's login while all other sources stay
        // live. The positive read/sign/verify is required before this barrier.
        System.out.println("CANONICAL MFA JDBC READY");
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            require("READER_DISABLED".equals(input.readLine()), "NO_REVOCATION_BARRIER");
            require(source.attest(query(f), f.signed).isEmpty() && calls.get() == 1, "DISABLED_READER_SIGNED");
            require(f.clock().instant().isBefore(f.deadline()), "DENIAL_AFTER_EXPIRY");
        }
        System.out.println("CANONICAL IDENTITY JDBC LIVE PASS: actual V6/V8; signed identity; wrong secret and reader revocation denied; test IdP and keys; no PERMIT");
    }
}
