// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/ChatExecutionSourceEvidenceTest.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.AuthorityObservation;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Candidate;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Outcome;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChatExecutionSourceEvidenceTest {
    private static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    private static final String EMPTY_SIGNATURE = "00".repeat(64);
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void currentIndependentSourceEvidenceIsNotExecutionPermission() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.PRE_ISSUER_EVIDENCE_ONLY, f.verify(f::response));
    }

    @Test
    void unavailableSourceAndMissingResponseDeny() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.verify(q -> null));
        assertEquals(Outcome.DENIED, f.verify(q -> { throw new IllegalStateException("offline"); }));
    }

    @Test
    void signedResponseCannotBeReplayedAcrossFreshQueries() throws Exception {
        var f = new Fixture();
        var old = new Response[1];
        assertEquals(Outcome.PRE_ISSUER_EVIDENCE_ONLY, f.verify(q -> old[0] = f.response(q)));
        assertEquals(Outcome.DENIED, f.verify(q -> old[0]));
    }

    @Test
    void invalidIdentityAndAuthoritySignaturesDeny() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var r = f.response(q);
            var i = r.identity();
            return new Response(new Identity(i.ownerEvent(), i.ownerAuthenticatedAt(), i.approverEvent(),
                i.approverAuthenticatedAt(), i.assurance(), i.signedAt(), i.keyId(), EMPTY_SIGNATURE), r.authority());
        }));
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var r = f.response(q);
            var a = r.authority();
            return new Response(r.identity(), new Authority(a.grantId(), a.grantRevision(), a.observedAt(), a.grantExpiresAt(),
                a.keyId(), EMPTY_SIGNATURE));
        }));
    }

    @Test
    void signedStaleStepUpOrSharedAuthenticationEventDenies() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.verify(q -> f.response(q, NOW.minusSeconds(1),
            UUID.randomUUID(), UUID.randomUUID(), Purpose.IDENTITY, Purpose.INDEPENDENT_DECISION)));
        UUID event = UUID.randomUUID();
        assertEquals(Outcome.DENIED, f.verify(q -> f.response(q, NOW, event, event,
            Purpose.IDENTITY, Purpose.INDEPENDENT_DECISION)));
    }

    @Test
    void wrongSigningPurposeDeniesEvenValidSignature() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.verify(q -> f.response(q, NOW, UUID.randomUUID(), UUID.randomUUID(),
            Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION)));
        assertEquals(Outcome.DENIED, f.verify(q -> f.response(q, NOW, UUID.randomUUID(), UUID.randomUUID(),
            Purpose.IDENTITY, Purpose.PERMIT)));
    }

    @Test
    void queryExpiryDuringSourceOrInventoryDenies() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var r = f.response(q);
            f.clock.now = q.expiresAt();
            return r;
        }));
        var other = new Fixture();
        assertEquals(Outcome.DENIED, other.sourceGate.verify(other.candidate, other.signed, other.pin,
            other.proofs(), other::response, () -> {
                other.clock.now = NOW.plusSeconds(15);
                return other.observation();
            }));
    }

    @Test
    void changedInventoryAndInvalidPinDeny() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.sourceGate.verify(f.candidate, f.signed, f.pin, f.proofs(), f::response,
            () -> new ChatExecutionInventoryReader.Observation(f.observation().assessmentBinding(),
                new ChatExecutionFrozenManifest(f.observation().manifest().scope(), List.of(), List.of()))));
        var wrong = new ExternalPin(f.deployment, 2, f.pin.snapshotSha256());
        assertEquals(Outcome.DENIED, f.sourceGate.verify(f.candidate, f.signed, wrong, f.proofs(),
            f::response, f::observation));
    }

    @Test
    void grantRevisionAndHoldRevisionAreSignatureBound() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var r = f.response(q);
            var a = r.authority();
            return new Response(r.identity(), new Authority(a.grantId(), a.grantRevision() + 1,
                a.observedAt(), a.grantExpiresAt(), a.keyId(), a.signature()));
        }));
        assertEquals(Outcome.DENIED, f.verify(q -> f.response(new Query(
            new Candidate(q.candidate().envelope(), q.candidate().holdRevision() + 1),
            q.pin(), q.nonce(), q.issuedAt(), q.expiresAt()))));
    }

    @Test
    void authorityCannotSubstituteIdentityEvidence() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var first = f.response(q);
            var second = f.response(q);
            return new Response(first.identity(), second.authority());
        }));
    }

    @Test
    void signedGrantCannotExpireBeforeCandidate() throws Exception {
        var f = new Fixture();
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var r = f.response(q);
            var a = new Authority(r.authority().grantId(), 1, NOW, NOW.plusSeconds(10),
                Purpose.INDEPENDENT_DECISION.name(), EMPTY_SIGNATURE);
            return new Response(r.identity(), new Authority(a.grantId(), a.grantRevision(), a.observedAt(),
                a.grantExpiresAt(), a.keyId(), sign(f.keys.get(Purpose.INDEPENDENT_DECISION),
                ChatExecutionSourceEvidence.authorityBytes(q, r.identity(), a))));
        }));
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var r = f.response(q);
            var a = r.authority();
            return new Response(r.identity(), new Authority(a.grantId(), a.grantRevision(), a.observedAt(),
                a.grantExpiresAt().plusSeconds(1), a.keyId(), a.signature()));
        }));
    }

    @Test
    void attestorUsesCurrentV109ObservationAndVerifiesItsOwnSignature() throws Exception {
        var f = new Fixture();
        var service = f.attestor((request, org, approver) -> {
            assertEquals(f.request, request);
            assertEquals(f.org, org);
            assertEquals(f.approver, approver);
            return java.util.Optional.of(f.authorityObservation(NOW.plusSeconds(600), 7));
        });
        assertEquals(Outcome.PRE_ISSUER_EVIDENCE_ONLY, f.verify(q -> {
            var identity = f.response(q).identity();
            return new Response(identity, service.attest(q, identity, f.signed, f.pin,
                f.proofs(), f::observation).orElseThrow());
        }));
    }

    @Test
    void attestorRejectsMissingShortLivedOrChangedGrantWithoutSigning() throws Exception {
        var f = new Fixture();
        for (ChatExecutionAuthorityAttestor.Lookup lookup : List.<ChatExecutionAuthorityAttestor.Lookup>of(
            (r, o, a) -> java.util.Optional.empty(),
            (r, o, a) -> java.util.Optional.of(f.authorityObservation(NOW.plusSeconds(1), 7)),
            (r, o, a) -> java.util.Optional.of(f.authorityObservation(NOW.plusSeconds(600), 8)),
            (r, o, a) -> { throw new java.sql.SQLException("offline"); })) {
            var service = new ChatExecutionAuthorityAttestor(f.clock, f.store, lookup,
                Purpose.INDEPENDENT_DECISION.name(), bytes -> { throw new AssertionError("must not sign"); });
            assertEquals(Outcome.DENIED, f.verify(q -> {
                var i = f.response(q).identity();
                assertEquals(java.util.Optional.empty(), service.attest(q, i, f.signed, f.pin,
                    f.proofs(), f::observation));
                return null;
            }));
        }
    }

    @Test
    void attestorRejectsBadPinProofsInventoryAndSigner() throws Exception {
        var f = new Fixture();
        var service = f.attestor((r, o, a) -> java.util.Optional.of(f.authorityObservation(NOW.plusSeconds(600), 7)));
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var i = f.response(q).identity();
            assertEquals(java.util.Optional.empty(), service.attest(q, i, f.signed,
                new ExternalPin(f.deployment, 2, f.pin.snapshotSha256()), f.proofs(), f::observation));
            assertEquals(java.util.Optional.empty(), service.attest(q, i, f.signed, f.pin, List.of(), f::observation));
            assertEquals(java.util.Optional.empty(), service.attest(q, i, f.signed, f.pin, f.proofs(),
                () -> new ChatExecutionInventoryReader.Observation(f.observation().assessmentBinding(),
                    new ChatExecutionFrozenManifest(f.observation().manifest().scope(), List.of(), List.of()))));
            var bad = new ChatExecutionAuthorityAttestor(f.clock, f.store,
                (r, o, a) -> java.util.Optional.of(f.authorityObservation(NOW.plusSeconds(600), 7)),
                Purpose.INDEPENDENT_DECISION.name(), bytes -> sign(f.keys.get(Purpose.PERMIT), bytes));
            assertEquals(java.util.Optional.empty(), bad.attest(q, i, f.signed, f.pin, f.proofs(), f::observation));
            return null;
        }));
    }

    @Test
    void attestorRejectsUnverifiedIdentityBeforeReadingOrSigning() throws Exception {
        var f = new Fixture();
        var service = new ChatExecutionAuthorityAttestor(f.clock, f.store,
            (r, o, a) -> { throw new AssertionError("must not read"); },
            Purpose.INDEPENDENT_DECISION.name(), bytes -> { throw new AssertionError("must not sign"); });
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var i = f.response(q).identity();
            var forged = new Identity(i.ownerEvent(), i.ownerAuthenticatedAt(), i.approverEvent(),
                i.approverAuthenticatedAt(), i.assurance(), i.signedAt(), i.keyId(), EMPTY_SIGNATURE);
            assertEquals(java.util.Optional.empty(), service.attest(q, forged, f.signed, f.pin,
                f.proofs(), f::observation));
            return null;
        }));
    }

    @Test
    void lateSignatureIsNotReturnedEvenWhenCryptographicallyValid() throws Exception {
        var f = new Fixture();
        var service = new ChatExecutionAuthorityAttestor(f.clock, f.store,
            (r, o, a) -> java.util.Optional.of(f.authorityObservation(NOW.plusSeconds(600), 7)),
            Purpose.INDEPENDENT_DECISION.name(), bytes -> {
                f.clock.now = NOW.plusSeconds(15);
                return sign(f.keys.get(Purpose.INDEPENDENT_DECISION), bytes);
            });
        assertEquals(Outcome.DENIED, f.verify(q -> {
            var i = f.response(q).identity();
            assertEquals(java.util.Optional.empty(), service.attest(q, i, f.signed, f.pin,
                f.proofs(), f::observation));
            return null;
        }));
    }

    private static final class MutableClock extends Clock {
        private Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private static final class Fixture {
        final UUID deployment = UUID.randomUUID(), org = UUID.randomUUID(), owner = UUID.randomUUID(),
            chat = UUID.randomUUID(), request = UUID.randomUUID(), reviewer = UUID.randomUUID(),
            approver = UUID.randomUUID(), message = UUID.randomUUID();
        final MutableClock clock = new MutableClock();
        final EnumMap<Purpose, KeyPair> keys = new EnumMap<>(Purpose.class);
        final SignedSnapshot signed;
        final ExternalPin pin;
        final Candidate candidate;
        final ChatExecutionSourceEvidence sourceGate;
        final ChatExecutionTrustStore store;

        Fixture() throws Exception {
            var generator = KeyPairGenerator.getInstance("Ed25519");
            var root = generator.generateKeyPair();
            var entries = new ArrayList<KeyEntry>();
            for (Purpose purpose : Purpose.values()) {
                var key = generator.generateKeyPair();
                keys.put(purpose, key);
                entries.add(new KeyEntry(purpose, purpose.name(), HEX.formatHex(key.getPublic().getEncoded()),
                    NOW.minusSeconds(60), NOW.plusSeconds(600), false));
            }
            var snapshot = new Snapshot(deployment, 1, NOW.minusSeconds(60), NOW.plusSeconds(600), entries);
            signed = new SignedSnapshot(snapshot, sign(root, ChatExecutionTrustStore.canonicalBytes(snapshot)));
            pin = new ExternalPin(deployment, 1, ChatExecutionTrustStore.snapshotDigest(snapshot));
            store = new ChatExecutionTrustStore(deployment, HEX.formatHex(root.getPublic().getEncoded()),
                HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(root.getPublic().getEncoded())), clock);
            var gate = new ChatExecutionIndependentEvidence(clock, store);
            candidate = gate.prepare(observation(), new AuthorityObservation(org, approver, 4, 5, 7, 8, true))
                .orElseThrow();
            sourceGate = new ChatExecutionSourceEvidence(clock, store);
        }

        ChatExecutionAuthorityReader.Observation authorityObservation(Instant expiry, long epoch) {
            var b = candidate.envelope().binding();
            return new ChatExecutionAuthorityReader.Observation(request, org, approver, UUID.randomUUID(), 1,
                expiry, NOW, owner, reviewer, chat, b.caseVersion(), b.resourceVersion(), b.reviewVersion(),
                candidate.holdRevision(), b.ownerTokenVersion(), b.reviewerTokenVersion(), b.approverTokenVersion(),
                b.organizationAuthVersion(), b.policyVersion(), epoch, b.allHoldsEpoch(), b.intakeDigest());
        }

        ChatExecutionAuthorityAttestor attestor(ChatExecutionAuthorityAttestor.Lookup lookup) {
            return new ChatExecutionAuthorityAttestor(clock, store, lookup, Purpose.INDEPENDENT_DECISION.name(),
                bytes -> sign(keys.get(Purpose.INDEPENDENT_DECISION), bytes));
        }

        ChatExecutionInventoryReader.Observation observation() {
            var scope = new ChatExecutionFrozenManifest.Scope(UUID.randomUUID(), request, org, owner, chat,
                1, 1, "a".repeat(64));
            var binding = new ChatExecutionAssessment.Binding(request, org, owner, chat, 1, 1, 1, 1,
                reviewer, 2, 3, 5, 6, "a".repeat(64));
            return new ChatExecutionInventoryReader.Observation(binding,
                new ChatExecutionFrozenManifest(scope, List.of(message), List.of()));
        }

        Outcome verify(ChatExecutionSourceEvidence.Source source) {
            return sourceGate.verify(candidate, signed, pin, proofs(), source, this::observation);
        }

        List<Proof> proofs() {
            var proofs = new ArrayList<Proof>();
            var envelope = candidate.envelope();
            for (Purpose purpose : Purpose.values()) {
                if (purpose == Purpose.PERMIT) continue;
                UUID nonce = UUID.randomUUID();
                var bytes = ChatExecutionPermitVerifier.signingBytes(envelope, purpose, purpose.name(), nonce,
                    envelope.issuedAt(), envelope.expiresAt());
                proofs.add(new Proof(purpose, purpose.name(), nonce, envelope.issuedAt(), envelope.expiresAt(),
                    sign(keys.get(purpose), bytes)));
            }
            return proofs;
        }

        Response response(Query q) {
            return response(q, NOW, UUID.randomUUID(), UUID.randomUUID(), Purpose.IDENTITY,
                Purpose.INDEPENDENT_DECISION);
        }

        Response response(Query q, Instant authAt, UUID ownerEvent, UUID approverEvent,
                          Purpose identityKey, Purpose authorityKey) {
            var i = new Identity(ownerEvent, authAt, approverEvent, authAt, Assurance.PHISHING_RESISTANT_MFA,
                clock.instant(), identityKey.name(), EMPTY_SIGNATURE);
            i = new Identity(i.ownerEvent(), i.ownerAuthenticatedAt(), i.approverEvent(),
                i.approverAuthenticatedAt(), i.assurance(), i.signedAt(), i.keyId(),
                sign(keys.get(identityKey), ChatExecutionSourceEvidence.identityBytes(q, i)));
            var a = new Authority(UUID.randomUUID(), 1, clock.instant(), NOW.plusSeconds(600), authorityKey.name(), EMPTY_SIGNATURE);
            a = new Authority(a.grantId(), a.grantRevision(), a.observedAt(), a.grantExpiresAt(), a.keyId(),
                sign(keys.get(authorityKey), ChatExecutionSourceEvidence.authorityBytes(q, i, a)));
            return new Response(i, a);
        }
    }

    private static String sign(KeyPair key, byte[] bytes) {
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(key.getPrivate());
            signature.update(bytes);
            return HEX.formatHex(signature.sign());
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
