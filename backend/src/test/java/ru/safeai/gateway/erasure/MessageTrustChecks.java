package ru.safeai.gateway.erasure;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

final class MessageTrustChecks {
    private static final String NONE = "00".repeat(64);
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final Heads BASE = new Heads("12".repeat(32), "34".repeat(32));

    @FunctionalInterface
    interface BeforeSignature {
        void reserve(Envelope e, List<Proof> proofs, PermitPlan plan, Snapshot trust, ExternalPin pin) throws Exception;
    }

    @FunctionalInterface
    interface FinalIssuer {
        Proof issue(Envelope envelope, List<Proof> evidence, PermitPlan plan, Snapshot trust, ExternalPin pin)
                throws Exception;
    }

    record ExternalPermit(String keyId, String publicKeyHex, FinalIssuer issuer) { }

    static final class Fixture {
        final Binding binding;
        final Envelope envelope;
        final List<Proof> proofs;
        final Clock clock;
        private final ExternalPermit external;
        final Path file;
        final Head initial;
        final KeyPair root = keys();
        final KeyPair witness = keys();
        final EnumMap<Purpose, KeyPair> signing = new EnumMap<>(Purpose.class);
        Snapshot snapshot;
        Head head;
        Heads measured = BASE;
        Receipt receipt;
        boolean staleChallenge;
        boolean corruptSignature;

        Fixture(Path path, Binding binding, UUID permitId, Instant now) throws Exception {
            this(path, binding, permitId, now.minusSeconds(1), Clock.fixed(now, ZoneOffset.UTC), null);
        }

        Fixture(Path path, Binding binding, UUID permitId, Instant issued, Clock clock,
                BeforeSignature before) throws Exception {
            this(path, binding, permitId, issued, clock, before, null);
        }

        Fixture(Path path, Binding binding, UUID permitId, Instant issued, Clock clock,
                BeforeSignature before, ExternalPermit external) throws Exception {
            this.binding = binding;
            this.clock = clock;
            this.external = external;
            if (external != null && before != null) throw new IllegalArgumentException("Only one issuer");
            for (Purpose p : Purpose.values()) {
                if (external == null || p != Purpose.PERMIT) signing.put(p, keys());
            }
            publish(1, false);
            envelope = new Envelope(permitId, binding, 1, head.pin().snapshotDigest(),
                    issued, issued.plusSeconds(14));
            proofs = signAll(envelope, before);
            file = path.resolve("floor-" + UUID.randomUUID());
            initial = head;
            new MessageTrustLabLedger(file, initial).provision();
        }
        Fixture(Path path) throws Exception {
            this(path, Clock.fixed(NOW, ZoneOffset.UTC));
        }
        Fixture(Path path, Clock clock) throws Exception {
            this(path, new Binding(id(1), id(2), id(3), id(4), id(5), id(6), id(7), id(8),
                    Scope.MESSAGE_CONTENT, id(9), id(10), new Versions(1,2,3,4,5,6,7,8,9,10),
                    "11".repeat(32), "22".repeat(32), "33".repeat(32)), id(11), clock.instant().minusSeconds(1), clock, null);
        }

        private void publish(long revision, boolean revoke) throws Exception {
            var keys = new ArrayList<TrustedKey>();
            Instant from = clock.instant().minusSeconds(10), until = clock.instant().plusSeconds(120);
            for (Purpose p : Purpose.values()) {
                boolean managed = external != null && p == Purpose.PERMIT;
                keys.add(new TrustedKey(p, managed ? external.keyId() : p.name(),
                        managed ? external.publicKeyHex() : hex(signing.get(p)), from, until, revoke && p == Purpose.PERMIT));
            }
            var unsigned = new Snapshot(binding.deploymentId(), revision, from, until, keys, NONE);
            snapshot = new Snapshot(binding.deploymentId(), revision, from, until, keys,
                    sign(root, snapshotBytes(unsigned)));
            head = new Head(revision, new ExternalPin(binding.deploymentId(), revision,
                    digest(snapshotBytes(snapshot)), hex(root)), measured);
        }

        List<Proof> signAll(Envelope e) throws Exception { return signAll(e,null); }

