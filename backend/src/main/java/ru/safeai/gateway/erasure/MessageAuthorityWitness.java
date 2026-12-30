package ru.safeai.gateway.erasure;

import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

/**
 * Lives on the witness side only. A requester supplies a deployment and nonce, never
 * a journal digest, a timestamp, or an arbitrary signing frame. No private key in the worker.
 */
public final class MessageAuthorityWitness {
    @FunctionalInterface public interface Signer { String sign(byte[] frame) throws Exception; }
    @FunctionalInterface public interface Floor { boolean matches(Head head) throws Exception; }

    record Evidence(Reply reply, Snapshot snapshot) { }

    private final MessageWitnessHistory history;
    private final Floor floor;
    private final Measurement journals;
    private final Signer signer;
    private final Clock clock;
    private Instant last;
    private boolean blocked;

    public MessageAuthorityWitness(MessageWitnessHistory history, Floor floor, Measurement journals,
                                   Signer signer, Clock clock) {
        this.history = Objects.requireNonNull(history);
        this.floor = Objects.requireNonNull(floor);
        this.journals = Objects.requireNonNull(journals);
        this.signer = Objects.requireNonNull(signer);
        this.clock = Objects.requireNonNull(clock);
    }

    private static void require(boolean valid) throws GeneralSecurityException {
        if (!valid) throw new GeneralSecurityException("Witness evidence unavailable");
    }

    private synchronized Instant now() throws GeneralSecurityException {
        Instant value = clock.instant();
        if (last != null && value.isBefore(last)) blocked = true;
        last = value;
        require(!blocked && !Thread.currentThread().isInterrupted());
        return value;
    }

    private MessageAuthorityPolicy.State observe() throws Exception {
        var state = history.verified();
        require(floor.matches(state.head()) && state.head().journals().equals(journals.read()));
        return state;
    }

    // Historical replies remain available after key expiry/revocation. The verifier
    // checks the current snapshot and all proof windows separately for new operations.
    Evidence attest(UUID deployment, String challenge) throws Exception {
        var policy = history.policy();
        require(policy.genesis().pin().deploymentId().equals(deployment)
                && challenge != null && challenge.matches("[a-f0-9]{64}"));
        long start = System.nanoTime();
        Instant issued = now();
        var state = observe();
        var blank = new Reply(state.head(), challenge, issued, issued.plusSeconds(5), "00".repeat(64));
        String signature = signer.sign(blank.frame());
        var reply = new Reply(state.head(), challenge, issued, blank.expiresAt(), signature);
        require(verifySignature(policy.witness(), reply.frame(), signature));
        require(state.head().equals(observe().head()) && now().isBefore(reply.expiresAt()));
        long elapsed = System.nanoTime() - start;
        require(elapsed >= 0 && elapsed < 5_000_000_000L);
        return new Evidence(reply, state.snapshot());
    }
}
