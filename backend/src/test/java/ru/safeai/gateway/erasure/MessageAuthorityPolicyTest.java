package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageAuthorityPolicy.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

class MessageAuthorityPolicyTest {
    private static final String NONE = "00".repeat(64);
    private static final Heads OTHER = new Heads("ab".repeat(32), "cd".repeat(32));

    @TempDir Path directory;

    static final class Fixture {
        final MessageTrustChecks.Fixture source;
        final KeyPair proposer = keys();
        final KeyPair approver = keys();
        final MessageAuthorityPolicy policy;
        final State genesis;

        Fixture(Path directory) throws Exception {
            this(new MessageTrustChecks.Fixture(directory));
        }

        Fixture(Path directory, Clock clock) throws Exception {
            this(new MessageTrustChecks.Fixture(directory, Clock.tick(clock, Duration.ofNanos(1000))));
        }

        private Fixture(MessageTrustChecks.Fixture source) throws Exception {
            this.source = source;
            policy = new MessageAuthorityPolicy(source.head, hex(source.witness), hex(proposer), hex(approver));
            genesis = policy.initial(source.snapshot);
        }

        String sign(byte[] frame) throws Exception { return signed(source.witness, frame); }

        Transition change(State prior, Heads journals) throws Exception {
            return approve(prior.head(), new Head(prior.head().sequence() + 1, prior.head().pin(), journals),
                    prior.snapshot(), source.clock.instant());
        }

        Transition revoke(State prior) throws Exception {
            TrustedKey old = permit(prior);
            return replace(prior, new TrustedKey(Purpose.PERMIT, old.keyId(), old.publicKeyHex(),
                    old.validFrom(), old.validUntil(), true));
        }

        Transition replace(State prior, TrustedKey replacement) throws Exception {
            Snapshot old = prior.snapshot();
            var updated = old.keys().stream().map(k -> k.purpose() == Purpose.PERMIT ? replacement : k).toList();
            return update(prior, updated, old.revision() + 1, source.root);
        }

        Transition update(State prior, List<TrustedKey> updated, long revision, KeyPair signer) throws Exception {
            Snapshot old = prior.snapshot();
            Snapshot blank = new Snapshot(old.deploymentId(), revision, old.issuedAt(), old.expiresAt(), updated, NONE);
            byte[] frame = snapshotBytes(blank);
            Snapshot snapshot = new Snapshot(old.deploymentId(), revision, old.issuedAt(), old.expiresAt(),
                    updated, signed(signer, frame));
            var pin = new ExternalPin(old.deploymentId(), revision, digest(frame), hex(source.root));
            return approve(prior.head(), new Head(prior.head().sequence() + 1, pin, prior.head().journals()), snapshot,
                    source.clock.instant());
        }

        Transition approve(Head prior, Head next, Snapshot snapshot, Instant start) throws Exception {
            Instant end = start.plusSeconds(30);
            byte[] frame = policy.frame(prior, new Transition(next, snapshot, start, end, NONE, NONE));
            return new Transition(next, snapshot, start, end, signed(proposer, frame), signed(approver, frame));
        }
    }

    private static KeyPair keys() throws Exception { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }

    private static String hex(KeyPair key) { return HexFormat.of().formatHex(key.getPublic().getEncoded()); }

    private static String signed(KeyPair key, byte[] frame) throws Exception {
        var sig = Signature.getInstance("Ed25519");
        sig.initSign(key.getPrivate());
        sig.update(frame);
        return HexFormat.of().formatHex(sig.sign());
    }

    private static TrustedKey permit(State prior) {
        return prior.snapshot().keys().stream().filter(k -> k.purpose() == Purpose.PERMIT).findFirst().orElseThrow();
    }

    @Test
    void pinsIndependentSignersAndExactJournalHeads() throws Exception {
        var f = new Fixture(directory);
        var before = f.genesis;
        var policy = f.policy;
        var update = f.change(before, OTHER);
        var now = f.source.clock.instant();
        var after = policy.advance(before, update, now);
        assertEquals(OTHER, after.head().journals());
        assertEquals(before.snapshot(), after.snapshot());
        policy.current(after, now);
        Snapshot s = before.snapshot();
        var reordered = new Snapshot(s.deploymentId(), s.revision(), s.issuedAt(), s.expiresAt(),
                s.keys().reversed(), s.rootSignature());
        var canonical = new Transition(update.next(), reordered, update.issuedAt(), update.expiresAt(),
                update.proposal(), update.approval());
        assertEquals(after.head(), policy.advance(before, canonical, now).head());

        assertThrows(IllegalArgumentException.class, () -> new MessageAuthorityPolicy(before.head(),
                policy.witness(), policy.proposer(), policy.proposer()));
        assertThrows(IllegalArgumentException.class, () -> new MessageAuthorityPolicy(before.head(),
                before.head().pin().rootPublicKeyHex(), policy.proposer(), policy.approver()));
        assertThrows(IllegalArgumentException.class, () -> new MessageAuthorityPolicy(before.head(),
                policy.witness(), permit(before).publicKeyHex(), policy.approver()).initial(before.snapshot()));
        var collusion = new Transition(update.next(), s, update.issuedAt(), update.expiresAt(),
                update.proposal(), update.proposal());
        assertThrows(IllegalArgumentException.class, () -> policy.advance(before, collusion, now));
        var swapped = new Transition(update.next(), s, update.issuedAt(), update.expiresAt(),
                update.approval(), update.proposal());
        assertThrows(IllegalArgumentException.class, () -> policy.advance(before, swapped, now));
        for (var journals : List.of(new Heads(before.head().journals().backend(), OTHER.issuer()),
                new Heads(OTHER.backend(), before.head().journals().issuer()))) {
            var substituted = new Transition(new Head(2, before.head().pin(), journals), s,
                    update.issuedAt(), update.expiresAt(), update.proposal(), update.approval());
            assertThrows(IllegalArgumentException.class, () -> policy.advance(before, substituted, now));
            var changedPrior = f.approve(new Head(1, before.head().pin(), journals), update.next(), s, now);
            assertThrows(IllegalArgumentException.class, () -> policy.advance(before, changedPrior, now));
        }
    }