        private List<Proof> signAll(Envelope e, BeforeSignature before) throws Exception {
            var list = new ArrayList<Proof>();
            for (Purpose p : Purpose.values()) {
                if (p == Purpose.PERMIT && external != null) {
                    var plan = new PermitPlan(external.keyId(), UUID.randomUUID(), e.issuedAt(), e.expiresAt());
                    Proof issued = external.issuer().issue(e, List.copyOf(list), plan, snapshot, head.pin());
                    check(issued.purpose() == p && issued.keyId().equals(plan.keyId())
                            && issued.nonce().equals(plan.nonce()) && issued.issuedAt().equals(plan.issuedAt())
                            && issued.expiresAt().equals(plan.expiresAt()));
                    list.add(issued);
                    continue;
                }
                var proof = new Proof(p, p.name(), UUID.randomUUID(), e.issuedAt(), e.expiresAt(), NONE);
                if (p == Purpose.PERMIT && before != null) {
                    var plan = new PermitPlan(proof.keyId(),proof.nonce(),proof.issuedAt(),proof.expiresAt());
                    before.reserve(e,List.copyOf(list),plan,snapshot,head.pin());
                }
                list.add(new Proof(p, p.name(), proof.nonce(), proof.issuedAt(), proof.expiresAt(),
                        sign(signing.get(p), proofBytes(e, proof, p == Purpose.PERMIT ? list : List.of()))));
            }
            return List.copyOf(list);
        }

        boolean externalPermit() { return external != null; }

        void rotate() throws Exception {
            signing.put(Purpose.PERMIT, keys());
            publish(head.sequence() + 1, false);
        }
        void revoke() throws Exception { publish(head.sequence() + 1, true); }
        Envelope latest() {
            return new Envelope(envelope.permitId(), binding, head.pin().revision(), head.pin().snapshotDigest(),
                    envelope.issuedAt(), envelope.expiresAt());
        }
        void committed() throws Exception {
            receipt = new Receipt(binding.operationId(), envelope.permitId(), binding.tenantId(), binding.ownerId(),
                    binding.chatId(), binding.messageId(), binding.scope(), binding.requestId(),
                    permitCommitment(envelope, proofs), "LOCAL_CONTENT_MASKED");
        }

        MessageTrustGuard guard() throws Exception {
            return guard(new MessageTrustLabLedger(file, initial));
        }

        MessageTrustGuard guard(Receipts reader) throws Exception {
            return guard(new MessageTrustLabLedger(file, initial), reader);
        }

        private MessageTrustGuard guard(Ledger ledger) throws Exception {
            return guard(ledger, operation -> receipt);
        }

        private MessageTrustGuard guard(Ledger ledger, Receipts reader) throws Exception {
            return guard(ledger,reader,() -> measured);
        }

        void publishMeasurement(Heads current) {
            head = new Head(head.sequence()+1,head.pin(),current);
        }

        MessageTrustGuard guard(Receipts reader, Measurement measure) throws Exception {
            return guard(new MessageTrustLabLedger(file,initial),reader,measure);
        }

        private MessageTrustGuard guard(Ledger ledger, Receipts reader, Measurement measure) throws Exception {
            return new MessageTrustGuard(binding.deploymentId(), hex(root), hex(witness), (deployment, nonce) -> {
                String challenge = staleChallenge ? "99".repeat(32) : nonce;
                var time = clock.instant();
                var r = new Reply(head, challenge, time, time.plusSeconds(5), NONE);
                return new Reply(head, challenge, r.issuedAt(), r.expiresAt(),
                        corruptSignature ? NONE : sign(witness, r.frame()));
            }, () -> snapshot, measure, reader, ledger, clock);
        }
        boolean current() throws Exception {
            return guard().current(envelope, envelope.permitId(), binding, proofs);
        }
        boolean reserve() throws Exception {
            return guard().reserve(envelope, envelope.permitId(), binding, proofs);
        }
    }

