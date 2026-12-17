// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/ChatExecutionTrustStoreTest.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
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
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChatExecutionTrustStoreTest {
    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");
    private static final HexFormat HEX = HexFormat.of();
    private static final String DIGEST = "a".repeat(64);

    @Test
    void authenticatesSnapshotWithoutIssuingOrVerifyingPermit() throws Exception {
        var f = new Fixture();
        assertTrue(f.store.verifySnapshot(f.signed, f.pin));
        assertFalse(f.store.verifySnapshot(null, f.pin));
        assertFalse(f.store.verifySnapshot(f.signed, null));
        assertFalse(f.store.verifySnapshot(f.signed, new ExternalPin(f.id, 2, f.pin.snapshotSha256())));
        assertFalse(f.store.verifySnapshot(signSnapshot(f.snapshot, keyPair()), f.pin));
        var changed = new ArrayList<>(f.entries);
        var key = changed.getFirst();
        changed.set(0, new KeyEntry(key.purpose(), key.keyId(), key.publicKeyHex(),
            key.validFrom(), key.validUntil(), true));
        var revoked = f.revision(2, changed);
        // Authenticity of a revocation record is not authorization to use its key.
        assertTrue(f.store.verifySnapshot(signSnapshot(revoked, f.root), pin(revoked)));
        assertEquals(Result.DENIED, f.verify(signSnapshot(revoked, f.root), pin(revoked)));
    }

    @Test
    void acceptsOnlyNonExecutableEnvelope() throws Exception {
        var f = new Fixture();
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.verify(f.signed, f.pin));
    }

    @Test
    void deniesMissingOrWrongPin() throws Exception {
        var f = new Fixture();
        assertEquals(Result.DENIED, f.verify(f.signed, null));
        assertEquals(Result.DENIED, f.verify(null, f.pin));
        assertEquals(Result.DENIED, f.verify(f.signed, new ExternalPin(f.id, 2, f.pin.snapshotSha256())));
        assertEquals(Result.DENIED, f.verify(f.signed, new ExternalPin(f.id, 1, DIGEST)));
        assertEquals(Result.DENIED, f.verify(f.signed,
            new ExternalPin(UUID.randomUUID(), 1, f.pin.snapshotSha256())));
    }

    @Test
    void deniesForgedRootSignatureEvenWithMatchingPin() throws Exception {
        var f = new Fixture();
        assertEquals(Result.DENIED, f.verify(signSnapshot(f.snapshot, keyPair()), f.pin));
    }

    @Test
    void deniesAlteredSnapshotAndSameRevisionEquivocation() throws Exception {
        var f = new Fixture();
        Snapshot changed = new Snapshot(f.id, 1, NOW.minusSeconds(60), NOW.plusSeconds(900), f.entries);
        assertEquals(Result.DENIED, f.verify(new SignedSnapshot(changed, f.signed.signatureHex()), pin(changed)));
        assertEquals(Result.DENIED, f.verify(signSnapshot(changed, f.root), f.pin));
    }

    @Test
    void deniesForeignDeploymentEvenWhenSignedAndPinned() throws Exception {
        var f = new Fixture();
        Snapshot foreign = new Snapshot(UUID.randomUUID(), 1, f.snapshot.validFrom(),
            f.snapshot.validUntil(), f.entries);
        assertEquals(Result.DENIED, f.verify(signSnapshot(foreign, f.root), pin(foreign)));
    }

    @Test
    void deniesRevokedKeyAndOldSnapshotAgainstNewPin() throws Exception {
        var f = new Fixture();
        var changed = new ArrayList<>(f.entries);
        KeyEntry key = changed.getFirst();
        changed.set(0, new KeyEntry(key.purpose(), key.keyId(), key.publicKeyHex(),
            key.validFrom(), key.validUntil(), true));
        Snapshot revoked = f.revision(2, changed);
        assertEquals(Result.DENIED, f.verify(signSnapshot(revoked, f.root), pin(revoked)));
        assertEquals(Result.DENIED, f.verify(f.signed, pin(revoked)));
    }

    @Test
    void rotationRejectsOldProofAndAcceptsNewProof() throws Exception {
        var f = new Fixture();
        var replacement = keyPair();
        var changed = new ArrayList<>(f.entries);
        KeyEntry old = changed.getFirst();
        changed.set(0, new KeyEntry(old.purpose(), "rotated-key", publicHex(replacement),
            old.validFrom(), old.validUntil(), false));
        Snapshot rotated = f.revision(2, changed);
        SignedSnapshot signed = signSnapshot(rotated, f.root);
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.verify(f.signed, f.pin));
        assertEquals(Result.DENIED, f.verify(signed, pin(rotated)));
        assertEquals(Result.DENIED, f.verify(f.signed, pin(rotated)));
        // A new key id and a valid signature made with the OLD key still cannot pass.
        assertEquals(Result.DENIED,
            f.store.verify(signed, pin(rotated), f.envelope, f.proofs(changed), f.binding));
        f.signers.put(old.purpose(), replacement);
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY,
            f.store.verify(signed, pin(rotated), f.envelope, f.proofs(changed), f.binding));
    }

    @Test
    void deniesExpiredFutureAndTooShortSnapshot() throws Exception {
        var f = new Fixture();
        for (Snapshot invalid : List.of(
            new Snapshot(f.id, 2, NOW.minusSeconds(60), NOW, f.entries),
            new Snapshot(f.id, 2, NOW.plusSeconds(1), NOW.plusSeconds(600), f.entries),
            new Snapshot(f.id, 2, NOW.minusSeconds(60), NOW.plusSeconds(10), f.entries),
            new Snapshot(f.id, 2, NOW, NOW.plusSeconds(600), f.entries))) {
            assertEquals(Result.DENIED, f.verify(signSnapshot(invalid, f.root), pin(invalid)));
        }
    }

    @Test
    void deniesRootAsPurposeKey() throws Exception {
        var f = new Fixture();
        var changed = new ArrayList<>(f.entries);
        KeyEntry key = changed.getFirst();
        changed.set(0, new KeyEntry(key.purpose(), key.keyId(), publicHex(f.root),
            key.validFrom(), key.validUntil(), false));
        Snapshot invalid = f.revision(2, changed);
        assertEquals(Result.DENIED, f.verify(signSnapshot(invalid, f.root), pin(invalid)));
    }

    @Test
    void rejectsDuplicateMaterialIdsPurposesAndMissingKeys() throws Exception {
        var f = new Fixture();
        KeyEntry first = f.entries.getFirst();
        KeyEntry second = f.entries.get(1);
        for (KeyEntry duplicate : List.of(
            new KeyEntry(second.purpose(), second.keyId(), first.publicKeyHex(),
                second.validFrom(), second.validUntil(), false),
            new KeyEntry(second.purpose(), first.keyId(), second.publicKeyHex(),
                second.validFrom(), second.validUntil(), false),
            new KeyEntry(first.purpose(), second.keyId(), second.publicKeyHex(),
                second.validFrom(), second.validUntil(), false))) {
            var changed = new ArrayList<>(f.entries);
            changed.set(1, duplicate);
            assertThrows(IllegalArgumentException.class, () -> f.revision(2, changed));
        }
        assertThrows(IllegalArgumentException.class, () -> f.revision(2, f.entries.subList(0, 3)));
    }

    @Test
    void rejectsWrongRootFingerprintInvalidEncodingAndExcessiveLifetime() throws Exception {
        var f = new Fixture();
        assertThrows(IllegalArgumentException.class, () -> new ChatExecutionTrustStore(
            f.id, publicHex(f.root), DIGEST, Clock.fixed(NOW, ZoneOffset.UTC)));
        assertThrows(IllegalArgumentException.class, () -> new KeyEntry(
            Purpose.IDENTITY, "id", "00".repeat(44), NOW, NOW.plusSeconds(1), false));
        assertThrows(IllegalArgumentException.class, () -> new Snapshot(
            f.id, 2, NOW, NOW.plusSeconds(86401), f.entries));
        assertThrows(IllegalArgumentException.class, () -> f.revision(0, f.entries));
    }

    @Test
    void canonicalOrderAndDefensiveCopy() throws Exception {
        var f = new Fixture();
        var reversed = new ArrayList<>(f.entries);
        Collections.reverse(reversed);
        Snapshot copy = f.revision(1, reversed);
        reversed.clear();
        assertEquals(f.pin.snapshotSha256(), ChatExecutionTrustStore.snapshotDigest(copy));
        assertEquals(4, copy.keys().size());
        assertThrows(UnsupportedOperationException.class, () -> copy.keys().clear());
    }

    @Test
    void stillRequiresValidBindingAndAllFourProofs() throws Exception {
        var f = new Fixture();
        assertEquals(Result.DENIED, f.store.verify(f.signed, f.pin, f.envelope, f.proofs, null));
        assertEquals(Result.DENIED, f.store.verify(f.signed, f.pin, f.envelope,
            f.proofs.subList(0, 3), f.binding));
        var altered = new ArrayList<>(f.proofs);
        Proof proof = altered.getFirst();
        altered.set(0, new Proof(proof.purpose(), proof.keyId(), proof.nonce(),
            proof.issuedAt(), proof.expiresAt(), "00".repeat(64)));
        assertEquals(Result.DENIED, f.store.verify(f.signed, f.pin, f.envelope, altered, f.binding));
    }

    @Test
    void deniesCorrectlySignedPermitBeforeEnvelopeEvenByOneNanosecond() throws Exception {
        var f = new Fixture();
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.verify(f.signed, f.pin));
        assertEquals(Result.DENIED, f.verifyWithWindow(Purpose.PERMIT,
            f.envelope.issuedAt().minusNanos(1), f.envelope.expiresAt()));
    }

    @Test
    void acceptsPermitAtEnvelopeStartAndAtCurrentTime() throws Exception {
        var f = new Fixture();
        for (Instant issued : List.of(f.envelope.issuedAt(), NOW)) {
            assertEquals(Result.VERIFIED_ENVELOPE_ONLY,
                f.verifyWithWindow(Purpose.PERMIT, issued, f.envelope.expiresAt()));
        }
    }

    @Test
    void deniesCorrectlySignedFuturePermit() throws Exception {
        var f = new Fixture();
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.verify(f.signed, f.pin));
        assertEquals(Result.DENIED, f.verifyWithWindow(Purpose.PERMIT,
            NOW.plusNanos(1), f.envelope.expiresAt()));
    }

    @Test
    void deniesCorrectlySignedPreProofAfterEnvelopeEvenByOneNanosecond() throws Exception {
        var f = new Fixture();
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.verify(f.signed, f.pin));
        for (Purpose purpose : List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION)) {
            assertEquals(Result.DENIED, f.verifyWithWindow(purpose,
                f.envelope.issuedAt().plusNanos(1), f.envelope.expiresAt()), purpose.name());
            assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.verifyWithWindow(purpose,
                f.envelope.issuedAt(), f.envelope.expiresAt()), purpose.name());
        }
    }

    @Test
    void deniesCorrectlySignedProofThatExpiresBeforeEnvelope() throws Exception {
        var f = new Fixture();
        assertEquals(Result.VERIFIED_ENVELOPE_ONLY, f.verify(f.signed, f.pin));
        for (Purpose purpose : Purpose.values()) {
            Instant issued = purpose == Purpose.PERMIT ? NOW : f.envelope.issuedAt();
            assertEquals(Result.DENIED, f.verifyWithWindow(purpose,
                issued, f.envelope.expiresAt().minusNanos(1)), purpose.name());
        }
    }

    private static final class Fixture {
        final UUID id = UUID.randomUUID();
        final KeyPair root = keyPair();
        final EnumMap<Purpose, KeyPair> signers = new EnumMap<>(Purpose.class);
        final List<KeyEntry> entries = new ArrayList<>();
        final Binding binding = new Binding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            DIGEST, DIGEST, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        final Envelope envelope = new Envelope(UUID.randomUUID(), binding,
            NOW.minusSeconds(5), NOW.plusSeconds(60));
        final Snapshot snapshot;
        final SignedSnapshot signed;
        final ExternalPin pin;
        final ChatExecutionTrustStore store;
        final List<Proof> proofs;

        Fixture() throws Exception {
            for (Purpose purpose : Purpose.values()) {
                KeyPair pair = keyPair();
                signers.put(purpose, pair);
                entries.add(new KeyEntry(purpose, purpose.name(), publicHex(pair),
                    NOW.minusSeconds(3600), NOW.plusSeconds(3600), false));
            }
            snapshot = revision(1, entries);
            signed = signSnapshot(snapshot, root);
            pin = pin(snapshot);
            store = new ChatExecutionTrustStore(id, publicHex(root), HEX.formatHex(
                MessageDigest.getInstance("SHA-256").digest(root.getPublic().getEncoded())),
                Clock.fixed(NOW, ZoneOffset.UTC));
            proofs = proofs(entries);
        }

        Snapshot revision(long revision, List<KeyEntry> keys) {
            return new Snapshot(id, revision, NOW.minusSeconds(60), NOW.plusSeconds(600), keys);
        }

        List<Proof> proofs(List<KeyEntry> keys) throws Exception {
            var result = new ArrayList<Proof>();
            for (KeyEntry key : keys) {
                UUID nonce = UUID.randomUUID();
                Instant issued = key.purpose() == Purpose.PERMIT ? NOW : NOW.minusSeconds(10);
                Instant expires = key.purpose() == Purpose.PERMIT
                    ? envelope.expiresAt() : NOW.plusSeconds(120);
                result.add(signedProof(key, nonce, issued, expires));
            }
            return result;
        }

        Proof signedProof(KeyEntry key, UUID nonce, Instant issued, Instant expires) throws Exception {
            byte[] bytes = ChatExecutionPermitVerifier.signingBytes(envelope, key.purpose(),
                key.keyId(), nonce, issued, expires);
            return new Proof(key.purpose(), key.keyId(), nonce, issued, expires,
                sign(bytes, signers.get(key.purpose())));
        }

        Result verifyWithWindow(Purpose purpose, Instant issued, Instant expires) throws Exception {
            var changed = new ArrayList<Proof>();
            for (Proof proof : proofs) {
                if (proof.purpose() == purpose) {
                    KeyEntry key = entries.stream().filter(entry -> entry.purpose() == purpose)
                        .findFirst().orElseThrow();
                    changed.add(signedProof(key, proof.nonce(), issued, expires));
                } else {
                    changed.add(proof);
                }
            }
            return store.verify(signed, pin, envelope, changed, binding);
        }

        Result verify(SignedSnapshot signedSnapshot, ExternalPin externalPin) {
            return store.verify(signedSnapshot, externalPin, envelope, proofs, binding);
        }
    }

    private static KeyPair keyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static String publicHex(KeyPair pair) {
        return HEX.formatHex(pair.getPublic().getEncoded());
    }

    private static String sign(byte[] bytes, KeyPair key) throws Exception {
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(key.getPrivate());
        signature.update(bytes);
        return HEX.formatHex(signature.sign());
    }

    private static SignedSnapshot signSnapshot(Snapshot snapshot, KeyPair key) throws Exception {
        return new SignedSnapshot(snapshot, sign(ChatExecutionTrustStore.canonicalBytes(snapshot), key));
    }

    private static ExternalPin pin(Snapshot snapshot) {
        return new ExternalPin(snapshot.deploymentId(), snapshot.revision(),
            ChatExecutionTrustStore.snapshotDigest(snapshot));
    }
}
