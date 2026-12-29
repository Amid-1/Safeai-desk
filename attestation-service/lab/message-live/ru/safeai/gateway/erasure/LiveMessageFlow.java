package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LiveMessageIdentity;
import ru.safeai.attestation.LiveMessageIssuer;
import ru.safeai.attestation.LiveMessageTransit;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** Test-only. All database handles are created by the existing isolated three-cluster trial. */
public final class LiveMessageFlow {
    private LiveMessageFlow() { }

    @FunctionalInterface
    public interface Authentication {
        LiveMessageIdentity.Session authenticate(Binding binding, UUID permit, UUID owner, UUID approver,
                                                DataSource registry, DataSource events, DataSource receipts,
                                                MessageIdentityAuthority.CurrentPolicy pins,
                                                LiveMessageIdentity.Attestor attestor, Clock clock) throws Exception;
    }

    @FunctionalInterface
    public interface Monitor {
        MessageIdentityAuthority.Policy current(UUID deployment, Instant from, Instant until) throws Exception;
    }

    public static void run(UUID owner, UUID approver, String permitSpki, LiveMessageTransit transit,
                           Authentication authentication, Monitor monitor) throws Exception {
        if (owner.equals(approver) || owner.equals(new UUID(0, 0)) || approver.equals(new UUID(0, 0))) {
            throw new IllegalArgumentException("Expected two disposable accounts");
        }
        MessageReviewReaderIT.scenario((pg, root, migrator, decisionReader, resourceReader, initial, target) ->
            MessageWorkerJdbcChecks.trial(pg, root, migrator, decisionReader, resourceReader, initial, target,
                    (directory, service, issuer, reviews, resources, decision, resource) -> {
                var clock = Clock.tick(Clock.systemUTC(), Duration.ofNanos(1000));
                var binding = decision.binding();
                var permit = decision.permitId();
                check(binding.scope() == Scope.MESSAGE_CONTENT
                        && binding.manifestDigest().equals(MessageExecutionWorker.manifest(resource)));
                var actors = service.enroll(binding, owner, approver);
                Instant from = clock.instant().minusSeconds(1);
                MessageIdentityAuthority.CurrentPolicy pins =
                        () -> monitor.current(binding.deploymentId(), from, from.plusSeconds(240));
                var mfa = authentication.authenticate(binding, permit, actors.owner(), actors.approver(),
                        actors.registry(), actors.events(), actors.receipts(), pins, transit::attest, clock);
                check(mfa.expiresAt().equals(mfa.issuedAt().plusSeconds(14)));
                System.out.println("R3B-MFA-COMMITTED");
                var external = new MessageTrustChecks.ExternalPermit(LiveMessageIssuer.KEY, permitSpki,
                        (e, evidence, plan, snapshot, pin) -> {
                    check(e.issuedAt().equals(mfa.issuedAt()) && e.expiresAt().equals(mfa.expiresAt()));
                    var fresh = reviews.observe(binding.operationId()).orElseThrow();
                    var actual = resources.observe(resource.selector()).orElseThrow().resource();
                    check(fresh.binding().equals(binding) && fresh.permitId().equals(permit)
                            && fresh.matches(actual, clock.instant()) && actual.equals(resource)
                            && !mfa.issuedAt().isBefore(fresh.approvedAt()) && !mfa.expiresAt().isAfter(fresh.expiresAt()));
                    var source = observationCommitment(fresh.permitId(), fresh.binding(), snapshot, pin, mfa.expiresAt());
                    issuer.publish(e, source);
                    var roles = issuer.accounts();
                    var proof = LiveMessageIssuer.issue(clock, transit, roles.source(), roles.reserver(),
                            roles.writer(), roles.verifier(), roles.journal(), mfa.identity(), reviews,
                            resources, decision, resource, e, evidence, plan, snapshot, pin);
                    System.out.println("R3B-PERMIT-CONFIRMED");
                    return proof;
                });
                var fixture = new MessageTrustChecks.Fixture(directory, binding, permit, mfa.issuedAt(),
                        clock, null, external);
                check(fixture.externalPermit() && !fixture.signing.containsKey(Purpose.PERMIT));
                return new MessageWorkerJdbcChecks.Issued(mfa.identity(), fixture);
            }));
    }

    private static void check(boolean ok) {
        if (!ok) throw new IllegalStateException("Live operation denied");
    }
}
