package ru.safeai.attestation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** Synthetic identities and source observations; real Ed25519; no data or permit exported. */
public final class LabMessagePermitIssuerTest {
    private static final String EMPTY = "00".repeat(64);
    private static final Clock CLOCK = Clock.systemUTC();

    private static String sign(KeyPair key, byte[] bytes) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(key.getPrivate());
        signature.update(bytes);
        return HexFormat.of().formatHex(signature.sign());
    }

    private static String hex(PublicKey key) {
        return HexFormat.of().formatHex(key.getEncoded());
    }

    record Fixture(Envelope envelope, PermitPlan plan, List<Proof> evidence,
                           LabMessagePermitIssuer.Observation source) {
        static Fixture create(PublicKey finalKey, Scope scope, UUID sharedNonce) throws Exception {
            var generator = KeyPairGenerator.getInstance("Ed25519");
            KeyPair root = generator.generateKeyPair();
            Instant now = CLOCK.instant().truncatedTo(ChronoUnit.MICROS);
            Binding binding = new Binding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID(), scope, UUID.randomUUID(), UUID.randomUUID(),
                    new Versions(1,2,3,4,5,6,7,8,9,10),
                    digest(new byte[]{1}), digest(new byte[]{2}), digest(new byte[]{3}));
            var keys = new ArrayList<TrustedKey>();
            var pairs = new java.util.EnumMap<Purpose, KeyPair>(Purpose.class);
            for (Purpose purpose : Purpose.values()) {
                if (purpose != Purpose.PERMIT) pairs.put(purpose, generator.generateKeyPair());
                keys.add(new TrustedKey(purpose, purpose == Purpose.PERMIT ? LabMessagePermitTransit.KEY : purpose.name(),
                        hex(purpose == Purpose.PERMIT ? finalKey : pairs.get(purpose).getPublic()),
                        now.minusSeconds(30), now.plusSeconds(180), false));
            }
            var unsigned = new Snapshot(binding.deploymentId(), 1, now.minusSeconds(30),
                    now.plusSeconds(180), keys, EMPTY);
            var snapshot = new Snapshot(unsigned.deploymentId(), unsigned.revision(), unsigned.issuedAt(),
                    unsigned.expiresAt(), keys, sign(root, snapshotBytes(unsigned)));
            var pin = new ExternalPin(binding.deploymentId(), 1, digest(snapshotBytes(snapshot)), hex(root.getPublic()));
            var envelope = new Envelope(UUID.randomUUID(), binding, 1, pin.snapshotDigest(),
                    now, now.plusSeconds(60));
            var evidence = new ArrayList<Proof>();
            for (Purpose purpose : List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION)) {
                UUID nonce = purpose == Purpose.IDENTITY && sharedNonce != null ? sharedNonce : UUID.randomUUID();
                var placeholder = new Proof(purpose, purpose.name(), nonce, now, envelope.expiresAt(), EMPTY);
                evidence.add(new Proof(purpose, purpose.name(), nonce, now, envelope.expiresAt(),
                        sign(pairs.get(purpose), proofBytes(envelope, placeholder, List.of()))));
            }
            var plan = new PermitPlan(LabMessagePermitTransit.KEY, UUID.randomUUID(), now, envelope.expiresAt());
            return new Fixture(envelope, plan, List.copyOf(evidence),
                    new LabMessagePermitIssuer.Observation(envelope.permitId(), binding, snapshot, pin,
                            now.plusSeconds(15)));
        }
        LabMessagePermitIssuer.Source reader() {
            return operation -> {
                check(operation.equals(source.binding().operationId()), "source operation");
                return source;
            };
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }

    private static Path ledger(Path root, String name) throws IOException {
        Path file = Files.createFile(root.resolve(name), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, LabMessagePermitJournal.HEADER, StandardCharsets.US_ASCII);
        return file;
    }

    private static LabMessagePermitIssuer issuer(Fixture f, Path file, LabMessagePermitIssuer.Signer signer) {
        return new LabMessagePermitIssuer(CLOCK, f.reader(), new LabMessagePermitJournal(file), signer);
    }

    static void assertVerified(Fixture f, LabMessagePermitIssuer.Candidate candidate) throws Exception {
        check(candidate.envelope().equals(f.envelope), "exact envelope");
        check(new ru.safeai.gateway.erasure.MessageExecutionPermitVerifier(CLOCK).verify(candidate.envelope(),
                f.source.permitId(), f.source.binding(), f.source.snapshot(), f.source.pin(), candidate.proofs())
                == Result.VERIFIED_ENVELOPE_ONLY, "independent verify");
        check(candidate.commitment().equals(permitCommitment(candidate.envelope(), candidate.proofs())),
                "commitment exact");
        check(java.util.Arrays.equals(permitFrame(f.envelope, f.plan, f.evidence),
                proofBytes(f.envelope, candidate.proofs().getLast(), f.evidence)), "canonical frame unchanged");
    }

    private static void offline(Path root) throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var calls = new AtomicInteger();
        LabMessagePermitIssuer.Signer signer = (e, p, a) -> {
            calls.incrementAndGet();
            return sign(key, permitFrame(e, p, a));
        };
        var fixture = Fixture.create(key.getPublic(), Scope.MESSAGE_CONTENT, null);
        Path successful = ledger(root, "successful");
        var candidate = issuer(fixture, successful, signer)
                .issue(fixture.envelope, fixture.plan, fixture.evidence).orElseThrow();
        assertVerified(fixture, candidate);
        check(Files.readString(successful).contains("|VERIFIED|" + candidate.commitment()), "durable outcome");
        check(issuer(fixture, successful, signer).issue(fixture.envelope, fixture.plan, fixture.evidence)
                .isEmpty() && calls.get() == 1, "fresh issuer replay");
        // Cross-purpose reuse of a nonce from another operation is denied before KMS.
        var collision = Fixture.create(key.getPublic(), Scope.AI_RESPONSE_CONTENT, fixture.plan.nonce());
        check(issuer(collision, successful, signer).issue(collision.envelope, collision.plan, collision.evidence)
                .isEmpty() && calls.get() == 1, "cross-purpose replay");

        Path invalid = ledger(root, "invalid-evidence");
        var broken = new ArrayList<>(fixture.evidence);
        var first = broken.getFirst();
        broken.set(0, new Proof(first.purpose(), first.keyId(), first.nonce(), first.issuedAt(),
                first.expiresAt(), EMPTY));
        check(issuer(fixture, invalid, signer).issue(fixture.envelope, fixture.plan, broken).isEmpty()
                && calls.get() == 1 && Files.readString(invalid).equals(LabMessagePermitJournal.HEADER),
                "bad evidence before reservation");
        check(issuer(fixture, invalid, signer).issue(fixture.envelope, fixture.plan, fixture.evidence.subList(0, 2))
                .isEmpty() && calls.get() == 1, "missing proof");
        var wrong = new PermitPlan("wrong-purpose-key", fixture.plan.nonce(), fixture.plan.issuedAt(),
                fixture.plan.expiresAt());
        check(issuer(fixture, invalid, signer).issue(fixture.envelope, wrong, fixture.evidence)
                .isEmpty() && calls.get() == 1, "wrong final key");

        for (int changedAt : List.of(2, 3, 4)) {
            var f = Fixture.create(key.getPublic(), Scope.MESSAGE_CONTENT, null);
            Path file = ledger(root, "drift-" + changedAt);
            var reads = new AtomicInteger();
            var before = calls.get();
            LabMessagePermitIssuer.Source source = operation -> {
                var old = f.source;
                if (reads.incrementAndGet() < changedAt) return old;
                var stale = new ExternalPin(old.pin().deploymentId(), old.pin().revision() + 1,
                        old.pin().snapshotDigest(), old.pin().rootPublicKeyHex());
                return new LabMessagePermitIssuer.Observation(old.permitId(), old.binding(), old.snapshot(),
                        stale, old.deadline());
            };
            var result = new LabMessagePermitIssuer(CLOCK, source, new LabMessagePermitJournal(file), signer)
                    .issue(f.envelope, f.plan, f.evidence);
            check(result.isEmpty(), "changed trust no candidate");
            check(calls.get() == before + (changedAt == 2 ? 0 : 1), "changed trust contact count");
            check(issuer(f, file, signer).issue(f.envelope, f.plan, f.evidence).isEmpty(), "changed trust burned attempt");
        }

        for (boolean lost : List.of(false, true)) {
            var f = Fixture.create(key.getPublic(), Scope.MESSAGE_CONTENT, null);
            Path file = ledger(root, lost ? "lost" : "bad-signature");
            int before = calls.get();
            LabMessagePermitIssuer.Signer bad = (e, p, a) -> {
                calls.incrementAndGet();
                if (lost) throw new IOException("Synthetic lost result");
                return EMPTY;
            };
            check(issuer(f, file, bad).issue(f.envelope, f.plan, f.evidence).isEmpty(), "no bad candidate");
            check(Files.readString(file).contains("|UNKNOWN|-"), "uncertain outcome burned");
            check(issuer(f, file, signer).issue(f.envelope, f.plan, f.evidence).isEmpty()
                    && calls.get() == before + 1, "no retry after KMS uncertainty");
        }
        int before = calls.get();
        Path corrupt = ledger(root, "corrupt");
        Files.writeString(corrupt, "START|partial", StandardOpenOption.APPEND);
        check(issuer(fixture, corrupt, signer).issue(fixture.envelope, fixture.plan, fixture.evidence)
                .isEmpty() && calls.get() == before, "truncated ledger blocks");
        check(issuer(fixture, root.resolve("missing"), signer)
                .issue(fixture.envelope, fixture.plan, fixture.evidence).isEmpty() && calls.get() == before,
                "missing ledger not recreated");

        // Crash after durable START: no terminal record does not permit retry.
        Path pending = ledger(root, "incomplete");
        var refs = new ArrayList<>(List.of(fixture.envelope.permitId(), fixture.envelope.binding().operationId(),
                fixture.envelope.binding().requestId(), fixture.plan.nonce()));
        fixture.evidence.forEach(proof -> refs.add(proof.nonce()));
        check(new LabMessagePermitJournal(pending).reserve(new LabMessagePermitJournal.Attempt(refs,
                digest(permitFrame(fixture.envelope, fixture.plan, fixture.evidence)))), "reserve incomplete");
        check(issuer(fixture, pending, signer).issue(fixture.envelope, fixture.plan, fixture.evidence)
                .isEmpty() && calls.get() == before, "incomplete START burned");

        var f = Fixture.create(key.getPublic(), Scope.AI_RESPONSE_CONTENT, null);
        Path concurrent = ledger(root, "concurrent");
        var ready = new CountDownLatch(8);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 8; i++) futures.add(pool.submit(() -> {
                ready.countDown();
                if (!go.await(5, TimeUnit.SECONDS)) throw new IOException("Barrier timeout");
                return issuer(f, concurrent, signer).issue(f.envelope, f.plan, f.evidence).isPresent();
            }));
            check(ready.await(5, TimeUnit.SECONDS), "all contenders ready");
            go.countDown();
            int accepted = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) accepted++;
            check(accepted == 1 && calls.get() == before + 1, "concurrent replay");
        }
        // Also require successful AI_RESPONSE_CONTENT signing outside lock contention.
        var response = Fixture.create(key.getPublic(), Scope.AI_RESPONSE_CONTENT, null);
        assertVerified(response, issuer(response, ledger(root, "response"), signer)
                .issue(response.envelope, response.plan, response.evidence).orElseThrow());
        System.out.println("MESSAGE PERMIT LAB OFFLINE PASS: real Ed25519; fail-closed local replay ledger; no released PERMIT");
    }

    private static void live(Path root, int port, String pin) throws Exception {
        byte[] raw = System.in.readNBytes(1025);
        check(raw.length <= 1024, "token limit");
        var publicKey = LabEd25519.pinnedKey(pin);
        var transit = new LabMessagePermitTransit(port, new String(raw, StandardCharsets.US_ASCII), publicKey);
        java.util.Arrays.fill(raw, (byte) 0);
        var f = Fixture.create(publicKey, Scope.MESSAGE_CONTENT, null);
        Path file = ledger(root, "live");
        var candidate = issuer(f, file, transit).issue(f.envelope, f.plan, f.evidence).orElseThrow();
        assertVerified(f, candidate);
        check(issuer(f, file, (e,p,a) -> { throw new AssertionError("Replay reached KMS"); })
                .issue(f.envelope, f.plan, f.evidence).isEmpty(), "live replay denied");
        System.out.println("MESSAGE PERMIT LAB LIVE PASS: isolated OpenBao key; signed envelope; local replay barrier; no released PERMIT");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("safeai-message-permit-lab-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            if (args.length == 0) offline(root);
            else if (args.length == 3 && args[0].equals("live")) live(root, Integer.parseInt(args[1]), args[2]);
            else throw new IllegalArgumentException("Invalid lab invocation");
        } finally {
            try (var files = Files.list(root)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(root);
        }
    }
}
