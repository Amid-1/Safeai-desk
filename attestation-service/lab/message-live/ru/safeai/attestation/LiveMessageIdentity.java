package ru.safeai.attestation;

import org.jspecify.annotations.NonNull;
import ru.safeai.attestation.IdentityBindingService.Active;
import ru.safeai.attestation.IdentityBindingService.Pair;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope;
import ru.safeai.gateway.erasure.MessageIdentityAuthority;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.CurrentPolicy;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Event;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Policy;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Receipt;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.SignedPair;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Two fresh browser logins for one disposable MESSAGE_CONTENT operation. The caller
 * supplies independent policy pins and isolated credentials. A failure at any point
 * ends this attempt, including an uncertain commit or a lost signing response.
 */
public final class LiveMessageIdentity {
    private static final List<String> METHODS = List.of("mfa", "pwd", "webauthn");

    private LiveMessageIdentity() { }

    @FunctionalInterface
    public interface Attestor {
        String sign(Policy policy, Receipt receipt, Instant issuedAt, Instant expiresAt) throws Exception;
    }

    public record Session(MessageIdentityAuthority identity, Instant issuedAt, Instant expiresAt) {
        @Override public @NonNull String toString() { return "Session[private]"; }
    }

    // Only tests in this lab package can substitute a browser. Even there the
    // Verified constructor is private to the RS256 verifier.
    @FunctionalInterface
    interface Browser {
        StepUpOidc.Verified authenticate(UUID subject, String nonce, Instant started, Clock clock) throws Exception;
    }

    public static Session authenticate(Binding binding, UUID permit, UUID ownerBinding, UUID approverBinding,
                                       DataSource registryReader, DataSource stepUp, DataSource receiptReader,
                                       CurrentPolicy pins, Attestor signer, Clock clock) throws Exception {
        return authenticate(binding, permit, ownerBinding, approverBinding, registryReader, stepUp,
                receiptReader, pins, signer, clock, (subject, nonce, started, time) -> {
                    try (var profile = new IsolatedChrome()) {
                        return new LabBrowserOidc().authenticate(subject, nonce, started, time, profile::open);
                    }
                });
    }

    static Session authenticate(Binding binding, UUID permit, UUID ownerBinding, UUID approverBinding,
                                DataSource registryReader, DataSource stepUp, DataSource receiptReader,
                                CurrentPolicy pins, Attestor signer, Clock clock, Browser browser) throws Exception {
        try {
            Objects.requireNonNull(signer);
            Objects.requireNonNull(receiptReader);
            require(binding.scope() == Scope.MESSAGE_CONTENT && registryReader != stepUp
                    && registryReader != receiptReader && stepUp != receiptReader);
            var context = MessageIdentityAuthority.context(binding, permit);
            var registry = new JdbcIdentityRegistry(registryReader);
            var writer = new JdbcStepUpLab(stepUp);
            var pair = registry.readPair(ownerBinding, approverBinding).orElseThrow();
            var policy = pins.read();
            require(policy.deployment().equals(binding.deploymentId())
                    && StepUpOidc.ISSUER.equals(policy.issuer()) && StepUpOidc.CLIENT.equals(policy.audience()));
            checkActor(pair.owner(), ownerBinding, binding.tenantId(), binding.ownerId());
            checkActor(pair.approver(), approverBinding, binding.tenantId(), binding.approverId());

            var attempt = new Attempt(binding.operationId(), context, pair, registry, writer, policy, pins,
                    browser, clock);
            var first = attempt.challenge(true);
            var second = attempt.challenge(false);

            // V2 consumes both committed challenges exactly once. Never call the
            // attestor before receiving the matching, durable consumption.
            attempt.refresh();
            var consumed = writer.consume(binding.operationId(), context, first.event().event(), second.event().event());
            require(consumed.epoch() == pair.registryEpoch()
                    && consumed.ownerAuth().equals(first.event().authenticatedAt())
                    && consumed.approverAuth().equals(second.event().authenticatedAt()));
            var issued = consumed.consumedAt();
            var expires = issued.plusSeconds(14);
            var receipt = new Receipt(context, binding.tenantId(), binding.ownerId(), binding.approverId(),
                    policy.issuer(), consumed.epoch(), first.event(), second.event(), issued);
            attempt.refresh();
            require(!attempt.now(expires).isBefore(issued) && !expires.isAfter(policy.validUntil())
                    && first.covers(expires) && second.covers(expires));
            var signed = new SignedPair(policy, receipt, String.join(",", METHODS),
                    signer.sign(policy, receipt, issued, expires));
            var identity = new MessageIdentityAuthority(signed, pins, receiptReader, clock);
            // Independently read the exact committed receipt and verify the
            // attestation with fresh policy reads both before and after the read.
            require(identity.current(binding, permit, issued, expires, attempt.now(expires)));
            attempt.now(expires);
            return new Session(identity, issued, expires);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // SQL, HTTP, URLs and provider errors must not cross this boundary.
            throw new IllegalStateException("Message step-up denied");
        }
    }

