package ru.safeai.attestation;

import ru.safeai.gateway.erasure.MessageIdentityAuthority;
import ru.safeai.gateway.erasure.MessageReviewReader;
import ru.safeai.gateway.erasure.MessageExecutionResourceReader;
import javax.sql.DataSource;
import java.time.Clock;
import java.util.List;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** A narrow lab adapter. The issuer has no publication or worker credential. */
public final class LiveMessageIssuer {
    public static final String KEY = LabMessagePermitTransit.KEY;

    private LiveMessageIssuer() { }

    public static Proof issue(Clock clock, LiveMessageTransit transit,
                              DataSource source, DataSource reserver, DataSource writer,
                              DataSource verifier, DataSource journal,
                              MessageIdentityAuthority identity, MessageReviewReader reviews,
                              MessageExecutionResourceReader resources, MessageReviewReader.Observation decision,
                              MessageExecutionResourceReader.Resource initial,
                              Envelope envelope, List<Proof> evidence, PermitPlan plan, Snapshot trust, ExternalPin pin)
            throws Exception {
        var binding = decision.binding();
        var permit = decision.permitId();
        if (!binding.equals(envelope.binding()) || !permit.equals(envelope.permitId())
                || binding.scope() != Scope.MESSAGE_CONTENT || initial.dependencies().requiresDependencyReview()
                || !KEY.equals(plan.keyId())) throw new IllegalStateException("Unsupported live candidate");
        var independent = LabMessagePermitPostgres.source(source, operation -> {
            if (!binding.operationId().equals(operation)) throw new IllegalStateException("Operation mismatch");
            var fresh = reviews.observe(operation).orElseThrow();
            var observed = resources.observe(initial.selector()).orElseThrow();
            if (!binding.equals(fresh.binding()) || !permit.equals(fresh.permitId())
                    || !decision.approvedAt().equals(fresh.approvedAt())
                    || !decision.expiresAt().equals(fresh.expiresAt())
                    || envelope.issuedAt().isBefore(fresh.approvedAt())
                    || envelope.expiresAt().isAfter(fresh.expiresAt())
                    || !initial.equals(observed.resource())
                    || !identity.current(binding, permit, envelope.issuedAt(), envelope.expiresAt(), clock.instant())) {
                throw new IllegalStateException("Issuance source changed");
            }
            var now = clock.instant();
            if (!fresh.matches(observed.resource(), now) || now.isBefore(observed.observedAt().minusSeconds(1))
                    || !now.isBefore(observed.observedAt().plusSeconds(5))) {
                throw new IllegalStateException("Stale issuance source");
            }
            return new LabMessagePermitIssuer.Observation(fresh.permitId(), fresh.binding(), trust, pin,
                    envelope.expiresAt());
        });
        var durable = new LabMessagePermitPostgres(reserver, writer, verifier, journal);
        var issuer = new LabMessagePermitIssuer(clock, independent, durable, transit.permitSigner());
        var result = issuer.issue(envelope, plan, evidence).orElseThrow();
        if (!envelope.equals(result.envelope()) || result.proofs().size() != 4
                || !evidence.equals(result.proofs().subList(0, 3))
                || !result.commitment().equals(permitCommitment(envelope, result.proofs()))) {
            throw new IllegalStateException("Final proof changed");
        }
        return result.proofs().getLast();
    }
}
