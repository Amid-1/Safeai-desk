package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.AuthorityObservation;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Candidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.IssuedCandidate;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Journal;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Reservation;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.TrustView;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Result;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Assurance;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Authority;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Identity;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Query;
import ru.safeai.gateway.erasure.ChatExecutionSourceEvidence.Response;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.Snapshot;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatExecutionPermitIssuerTest {
    private static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    private static final String EMPTY = "00".repeat(64);
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void currentSourcesAndCommittedReservationAllowOnlyCandidate() throws Exception {
        var f = new Fixture();
        f.clock.now = NOW.plusSeconds(2);
        var result = f.issue().orElseThrow();
        assertEquals(1, f.journal.commits.get());
        assertEquals(1, f.signs.get());
        assertEquals(11, result.reservation().references().size());
        assertEquals(4, result.proofs().size());
        assertEquals(NOW.plusSeconds(2), result.proofs().getLast().issuedAt());
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.store.verify(f.view.snapshot(), f.view.pin(),
            result.envelope(), result.proofs(), result.envelope().binding()));
    }

    @Test
    void missingOrForgedPreProofDeniesBeforeSourceAndSigner() throws Exception {
        var f = new Fixture();
        assertTrue(f.service().issue(f.candidate, List.of()).isEmpty());
        var proofs = new ArrayList<>(f.proofs());
        var p = proofs.getFirst();
        proofs.set(0, new Proof(p.purpose(), p.keyId(), p.nonce(), p.issuedAt(), p.expiresAt(), EMPTY));
        assertTrue(f.service().issue(f.candidate, proofs).isEmpty());
        assertEquals(0, f.fetches.get());
        f.noSign();
    }

    @Test
    void wrongPinDeniesBeforeSource() throws Exception {
        var f = new Fixture();
        f.view = new TrustView(f.view.snapshot(), new ExternalPin(f.view.pin().deploymentId(), 2,
            f.view.pin().snapshotSha256()));
        assertTrue(f.issue().isEmpty());
        assertEquals(0, f.fetches.get());
        f.noSign();
    }

    @Test
    void unavailableSourceAndBadSourceSignatureDeny() throws Exception {
        var f = new Fixture();
        f.source = q -> null;
        assertTrue(f.issue().isEmpty());
        f.source = q -> {
            var r = f.response(q);
            var a = r.authority();
            return new Response(r.identity(), new Authority(a.grantId(), a.grantRevision(), a.observedAt(),
                a.grantExpiresAt(), a.keyId(), EMPTY));
        };
        assertTrue(f.issue().isEmpty());
        f.noSign();
    }

    @Test
    void sourceTimeoutDeniesBeforeReservation() throws Exception {
        var f = new Fixture();
        f.source = q -> {
            var response = f.response(q);
            f.clock.now = q.expiresAt();
            return response;
        };
        assertTrue(f.issue().isEmpty());
        f.noSign();
    }

    @Test
    void grantSubstitutionOrRevocationDenies() throws Exception {
        var f = new Fixture();
        f.authority = (r, o, a) -> Optional.empty();
        assertTrue(f.issue().isEmpty());
        f.authority = (r, o, a) -> Optional.of(f.observed(UUID.randomUUID(), 1, 7));
        assertTrue(f.issue().isEmpty());
        f.authority = (r, o, a) -> Optional.of(f.observed(f.grant, 2, 7));
        assertTrue(f.issue().isEmpty());
        f.authority = (r, o, a) -> Optional.of(f.observed(f.grant, 1, 8));
        assertTrue(f.issue().isEmpty());
        f.noSign();
    }

    @Test
    void changedInventoryDenies() throws Exception {
        var f = new Fixture();
        f.changed = true;
        assertTrue(f.issue().isEmpty());
        f.noSign();
    }

    @Test
    void rejectedOrUnavailableJournalNeverSigns() throws Exception {
        var f = new Fixture();
        f.reserve = r -> false;
        assertTrue(f.issue().isEmpty());
        f.reserve = r -> { throw new SQLException("unavailable"); };
        assertTrue(f.issue().isEmpty());
        f.noSign();
    }

    @Test
    void ambiguousCommitBurnsReservationAndNeverSigns() throws Exception {
        var f = new Fixture();
        f.reserve = r -> {
            f.journal.reserve(r);
            throw new SQLException("response lost");
        };
        assertTrue(f.issue().isEmpty());
        assertEquals(1, f.journal.commits.get());
        f.reserve = f.journal;
        assertTrue(f.issue().isEmpty());
        assertEquals(0, f.signs.get());
    }

    @Test
    void revokedAfterReservationDeniesWithoutSigning() throws Exception {
        var f = new Fixture();
        f.reserve = r -> {
            boolean ok = f.journal.reserve(r);
            f.authority = (x, y, z) -> Optional.empty();
            return ok;
        };
        assertTrue(f.issue().isEmpty());
        assertEquals(1, f.journal.commits.get());
        assertEquals(0, f.signs.get());
    }

    @Test
    void revokedDuringSigningDoesNotReleaseCandidate() throws Exception {
        var f = new Fixture();
        f.afterSign = () -> f.authority = (x, y, z) -> Optional.empty();
        assertTrue(f.issue().isEmpty());
        assertEquals(1, f.journal.commits.get());
        assertEquals(1, f.signs.get());
    }

    @Test
    void trustRotationDuringSigningDoesNotReleaseCandidate() throws Exception {
        var f = new Fixture();
        f.afterSign = () -> f.view = null;
        assertTrue(f.issue().isEmpty());
        assertEquals(1, f.journal.commits.get());
    }

    @Test
    void inventoryDriftDuringSigningDoesNotReleaseCandidate() throws Exception {
        var f = new Fixture();
        f.afterSign = () -> f.changed = true;
        assertTrue(f.issue().isEmpty());
        assertEquals(1, f.journal.commits.get());
    }

    @Test
    void invalidOrWrongPurposeSignatureBurnsReservation() throws Exception {
        var f = new Fixture();
        f.signingPurpose = Purpose.IDENTITY;
        assertTrue(f.issue().isEmpty());
        f.signingPurpose = Purpose.PERMIT;
        assertTrue(f.issue().isEmpty());
        assertEquals(1, f.signs.get());
        assertEquals(1, f.journal.commits.get());
        var other = new Fixture();
        other.signerFailure = true;
        assertTrue(other.issue().isEmpty());
        other.signerFailure = false;
        assertTrue(other.issue().isEmpty());
        assertEquals(1, other.signs.get());
    }

    @Test
    void lateSignatureAndClockRollbackDeny() throws Exception {
        var f = new Fixture();
        f.afterSign = () -> f.clock.now = NOW.plusSeconds(15);
        assertTrue(f.issue().isEmpty());
        var other = new Fixture();
        other.clock.now = NOW.plusSeconds(1);
        other.afterSign = () -> other.clock.now = NOW;
        assertTrue(other.issue().isEmpty());
    }

    @Test
    void sameCandidateOrAuthenticationEventsCannotBeIssuedTwice() throws Exception {
        var f = new Fixture();
        assertTrue(f.issue().isPresent());
        assertTrue(f.issue().isEmpty());
        f.candidate = f.prepare();
        assertTrue(f.issue().isEmpty());
        assertEquals(1, f.signs.get());
    }

    @Test
    void crossPurposeReferenceCollisionDeniesBeforeReservation() throws Exception {
        var f = new Fixture();
        f.ownerEvent = f.candidate.envelope().binding().manifestRef();
        assertTrue(f.issue().isEmpty());
        f.noSign();
    }

    @Test
    void concurrentAttemptsWithSharedJournalHaveOneWinner() throws Exception {
        var f = new Fixture();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(f::issue);
            var second = pool.submit(f::issue);
            assertEquals(1L, Stream.of(first.get(), second.get()).filter(Optional::isPresent).count());
        }
        assertEquals(1, f.signs.get());
        assertEquals(1, f.journal.commits.get());
    }

    @Test
    void expiredOrRevokedPermitAnchorDeniesWithoutReservation() throws Exception {
        var f = new Fixture(true);
        assertTrue(f.issue().isEmpty());
        f.noSign();
    }

    @Test
    void confirmedCandidateRequiresAllCheckpointsAndAConfirmedOutcome() throws Exception {
        var f = new Fixture();
        var l = new Confirmed();
        var candidate = confirmed(f, l).orElseThrow();
        assertEquals(NOW.plusSeconds(10), candidate.reservation().deadline());
        assertEquals(List.of("RESERVATION", "begin", "PRE_SIGN", "POST_SIGN", "verified", "OUTCOME_CONFIRMATION"),
            l.order);
        assertEquals(1, f.signs.get());
        assertEquals(1, f.journal.commits.get());
        assertEquals(Result.DENIED, f.store.verify(f.view.snapshot(), f.view.pin(),
            candidate.envelope(), candidate.proofs(), candidate.envelope().binding()));
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.store.verify(f.view.snapshot(), f.view.pin(),
            candidate.envelope(), candidate.proofs(), candidate.envelope().binding(),
            ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND));
        assertTrue(confirmed(f, new Confirmed()).isEmpty());
        assertEquals(1, f.signs.get());
    }

    @Test
    void confirmedIssuerAuthenticatesOnlyV2ProofsAndRejectsLegacyReplay() throws Exception {
        var f = new Fixture();
        assertTrue(f.service().issueConfirmed(f.candidate, f.proofs(), NOW.plusSeconds(10), new Confirmed()).isEmpty());
        assertTrue(f.service().issue(f.candidate, f.confirmedProofs()).isEmpty());
        assertEquals(0, f.fetches.get());
        f.noSign();
    }

    @Test
    void confirmedIssuerRefusesMissingLifecycleOrExpiredCeiling() throws Exception {
        var f = new Fixture();
        assertTrue(f.service().issueConfirmed(f.candidate, f.confirmedProofs(), NOW.plusSeconds(10), null).isEmpty());
        assertTrue(f.service().issueConfirmed(f.candidate, f.confirmedProofs(), null, new Confirmed()).isEmpty());
        assertTrue(f.service().issueConfirmed(f.candidate, f.confirmedProofs(), NOW, new Confirmed()).isEmpty());
        assertEquals(0, f.fetches.get());
        f.noSign();
    }

    @Test
    void confirmedIssuerNeverSignsWhenReservationOrStartIsUncertain() throws Exception {
        var denied = new Fixture();
        var l = new Confirmed();
        l.denied = ChatExecutionPermitIssuer.Checkpoint.RESERVATION;
        assertTrue(confirmed(denied, l).isEmpty());
        denied.noSign();
        var ambiguous = new Fixture();
        l = new Confirmed();
        l.loseStart = true;
        assertTrue(confirmed(ambiguous, l).isEmpty());
        assertEquals(List.of("RESERVATION", "begin"), l.order);
        assertEquals(0, ambiguous.signs.get());
    }

    @Test
    void confirmedIssuerRechecksAuthorityAfterStart() throws Exception {
        var f = new Fixture();
        var l = new Confirmed();
        l.afterBegin = () -> f.authority = (a,b,c) -> Optional.empty();
        assertTrue(confirmed(f, l).isEmpty());
        assertEquals("unknown", l.order.getLast());
        assertEquals(0, f.signs.get());
    }

    @Test
    void confirmedIssuerDoesNotRetryUncertainSignatureOrTerminalWrite() throws Exception {
        var f = new Fixture();
        var l = new Confirmed();
        f.signerFailure = true;
        assertTrue(confirmed(f, l).isEmpty());
        assertEquals("unknown", l.order.getLast());
        var other = new Fixture();
        l = new Confirmed();
        l.loseEnd = true;
        assertTrue(confirmed(other, l).isEmpty());
        assertEquals("verified", l.order.getLast());
        assertTrue(confirmed(other, new Confirmed()).isEmpty());
        assertEquals(1, other.signs.get());
    }

    @Test
    void confirmedIssuerRejectsDriftAfterSigningAndAfterTerminalConfirmation() throws Exception {
        var f = new Fixture();
        var l = new Confirmed();
        f.afterSign = () -> f.changed = true;
        assertTrue(confirmed(f, l).isEmpty());
        assertEquals("denied", l.order.getLast());
        var other = new Fixture();
        l = new Confirmed();
        l.afterVerified = () -> other.view = null;
        assertTrue(confirmed(other, l).isEmpty());
        assertEquals("OUTCOME_CONFIRMATION", l.order.getLast());
    }

    @Test
    void confirmedIssuerPreservesDeadlineAndInterruption() throws Exception {
        var f = new Fixture();
        var l = new Confirmed();
        l.afterVerified = () -> f.clock.now = NOW.plusSeconds(10);
        assertTrue(confirmed(f, l).isEmpty());
        assertEquals("verified", l.order.getLast());
        var other = new Fixture();
        l = new Confirmed();
        l.afterVerified = () -> other.clock.now = NOW.minusNanos(1);
        assertTrue(confirmed(other, l).isEmpty());
        var interrupted = new Fixture();
        Thread.currentThread().interrupt();
        try {
            assertTrue(confirmed(interrupted, new Confirmed()).isEmpty());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        interrupted.noSign();
    }

    private static Optional<IssuedCandidate> confirmed(Fixture f, Confirmed l) {
        return f.service().issueConfirmed(f.candidate, f.confirmedProofs(), NOW.plusSeconds(10), l);
    }

    private static final class Confirmed implements ChatExecutionPermitIssuer.ConfirmedLifecycle {
        private final List<String> order = new ArrayList<>();
        private Runnable afterBegin = () -> { };
        private Runnable afterVerified = () -> { };
        private ChatExecutionPermitIssuer.Checkpoint denied;
        private boolean loseStart, loseEnd;

        @Override public boolean check(ChatExecutionPermitIssuer.Checkpoint phase,
                                       ChatExecutionPermitIssuer.SigningContext context) {
            order.add(phase.name());
            return phase != denied;
        }

        @Override public void begin(ChatExecutionPermitIssuer.SigningContext context) throws SQLException {
            order.add("begin");
            afterBegin.run();
            if (loseStart) throw new SQLException("lost acknowledgement");
        }

        @Override public void verified(ChatExecutionPermitIssuer.SigningContext context, IssuedCandidate candidate)
            throws SQLException {
            order.add("verified");
            afterVerified.run();
            if (loseEnd) throw new SQLException("lost acknowledgement");
        }

        @Override public void rejected(ChatExecutionPermitIssuer.SigningContext context, boolean responseObserved) {
            order.add(responseObserved ? "denied" : "unknown");
        }
    }

    private static final class MutableClock extends Clock {
        volatile Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    /** Test double only. The production journal must enforce equivalent durable uniqueness. */
    private static final class TestJournal implements Journal {
        final Set<UUID> ids = new HashSet<>();
        final AtomicInteger commits = new AtomicInteger();
        @Override public synchronized boolean reserve(Reservation reservation) {
            if (reservation.references().stream().anyMatch(ids::contains)) return false;
            ids.addAll(reservation.references());
            commits.incrementAndGet();
            return true;
        }
    }

    private static final class Fixture {
        final UUID deployment = UUID.randomUUID(), org = UUID.randomUUID(), owner = UUID.randomUUID(),
            chat = UUID.randomUUID(), request = UUID.randomUUID(), reviewer = UUID.randomUUID(),
            approver = UUID.randomUUID(), message = UUID.randomUUID(), grant = UUID.randomUUID();
        UUID ownerEvent = UUID.randomUUID();
        final UUID approverEvent = UUID.randomUUID();
        final MutableClock clock = new MutableClock();
        final EnumMap<Purpose, KeyPair> keys = new EnumMap<>(Purpose.class);
        final ChatExecutionTrustStore store;
        final TestJournal journal = new TestJournal();
        final AtomicInteger signs = new AtomicInteger(), fetches = new AtomicInteger();
        TrustView view;
        Candidate candidate;
        boolean changed, signerFailure;
        Purpose signingPurpose = Purpose.PERMIT;
        Journal reserve = journal;
        Runnable afterSign = () -> { };
        ChatExecutionSourceEvidence.Source source = this::response;
        ChatExecutionAuthorityAttestor.Lookup authority = (r, o, a) -> Optional.of(observed(grant, 1, 7));

        Fixture() throws Exception { this(false); }
        Fixture(boolean revokedPermit) throws Exception {
            var generator = KeyPairGenerator.getInstance("Ed25519");
            var root = generator.generateKeyPair();
            var entries = new ArrayList<KeyEntry>();
            for (Purpose purpose : Purpose.values()) {
                var key = generator.generateKeyPair();
                keys.put(purpose, key);
                entries.add(new KeyEntry(purpose, purpose.name(), HEX.formatHex(key.getPublic().getEncoded()),
                    NOW.minusSeconds(60), NOW.plusSeconds(600), revokedPermit && purpose == Purpose.PERMIT));
            }
            var snapshot = new Snapshot(deployment, 1, NOW.minusSeconds(60), NOW.plusSeconds(600), entries);
            view = new TrustView(new SignedSnapshot(snapshot, sign(root, ChatExecutionTrustStore.canonicalBytes(snapshot))),
                new ExternalPin(deployment, 1, ChatExecutionTrustStore.snapshotDigest(snapshot)));
            store = new ChatExecutionTrustStore(deployment, HEX.formatHex(root.getPublic().getEncoded()),
                HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(root.getPublic().getEncoded())), clock);
            candidate = prepare();
        }
        Candidate prepare() {
            return new ChatExecutionIndependentEvidence(clock, store).prepare(observation(),
                new AuthorityObservation(org, approver, 4, 5, 7, 8, true)).orElseThrow();
        }
        ChatExecutionInventoryReader.Observation observation() {
            var scope = new ChatExecutionFrozenManifest.Scope(UUID.randomUUID(), request, org, owner, chat,
                1, 1, "a".repeat(64));
            var binding = new ChatExecutionAssessment.Binding(request, org, owner, chat, 1, 1, 1, 1,
                reviewer, 2, 3, 5, 6, "a".repeat(64));
            return new ChatExecutionInventoryReader.Observation(binding,
                new ChatExecutionFrozenManifest(scope, changed ? List.of() : List.of(message), List.of()));
        }
        ChatExecutionAuthorityReader.Observation observed(UUID grantId, long revision, long epoch) {
            var b = candidate.envelope().binding();
            return new ChatExecutionAuthorityReader.Observation(request, org, approver, grantId, revision,
                NOW.plusSeconds(600), clock.instant(), owner, reviewer, chat, b.caseVersion(), b.resourceVersion(),
                b.reviewVersion(), candidate.holdRevision(), b.ownerTokenVersion(), b.reviewerTokenVersion(),
                b.approverTokenVersion(), b.organizationAuthVersion(), b.policyVersion(), epoch, b.allHoldsEpoch(),
                b.intakeDigest());
        }
        List<Proof> proofs() {
            return proofs(ChatExecutionPermitVerifier.Profile.HISTORICAL, candidate.envelope().issuedAt());
        }
        List<Proof> confirmedProofs() {
            return proofs(ChatExecutionPermitVerifier.Profile.CHALLENGE_BOUND, clock.instant());
        }
        List<Proof> proofs(ChatExecutionPermitVerifier.Profile profile, Instant issuedAt) {
            var result = new ArrayList<Proof>();
            var e = candidate.envelope();
            for (Purpose p : Purpose.values()) {
                if (p == Purpose.PERMIT) continue;
                UUID nonce = UUID.randomUUID();
                result.add(new Proof(p, p.name(), nonce, issuedAt, e.expiresAt(), sign(keys.get(p),
                    ChatExecutionPermitVerifier.signingBytes(e, p, p.name(), nonce, issuedAt, e.expiresAt(), profile))));
            }
            return result;
        }
        Response response(Query q) {
            var at = clock.instant();
            var auth = q.candidate().envelope().issuedAt();
            var i = new Identity(ownerEvent, auth, approverEvent, auth, Assurance.PHISHING_RESISTANT_MFA,
                at, Purpose.IDENTITY.name(), EMPTY);
            i = new Identity(i.ownerEvent(), i.ownerAuthenticatedAt(), i.approverEvent(), i.approverAuthenticatedAt(),
                i.assurance(), i.signedAt(), i.keyId(), sign(keys.get(Purpose.IDENTITY), ChatExecutionSourceEvidence.identityBytes(q, i)));
            var a = new Authority(grant, 1, at, NOW.plusSeconds(600), Purpose.INDEPENDENT_DECISION.name(), EMPTY);
            a = new Authority(a.grantId(), a.grantRevision(), a.observedAt(), a.grantExpiresAt(), a.keyId(),
                sign(keys.get(Purpose.INDEPENDENT_DECISION), ChatExecutionSourceEvidence.authorityBytes(q, i, a)));
            return new Response(i, a);
        }
        ChatExecutionPermitIssuer service() {
            return new ChatExecutionPermitIssuer(clock, store, () -> view, q -> {
                fetches.incrementAndGet(); return source.fetch(q);
            }, (r, o, a) -> authority.observe(r, o, a), this::observation, r -> reserve.reserve(r), req -> {
                assertTrue(journal.commits.get() > 0);
                signs.incrementAndGet();
                if (signerFailure) throw new IllegalStateException("offline");
                String result = sign(keys.get(signingPurpose), req.bytes());
                afterSign.run();
                return result;
            });
        }
        Optional<IssuedCandidate> issue() { return service().issue(candidate, proofs()); }
        void noSign() { assertEquals(0, signs.get()); assertEquals(0, journal.commits.get()); }
    }

    private static String sign(KeyPair key, byte[] bytes) {
        try {
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(key.getPrivate());
            signer.update(bytes);
            return HEX.formatHex(signer.sign());
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