    private static void checkActor(Active actor, UUID reference, UUID tenant, UUID user) {
        require(reference.equals(actor.reference().bindingId()) && StepUpOidc.ISSUER.equals(actor.reference().issuer())
                && tenant.equals(actor.organizationId()) && user.equals(actor.userId()));
    }

    private record Recorded(Event event, Instant challengeEnd, Instant tokenEnd) {
        boolean covers(Instant end) {
            return !end.isAfter(challengeEnd) && !end.isAfter(tokenEnd)
                    && !end.isAfter(event.authenticatedAt().plusSeconds(120));
        }
    }

    private static final class Attempt {
        private final UUID operation;
        private final String context;
        private final Pair pair;
        private final JdbcIdentityRegistry registry;
        private final JdbcStepUpLab writer;
        private final Policy policy;
        private final CurrentPolicy pins;
        private final Browser browser;
        private final Clock clock;
        private final long tick = System.nanoTime();
        private final Instant start;
        private Instant last;

        Attempt(UUID operation, String context, Pair pair, JdbcIdentityRegistry registry, JdbcStepUpLab writer,
                Policy policy, CurrentPolicy pins, Browser browser, Clock clock) {
            this.operation = operation;
            this.context = context;
            this.pair = pair;
            this.registry = registry;
            this.writer = writer;
            this.policy = policy;
            this.pins = pins;
            this.browser = browser;
            this.clock = clock;
            start = clock.instant();
            last = start;
        }

        Instant now(Instant deadline) {
            Instant wall = clock.instant();
            long elapsed = System.nanoTime() - tick;
            require(!Thread.currentThread().isInterrupted() && !wall.isBefore(last)
                    && !wall.isBefore(policy.validFrom()) && wall.isBefore(policy.validUntil())
                    && elapsed >= 0 && elapsed < 120_000_000_000L && wall.isBefore(start.plusSeconds(120))
                    && wall.isBefore(deadline) && start.plusNanos(elapsed).isBefore(deadline));
            last = wall;
            return wall;
        }

        void refresh() throws Exception {
            now(policy.validUntil());
            require(pair.equals(registry.readPair(pair.owner().reference().bindingId(),
                    pair.approver().reference().bindingId()).orElseThrow()) && policy.equals(pins.read()));
            now(policy.validUntil());
        }

        Recorded challenge(boolean owner) throws Exception {
            var actor = owner ? pair.owner() : pair.approver();
            var subject = UUID.fromString(actor.reference().subject());
            String role = owner ? "OWNER" : "APPROVER";
            UUID id = UUID.randomUUID();
            String nonce = LabBrowserOidc.random();
            String digest = StepUpOidc.digest(nonce);
            if (!owner) refresh();
            var before = now(policy.validUntil());
            var started = writer.start(id, operation, context, pair, role, digest);
            var challengeEnd = started.plusSeconds(120);
            require(!started.isBefore(before) && !now(challengeEnd).isBefore(started));
            System.out.println("Message step-up: " + role + " — use the corresponding lab account.");
            var token = browser.authenticate(subject, nonce, started, clock);
            refresh();
            var checked = now(challengeEnd);
            var event = checkedEvent(id, actor, digest, started, checked, token, policy);
            writer.record(id, token);
            require(now(challengeEnd).isBefore(token.expiresAt()));
            return new Recorded(event, challengeEnd, token.expiresAt());
        }
    }

    // StepUpOidc verifies issuer, client, ACR=2, nonce and RS256 signature.
    // Bind that response to this actor, challenge and independently pinned key.
    static Event checkedEvent(UUID id, Active actor, String nonceDigest, Instant started, Instant checked,
                              StepUpOidc.Verified token, Policy policy) {
        UUID subject = UUID.fromString(actor.reference().subject());
        require(StepUpOidc.ISSUER.equals(policy.issuer()) && StepUpOidc.CLIENT.equals(policy.audience())
                && token.subject().equals(subject) && nonceDigest.equals(token.nonceDigest())
                && token.keySha256().equals(policy.oidcKeyDigest())
                && METHODS.equals(token.authenticationMethods())
                && !checked.isBefore(started) && checked.isBefore(started.plusSeconds(120))
                && !token.authenticatedAt().isBefore(started.truncatedTo(ChronoUnit.SECONDS))
                && !token.authenticatedAt().isBefore(policy.validFrom())
                && !token.issuedAt().isAfter(checked) && checked.isBefore(token.expiresAt())
                && checked.isBefore(policy.validUntil()));
        return new Event(id, subject, actor.reference().bindingId(), token.nonceDigest(),
                token.tokenDigest(), token.authenticatedAt());
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("Message step-up denied");
    }
}
