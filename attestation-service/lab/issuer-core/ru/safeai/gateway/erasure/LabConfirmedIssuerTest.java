package ru.safeai.gateway.erasure;

import java.security.Signature;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Checkpoint;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.SigningContext;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.IssuedCandidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;

/** Real core and Ed25519; fault-injected independent sources and journal. */
public final class LabConfirmedIssuerTest {
    private static int checks;
    private LabConfirmedIssuerTest() { }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Confirmed issuer check " + (checks + 1));
        checks++;
    }

    private static final class Scenario implements ChatExecutionPermitIssuer.ConfirmedLifecycle {
        final LabPermitIssuerCoreProbe.Fixture f = new LabPermitIssuerCoreProbe.Fixture();
        final List<String> calls = new ArrayList<>();
        Runnable begin = () -> { };
        Runnable signed = () -> { };
        Runnable confirmed = () -> { };
        Checkpoint deny;
        boolean loseBegin, loseSign, loseEnd, invalidSignature;
        int terminal;
        Scenario() throws Exception {
            var original = f.reserve;
            f.reserve = r -> { calls.add("reserve"); return original.reserve(r); };
        }
        @Override public boolean check(Checkpoint phase, SigningContext context) {
            calls.add(phase.name());
            return phase != deny;
        }
        @Override public void begin(SigningContext context) throws SQLException {
            calls.add("begin");
            begin.run();
            if (loseBegin) throw new SQLException("lost start acknowledgement");
        }
        @Override public void verified(SigningContext context, IssuedCandidate candidate) throws SQLException {
            calls.add("verified"); terminal++;
            try {
                LabSigningOutcomeJournal.verify(LabSigningOutcomeJournal.Attempt.from(context.reservation(), context.request()),
                    context.request(), candidate, context.trust(), f.store, f.keys.get(Purpose.PERMIT).getPublic());
            } catch (java.security.GeneralSecurityException e) { throw new SQLException(e); }
            confirmed.run();
            if (loseEnd) throw new SQLException("lost terminal acknowledgement");
        }
        @Override public void rejected(SigningContext context, boolean observed) {
            terminal++; calls.add(observed ? "denied" : "unknown");
        }
        Optional<IssuedCandidate> run() { return run(f.base.plusSeconds(10)); }
        Optional<IssuedCandidate> run(Instant ceiling) {
            return f.service(req -> {
                calls.add("sign");
                signed.run();
                if (loseSign) throw new IllegalStateException("lost signing response");
                if (invalidSignature) return "00".repeat(64);
                try {
                    var sig = Signature.getInstance("Ed25519");
                    sig.initSign(f.keys.get(Purpose.PERMIT).getPrivate());
                    sig.update(req.bytes());
                    return HexFormat.of().formatHex(sig.sign());
                } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
            }).issueConfirmed(f.candidate, f.confirmedProofs(), ceiling, this);
        }
    }

    public static void main(String[] args) throws Exception {
        var ok = new Scenario();
        var result = ok.run().orElseThrow();
        check(ok.calls.equals(List.of("RESERVATION", "reserve", "begin", "PRE_SIGN", "sign", "POST_SIGN",
            "verified", "OUTCOME_CONFIRMATION")) && ok.terminal == 1
            && ok.f.store.verify(ok.f.view.snapshot(), ok.f.view.pin(), result.envelope(), result.proofs(),
                result.envelope().binding(), ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND)
                == ChatExecutionPermitVerifier.Result.VERIFIED_ENVELOPE_ONLY
            && result.reservation().deadline().equals(ok.f.base.plusSeconds(10)));
        check(ok.run().isEmpty() && ok.f.signs.get() == 1 && ok.terminal == 1);
        var pre = new Scenario(); pre.deny = Checkpoint.RESERVATION;
        check(pre.run().isEmpty() && pre.calls.equals(List.of("RESERVATION")));
        var start = new Scenario(); start.loseBegin = true;
        check(start.run().isEmpty() && start.f.signs.get() == 0 && start.terminal == 0);
        var changed = new Scenario(); changed.begin = () -> changed.f.changed = true;
        check(changed.run().isEmpty() && changed.f.signs.get() == 0 && changed.terminal == 1);
        var hold = new Scenario(); hold.begin = () -> hold.f.authority = (r,o,a) -> Optional.empty();
        check(hold.run().isEmpty() && hold.f.signs.get() == 0 && hold.terminal == 1);
        var lost = new Scenario(); lost.loseSign = true;
        check(lost.run().isEmpty() && lost.calls.getLast().equals("unknown") && lost.terminal == 1);
        check(lost.run().isEmpty() && lost.f.signs.get() == 1 && lost.terminal == 1);
        var bad = new Scenario(); bad.invalidSignature = true;
        check(bad.run().isEmpty() && bad.calls.getLast().equals("denied") && bad.terminal == 1);
        var post = new Scenario(); post.signed = () -> post.f.changed = true;
        check(post.run().isEmpty() && post.calls.getLast().equals("denied") && post.terminal == 1);
        var end = new Scenario(); end.loseEnd = true;
        check(end.run().isEmpty() && end.calls.getLast().equals("verified") && end.terminal == 1);
        var drift = new Scenario(); drift.confirmed = () -> drift.f.changed = true;
        check(drift.run().isEmpty() && drift.calls.getLast().equals("OUTCOME_CONFIRMATION") && drift.terminal == 1);
        var trust = new Scenario(); trust.confirmed = () -> trust.f.view = null;
        check(trust.run().isEmpty() && trust.terminal == 1);
        var rev = new Scenario(); rev.confirmed = () -> rev.f.authority = (r,o,a) -> Optional.empty();
        check(rev.run().isEmpty() && rev.terminal == 1);
        var exp = new Scenario(); exp.confirmed = () -> exp.f.clock.now = exp.f.base.plusSeconds(10);
        check(exp.run().isEmpty() && exp.terminal == 1);
        var early = new Scenario();
        check(early.run(early.f.base).isEmpty() && early.f.fetches.get() == 0 && early.calls.isEmpty());
        var interrupt = new Scenario();
        Thread.currentThread().interrupt();
        try { check(interrupt.run().isEmpty() && Thread.currentThread().isInterrupted() && interrupt.calls.isEmpty()); }
        finally { Thread.interrupted(); }
        var rolled = new Scenario(); rolled.confirmed = () -> rolled.f.clock.now = rolled.f.base.minusSeconds(1);
        check(rolled.run().isEmpty() && rolled.terminal == 1);
        // The KMS adapter must not become a generic chosen-message signer.
        var frame = new ChatExecutionPermitIssuer.SigningRequest(result.envelope(), "lab-issuer-core",
            result.proofs().getLast().nonce(),result.proofs().getLast().issuedAt(),result.envelope().expiresAt(),
            ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND).bytes();
        check(LabCanonicalSigningFrame.validChallengeBound(frame));
        check(!LabCanonicalSigningFrame.valid(frame));
        check(!LabCanonicalSigningFrame.validChallengeBound(java.util.Arrays.copyOf(frame,frame.length-1)));
        check(!LabCanonicalSigningFrame.validChallengeBound(java.util.Arrays.copyOf(frame,frame.length+1)));
        byte[] altered=frame.clone(); altered[altered.length-1]=(byte)'G';
        check(!LabCanonicalSigningFrame.validChallengeBound(altered));
        var transportCalls=new java.util.concurrent.atomic.AtomicInteger();
        var transit=ru.safeai.attestation.LabIssuerCoreTransit.challengeBound(ok.f.keys.get(Purpose.PERMIT).getPublic(),
            bytes->{transportCalls.incrementAndGet(); throw new java.io.IOException("unexpected");});
        try { transit.sign(java.util.Arrays.copyOf(frame,frame.length+1)); throw new AssertionError("Invalid frame signed"); }
        catch(IllegalStateException expected) { check(transportCalls.get()==0); }
        // A valid V2 frame receives a signature only in the explicitly selected V2 adapter.
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var v2 = ru.safeai.attestation.LabIssuerCoreTransit.challengeBound(
            ok.f.keys.get(Purpose.PERMIT).getPublic(), bytes -> {
                calls.incrementAndGet();
                var sig = Signature.getInstance("Ed25519");
                sig.initSign(ok.f.keys.get(Purpose.PERMIT).getPrivate()); sig.update(bytes);
                return ("{\"data\":{\"signature\":\"vault:v1:" +
                    java.util.Base64.getEncoder().encodeToString(sig.sign()) + "\"}}")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            });
        check(v2.sign(frame).matches("[0-9a-f]{128}") && calls.get() == 1);
        var historical = new ChatExecutionPermitIssuer.SigningRequest(result.envelope(), "lab-issuer-core",
            result.proofs().getLast().nonce(),result.proofs().getLast().issuedAt(),result.envelope().expiresAt()).bytes();
        var denyHistorical = ru.safeai.attestation.LabIssuerCoreTransit.challengeBound(
            ok.f.keys.get(Purpose.PERMIT).getPublic(), bytes -> { calls.incrementAndGet(); return bytes; });
        try { denyHistorical.sign(historical); throw new AssertionError("V1 frame signed in V2"); }
        catch(IllegalStateException expected) { check(calls.get() == 1); }
        var denyV2 = new ru.safeai.attestation.LabIssuerCoreTransit(ok.f.keys.get(Purpose.PERMIT).getPublic(),
            bytes -> { calls.incrementAndGet(); return bytes; });
        try { denyV2.sign(frame); throw new AssertionError("V2 frame signed in V1"); }
        catch(IllegalStateException expected) { check(calls.get() == 1); }
        System.out.println("CONFIRMED ISSUER OFFLINE PASS: " + checks + " checks; simulated sources and journal; no released PERMIT");
    }
}
