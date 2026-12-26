// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/ChatExecutionIndependentEvidenceTest.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.AuthorityObservation;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Candidate;
import ru.safeai.gateway.erasure.ChatExecutionIndependentEvidence.Outcome;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Result;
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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ChatExecutionIndependentEvidenceTest {
    private static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final HexFormat HEX = HexFormat.of();
    private static final String DIGEST = "a".repeat(64);

    @Test
    void threeProofsAreNotAFullPermit() throws Exception {
        var f = new Fixture();
        var candidate = f.prepare();
        var proofs = f.proofs(candidate.envelope());
        assertEquals(Outcome.PRE_ISSUER_EVIDENCE_ONLY, f.verify(candidate, proofs));
        assertEquals(Result.DENIED, f.store.verify(f.signed, f.pin, candidate.envelope(),
            proofs, candidate.envelope().binding()));
        var complete = new ArrayList<>(proofs);
        complete.add(f.proof(candidate.envelope(), Purpose.PERMIT, UUID.randomUUID()));
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.store.verify(f.signed, f.pin, candidate.envelope(),
            complete, candidate.envelope().binding()));
        assertEquals(Outcome.DENIED, f.verify(candidate, complete));
    }

    @Test
    void separateGrantAndActorRequired() throws Exception {
        var f = new Fixture();
        assertTrue(f.gate.prepare(f.observation(), f.authority(f.approver, false, 7, 8)).isEmpty());
        assertTrue(f.gate.prepare(f.observation(), f.authority(f.owner, true, 7, 8)).isEmpty());
        assertTrue(f.gate.prepare(f.observation(), f.authority(f.reviewer, true, 7, 8)).isEmpty());
        assertTrue(f.gate.prepare(f.observation(), new AuthorityObservation(UUID.randomUUID(), f.approver,
            4, 5, 7, 8, true)).isEmpty());
    }

    @Test
    void grantRevocationAndEpochChangesDeny() throws Exception {
        var f = new Fixture();
        var c = f.prepare();
        var proofs = f.proofs(c.envelope());
        for (var authority : List.of(f.authority(f.approver, false, 7, 8),
            f.authority(f.approver, true, 9, 8), f.authority(f.approver, true, 7, 9),
            new AuthorityObservation(f.org, f.approver, 99, 5, 7, 8, true),
            new AuthorityObservation(f.org, f.approver, 4, 99, 7, 8, true))) {
            assertEquals(Outcome.DENIED, f.gate.verify(c, f.observation(), authority, f.signed, f.pin, proofs));
        }
    }

    @Test
    void freshManifestReferenceAllowedButChangedInventoryDenied() throws Exception {
        var f = new Fixture();
        var c = f.prepare();
        var proofs = f.proofs(c.envelope());
        assertNotEquals(c.envelope().binding().manifestRef(), f.observation().manifest().scope().manifestRef());
        assertEquals(Outcome.PRE_ISSUER_EVIDENCE_ONLY, f.verify(c, proofs));
        var observation = f.observation();
        var changed = new ChatExecutionInventoryReader.Observation(observation.assessmentBinding(),
            new ChatExecutionFrozenManifest(observation.manifest().scope(), List.of(UUID.randomUUID()), List.of()));
        assertEquals(Outcome.DENIED, f.gate.verify(c, changed, f.authority, f.signed, f.pin, proofs));
    }

    @Test
    void changedReviewHoldAndActorVersionsDeny() throws Exception {
        var f = new Fixture();
        var c = f.prepare();
        var proofs = f.proofs(c.envelope());
        for (long[] versions : List.of(new long[]{2, 1, 2, 3}, new long[]{1, 2, 2, 3},
            new long[]{1, 1, 9, 3}, new long[]{1, 1, 2, 9})) {
            var a = f.assessment(versions[0], versions[1], versions[2], versions[3]);
            var observation = new ChatExecutionInventoryReader.Observation(a, f.observation().manifest());
            assertEquals(Outcome.DENIED, f.gate.verify(c, observation, f.authority, f.signed, f.pin, proofs));
        }
    }

    @Test
    void invalidSignatureAndPurposeCannotSubstituteForDecision() throws Exception {
        var f = new Fixture();
        var c = f.prepare();
        var proofs = new ArrayList<>(f.proofs(c.envelope()));
        var decision = proofs.get(2);
        proofs.set(2, new Proof(decision.purpose(), decision.keyId(), decision.nonce(), decision.issuedAt(),
            decision.expiresAt(), "00".repeat(64)));
        assertEquals(Outcome.DENIED, f.verify(c, proofs));
        proofs.set(2, f.proof(c.envelope(), Purpose.PERMIT, UUID.randomUUID()));
        assertEquals(Outcome.DENIED, f.verify(c, proofs));
        proofs.set(2, proofs.getFirst());
        assertEquals(Outcome.DENIED, f.verify(c, proofs));
    }

    @Test
    void nonceCannotCollideWithReferenceOrAnotherProof() throws Exception {
        var f = new Fixture();
        var c = f.prepare();
        var proofs = new ArrayList<>(f.proofs(c.envelope()));
        for (UUID nonce : List.of(c.envelope().binding().manifestRef(), c.envelope().permitId(),
            c.envelope().binding().identityProofRef(), c.envelope().binding().decisionRef(), proofs.getFirst().nonce())) {
            proofs.set(2, f.proof(c.envelope(), Purpose.INDEPENDENT_DECISION, nonce));
            assertEquals(Outcome.DENIED, f.verify(c, proofs));
        }
    }

    @Test
    void untrustedPinAndExpiredChallengeDeny() throws Exception {
        var f = new Fixture();
        var c = f.prepare();
        var proofs = f.proofs(c.envelope());
        var badPin = new ExternalPin(f.deployment, 2, f.pin.snapshotSha256());
        assertEquals(Outcome.DENIED, f.gate.verify(c, f.observation(), f.authority, f.signed, badPin, proofs));
        var late = new ChatExecutionIndependentEvidence(Clock.fixed(c.envelope().expiresAt(), ZoneOffset.UTC), f.store);
        assertEquals(Outcome.DENIED, late.verify(c, f.observation(), f.authority, f.signed, f.pin, proofs));
    }

    @Test
    void proofsBoundToOneChallengeOnly() throws Exception {
        var f = new Fixture();
        var c = f.prepare();
        var other = f.prepare();
        assertEquals(Outcome.DENIED, f.verify(other, f.proofs(c.envelope())));
    }

    private static final class Fixture {
        final UUID deployment = UUID.randomUUID(), org = UUID.randomUUID(), owner = UUID.randomUUID(),
            chat = UUID.randomUUID(), request = UUID.randomUUID(), reviewer = UUID.randomUUID(),
            approver = UUID.randomUUID(), message = UUID.randomUUID();
        final AuthorityObservation authority = authority(approver, true, 7, 8);
        final EnumMap<Purpose, KeyPair> keys = new EnumMap<>(Purpose.class);
        final ChatExecutionTrustStore store;
        final SignedSnapshot signed;
        final ExternalPin pin;
        final ChatExecutionIndependentEvidence gate;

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
                HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(root.getPublic().getEncoded())), CLOCK);
            gate = new ChatExecutionIndependentEvidence(CLOCK, store);
        }

        AuthorityObservation authority(UUID actor, boolean granted, long epoch, long holds) {
            return new AuthorityObservation(org, actor, 4, 5, epoch, holds, granted);
        }

        ChatExecutionAssessment.Binding assessment(long review, long hold, long reviewerVersion, long ownerVersion) {
            return new ChatExecutionAssessment.Binding(request, org, owner, chat, 1, 1, review, hold,
                reviewer, reviewerVersion, ownerVersion, 5, 6, DIGEST);
        }

        ChatExecutionInventoryReader.Observation observation() {
            var scope = new ChatExecutionFrozenManifest.Scope(UUID.randomUUID(), request, org, owner, chat, 1, 1, DIGEST);
            return new ChatExecutionInventoryReader.Observation(assessment(1, 1, 2, 3),
                new ChatExecutionFrozenManifest(scope, List.of(message), List.of()));
        }

        Candidate prepare() {
            return gate.prepare(observation(), authority).orElseThrow();
        }

        Outcome verify(Candidate candidate, List<Proof> proofs) {
            return gate.verify(candidate, observation(), authority, signed, pin, proofs);
        }

        List<Proof> proofs(Envelope envelope) throws Exception {
            var result = new ArrayList<Proof>();
            for (Purpose purpose : Purpose.values()) {
                if (purpose != Purpose.PERMIT) result.add(proof(envelope, purpose, UUID.randomUUID()));
            }
            return result;
        }

        Proof proof(Envelope envelope, Purpose purpose, UUID nonce) throws Exception {
            byte[] bytes = ChatExecutionPermitVerifier.signingBytes(envelope, purpose, purpose.name(), nonce,
                envelope.issuedAt(), envelope.expiresAt());
            return new Proof(purpose, purpose.name(), nonce, envelope.issuedAt(), envelope.expiresAt(),
                sign(keys.get(purpose), bytes));
        }
    }

    private static String sign(KeyPair key, byte[] bytes) throws Exception {
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(key.getPrivate());
        signature.update(bytes);
        return HEX.formatHex(signature.sign());
    }
}