    @Test
    void rejectsStaleSkippedOrMisdirectedApprovals() throws Exception {
        var f = new Fixture(directory);
        State g = f.genesis;
        var policy = f.policy;
        var update = f.change(g, OTHER);
        var now = f.source.clock.instant();
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, update, now.minusNanos(1)));
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, update, update.expiresAt()));
        var after = policy.advance(g, update, now.plusSeconds(5));
        assertThrows(IllegalArgumentException.class, () -> policy.advance(after, update, now.plusSeconds(6)));
        var early = f.change(after, g.head().journals());
        assertThrows(IllegalArgumentException.class, () -> policy.advance(after, early, now.plusSeconds(6)));
        var overlong = update.issuedAt().plusSeconds(31);
        assertThrows(IllegalArgumentException.class, () -> new Transition(update.next(), g.snapshot(),
                update.issuedAt(), overlong, update.proposal(), update.approval()));
        var shifted = new Transition(update.next(), g.snapshot(), now.plusSeconds(1),
                now.plusSeconds(31), update.proposal(), update.approval());
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, shifted, now.plusSeconds(1)));
        var pin = g.head().pin();
        var alien = new ExternalPin(UUID.randomUUID(), pin.revision(), pin.snapshotDigest(), pin.rootPublicKeyHex());
        for (var bad : List.of(new Head(2, pin, g.head().journals()), new Head(2, alien, OTHER),
                new Head(3, pin, OTHER), new Head(1, pin, OTHER))) {
            var attempted = f.approve(g.head(), bad, g.snapshot(), now);
            assertThrows(IllegalArgumentException.class, () -> policy.advance(g, attempted, now));
        }
        var skipped = f.update(g, g.snapshot().keys(), 3, f.source.root);
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, skipped, now));
        var other = new MessageAuthorityPolicy(g.head(), hex(keys()), policy.proposer(), policy.approver());
        assertThrows(IllegalArgumentException.class, () -> other.advance(g, update, now));
        assertThrows(IllegalArgumentException.class, () -> other.advance(other.initial(g.snapshot()), update, now));
    }

    @Test
    void enforcesRevocationBeforeRotationAndRetiresKeys() throws Exception {
        var f = new Fixture(directory);
        var policy = f.policy;
        var g = f.genesis;
        var now = f.source.clock.instant();
        var old = permit(g);
        var replacement = new TrustedKey(Purpose.PERMIT, "permit-v2", hex(keys()), old.validFrom(), old.validUntil(), false);
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, f.replace(g, replacement), now));
        var revoked = policy.advance(g, f.revoke(g), now);
        assertTrue(revoked.retired().contains(old.publicKeyHex()));
        assertThrows(UnsupportedOperationException.class, () -> revoked.retired().clear());
        assertThrows(IllegalArgumentException.class, () -> policy.current(revoked, now));
        assertThrows(IllegalArgumentException.class, () -> policy.advance(revoked, f.replace(revoked, old), now));
        var rotated = policy.advance(revoked, f.replace(revoked, replacement), now);
        policy.current(rotated, now);
        assertEquals(replacement, permit(rotated));
        var again = policy.advance(rotated, f.revoke(rotated), now);
        for (var key : List.of(old.publicKeyHex(), policy.proposer(), policy.approver(), policy.witness(),
                g.head().pin().rootPublicKeyHex())) {
            var reuse = new TrustedKey(Purpose.PERMIT, "v3", key, old.validFrom(), old.validUntil(), false);
            assertThrows(IllegalArgumentException.class, () -> policy.advance(again, f.replace(again, reuse), now));
        }
        var alias = new TrustedKey(Purpose.PERMIT, old.keyId(), hex(keys()), old.validFrom(), old.validUntil(), false);
        assertThrows(IllegalArgumentException.class, () -> policy.advance(again, f.replace(again, alias), now));
    }

    @Test
    void verifiesRootOwnershipAndSnapshotWindow() throws Exception {
        var f = new Fixture(directory);
        var policy = f.policy;
        var g = f.genesis;
        var now = f.source.clock.instant();
        var wrong = f.update(g, g.snapshot().keys(), 2, keys());
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, wrong, now));
        var renew = f.update(g, g.snapshot().keys(), 2, f.source.root);
        policy.current(policy.advance(g, renew, now), now);
        var mismatched = new Head(2, new ExternalPin(g.snapshot().deploymentId(), 2, "ab".repeat(32),
                policy.genesis().pin().rootPublicKeyHex()), g.head().journals());
        var bad = f.approve(g.head(), mismatched, renew.snapshot(), now);
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, bad, now));
        TrustedKey old = permit(g);
        var extension = new TrustedKey(Purpose.PERMIT, old.keyId(), old.publicKeyHex(),
                old.validFrom(), old.validUntil().plusSeconds(1), false);
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, f.replace(g, extension), now));
        var expired = g.snapshot().expiresAt();
        assertThrows(IllegalArgumentException.class, () -> policy.current(g, expired));
        var stale = f.approve(g.head(), new Head(2, g.head().pin(), OTHER), g.snapshot(), expired);
        assertThrows(IllegalArgumentException.class, () -> policy.advance(g, stale, expired));
    }
}