    private static UUID id(long n) { return new UUID(0, n); }
    private static KeyPair keys() throws Exception { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
    private static String hex(KeyPair key) { return HexFormat.of().formatHex(key.getPublic().getEncoded()); }
    private static String sign(KeyPair key, byte[] frame) throws Exception {
        var sig = Signature.getInstance("Ed25519");
        sig.initSign(key.getPrivate());
        sig.update(frame);
        return HexFormat.of().formatHex(sig.sign());
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected trust decision");
    }

    private static Ledger racingLedger(Fixture fixture, boolean loseAcknowledgement) {
        var store = new MessageTrustLabLedger(fixture.file, fixture.initial);
        return new Ledger() {
            @Override public boolean retain(Head h) throws Exception { return store.retain(h); }
            @Override public boolean reserve(Head h, Burn b) throws Exception {
                check(store.reserve(h, b));
                if (loseAcknowledgement) throw new java.io.IOException();
                fixture.rotate();
                return true;
            }
            @Override public boolean reserved(Burn b) throws Exception { return store.reserved(b); }
            @Override public boolean markConfirmed(Head h, Burn b) { throw new AssertionError(); }
        };
    }

    static void run(Path directory) throws Exception {
        var f = new Fixture(directory);
        check(f.current());
        f.staleChallenge = true;
        check(!f.current());
        f.staleChallenge = false;
        f.corruptSignature = true;
        check(!f.current());
        f.corruptSignature = false;
        f.measured = new Heads(BASE.backend(), "ff".repeat(32));
        check(!f.current());
        f.measured = new Heads("ff".repeat(32), BASE.issuer());
        check(!f.current());
        f.measured = BASE;
        try (var pool = Executors.newFixedThreadPool(4)) {
            var futures = pool.invokeAll(java.util.Collections.nCopies(8,
                    (java.util.concurrent.Callable<Boolean>) f::reserve));
            int passed = 0;
            for (var future : futures) if (future.get()) passed++;
            check(passed == 1);
        }
        check(f.current() && !f.reserve());
        check(!f.guard().reconcile(f.envelope, f.proofs));
        f.committed();
        Receipt exact = f.receipt;
        check(!f.guard(operation -> { throw new java.sql.SQLException(); }).reconcile(f.envelope, f.proofs));
        check(!f.guard(operation -> new Receipt(exact.operation(), exact.permit(), exact.tenant(),
                exact.owner(), exact.chat(), exact.message(), exact.scope(), exact.request(),
                exact.commitment(), "UNKNOWN")).reconcile(f.envelope, f.proofs));
        check(!f.guard(operation -> new Receipt(exact.operation(), exact.permit(), exact.tenant(),
                exact.owner(), exact.chat(), exact.message(), exact.scope(), exact.request(),
                "00".repeat(32), exact.outcome())).reconcile(f.envelope, f.proofs));
        f.receipt = new Receipt(exact.operation(), exact.permit(), id(99), exact.owner(), exact.chat(),
                exact.message(), exact.scope(), exact.request(), exact.commitment(), exact.outcome());
        check(!f.guard().reconcile(f.envelope, f.proofs));
        f.receipt = exact;
        var prior = f.snapshot;
        f.rotate();
        check(!f.current());
        Envelope latest = f.latest();
        check(f.guard().current(latest, latest.permitId(), f.binding, f.signAll(latest)));
        check(!f.guard().reserve(latest, latest.permitId(), f.binding, f.signAll(latest)));
        check(f.guard().reconcile(f.envelope, f.proofs));
        check(f.guard().confirm(f.envelope, f.proofs));
        f.receipt = null;
        check(!f.guard().confirm(f.envelope, f.proofs));
        f.revoke();
        latest = f.latest();
        check(!f.guard().current(latest, latest.permitId(), f.binding, f.signAll(latest)));
        f.head = f.initial;
        f.snapshot = prior;
        check(!f.current());
        var other = new Fixture(directory);
        other.head = new Head(2, other.head.pin(), BASE);
        check(other.current());
        other.measured = new Heads(BASE.backend(), "55".repeat(32));
        other.head = new Head(2, other.head.pin(), other.measured);
        check(!other.current());
        Files.writeString(other.file, "torn", StandardOpenOption.APPEND);
        check(!other.current());
        Files.delete(other.file);
        check(!other.current());
        // An exception after a durable write and a simultaneous change of trust both burn the
        // attempt. Neither the old nor a new process may submit another write.
        for (boolean loseAcknowledgement : List.of(false, true)) {
            var uncertain = new Fixture(directory);
            Ledger racing = racingLedger(uncertain, loseAcknowledgement);
            check(!uncertain.guard(racing).reserve(uncertain.envelope, uncertain.envelope.permitId(),
                    uncertain.binding, uncertain.proofs));
            check(!uncertain.reserve());
            check(!uncertain.guard().reconcile(uncertain.envelope, uncertain.proofs));
        }
        var cross = new Fixture(directory);
        var ledger = new MessageTrustLabLedger(cross.file, cross.initial);
        var refs = new ArrayList<UUID>();
        for (int i = 0; i < 8; i++) refs.add(UUID.randomUUID());
        refs.set(0, cross.proofs.getFirst().nonce());
        check(ledger.reserve(cross.head, new Burn(refs, "42".repeat(32))));
        check(!cross.reserve());
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("safeai-trust-");
        try {
            run(directory);
            System.out.println("MESSAGE TRUST OFFLINE PASS: signed witness, durable lab floor, replay, recovery");
        } finally {
            try (var paths = Files.list(directory)) {
                for (Path path : paths.toList()) Files.delete(path);
            }
            Files.delete(directory);
        }
    }
}
