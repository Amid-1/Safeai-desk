package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Independent metadata assessment. Never identity proof, signature, permit or execution authority. */
public final class IdentityBindingService {
    public static final String LAB_ISSUER = "http://localhost:18881/realms/safeai-erasure-lab";
    private static final UUID NIL = new UUID(0, 0);
    private static final Duration MAX_CHECK = Duration.ofSeconds(15);

    public record Reference(UUID bindingId, String issuer, String subject, long enrolledEpoch) {
        public Reference {
            requireId(bindingId);
            if (!LAB_ISSUER.equals(issuer) || subject == null || !UUID.fromString(subject).toString().equals(subject)
                || NIL.toString().equals(subject) || enrolledEpoch <= 0) {
                throw new IllegalArgumentException("Invalid lab identity reference");
            }
        }
    }

    public record Active(Reference reference, UUID organizationId, UUID userId) {
        public Active {
            Objects.requireNonNull(reference);
            requireId(organizationId);
            requireId(userId);
        }
    }

    public record Pair(Active owner, Active approver, long registryEpoch) {
        public Pair {
            Objects.requireNonNull(owner);
            Objects.requireNonNull(approver);
            if (owner.reference().bindingId().equals(approver.reference().bindingId())
                || owner.reference().subject().equals(approver.reference().subject())
                || owner.userId().equals(approver.userId())
                || registryEpoch < Math.max(owner.reference().enrolledEpoch(), approver.reference().enrolledEpoch())) {
                throw new IllegalArgumentException("Invalid registry observation");
            }
        }
    }

    @FunctionalInterface
    public interface Registry {
        Optional<Pair> readPair(UUID ownerBinding, UUID approverBinding) throws SQLException;
    }

    @FunctionalInterface
    public interface Authority {
        Optional<ChatExecutionAuthorityReader.Observation> observe(UUID request, UUID org, UUID approver)
            throws SQLException;
    }

    public enum Result { METADATA_MATCH_ONLY, DENIED }

    private final Registry registry;
    private final Authority authority;
    private final Clock clock;

    public IdentityBindingService(Registry registry, Authority authority, Clock clock) {
        this.registry = Objects.requireNonNull(registry);
        this.authority = Objects.requireNonNull(authority);
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * References are unverified inputs at this stage. A caller can manufacture them.
     * No credential or challenge is accepted here, and a match cannot authorize anything.
     * Both reads use fresh transactions; cross-database atomicity is deliberately not claimed.
     */
    public Result assess(Binding expected, long holdRevision, Reference owner, Reference approver) {
        if (expected == null || owner == null || approver == null || holdRevision < 0
            || owner.bindingId().equals(approver.bindingId()) || owner.subject().equals(approver.subject())) {
            return Result.DENIED;
        }
        try {
            Instant start = clock.instant();
            var first = registry.readPair(owner.bindingId(), approver.bindingId());
            if (first.isEmpty() || !matches(first.get(), expected, owner, approver)) return Result.DENIED;
            var observed = authority.observe(expected.requestId(), expected.organizationId(),
                expected.executionApproverId());
            Instant checked = clock.instant();
            if (outsideWindow(start, checked) || observed.isEmpty()
                || !observed.get().matches(expected, holdRevision, checked)) return Result.DENIED;
            // Detect revocation/rebinding or any other registry revision during authority lookup.
            var second = registry.readPair(owner.bindingId(), approver.bindingId());
            Instant end = clock.instant();
            if (outsideWindow(start, end) || end.isBefore(checked) || !first.equals(second)
                || !observed.get().matches(expected, holdRevision, end)) return Result.DENIED;
            return Result.METADATA_MATCH_ONLY;
        } catch (SQLException | RuntimeException failure) {
            // No exception detail or user/DB secrets exposed to callers.
            return Result.DENIED;
        }
    }

    private static boolean matches(Pair pair, Binding b, Reference owner, Reference approver) {
        return pair.owner().reference().equals(owner) && pair.approver().reference().equals(approver)
            && pair.owner().organizationId().equals(b.organizationId())
            && pair.approver().organizationId().equals(b.organizationId())
            && pair.owner().userId().equals(b.ownerId())
            && pair.approver().userId().equals(b.executionApproverId());
    }

    private static boolean outsideWindow(Instant start, Instant now) {
        return now.isBefore(start) || !now.isBefore(start.plus(MAX_CHECK));
    }

    private static void requireId(UUID id) {
        if (id == null || NIL.equals(id)) throw new IllegalArgumentException("Invalid UUID");
    }
}
