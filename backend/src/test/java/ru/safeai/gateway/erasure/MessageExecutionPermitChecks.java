package ru.safeai.gateway.erasure;

import java.lang.reflect.RecordComponent;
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

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** Real Ed25519 fixtures, also executable without Maven. No external credentials. */
final class MessageExecutionPermitChecks {
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final String EMPTY_SIGNATURE = "00".repeat(64);
    private static final String A = "11".repeat(32);
    private static final String B = "22".repeat(32);
    private static final String C = "33".repeat(32);
    private int checks;

    private static final class Fixture {
        final KeyPair root;
        final EnumMap<Purpose, KeyPair> signing = new EnumMap<>(Purpose.class);
        final Binding binding = new Binding(id(1), id(2), id(3), id(4), id(5), id(6), id(7), id(8),
                Scope.MESSAGE_CONTENT, id(9), id(10), new Versions(1,2,3,4,5,6,7,8,9,10), A,B,C);
        final Snapshot snapshot;
        final ExternalPin pin;
        final Envelope envelope;
        final List<Proof> proofs;

        Fixture() throws Exception {
            var generator = KeyPairGenerator.getInstance("Ed25519");
            root = generator.generateKeyPair();
            var keys = new ArrayList<TrustedKey>();
            for (Purpose purpose : Purpose.values()) {
                var pair = generator.generateKeyPair();
                signing.put(purpose, pair);
                keys.add(new TrustedKey(purpose, purpose.name(), hex(pair), NOW.minusSeconds(600),
                        NOW.plusSeconds(600), false));
            }
            snapshot = signedSnapshot(keys, 5);
            pin = pin(snapshot, root);
            envelope = new Envelope(id(11), binding, snapshot.revision(), pin.snapshotDigest(),
                    NOW.minusSeconds(1), NOW.plusSeconds(60));
            proofs = signAll(envelope);
        }

        Snapshot signedSnapshot(List<TrustedKey> keys, long revision) throws Exception {
            var unsigned = new Snapshot(binding.deploymentId(), revision, NOW.minusSeconds(600),
                    NOW.plusSeconds(600), keys, EMPTY_SIGNATURE);
            return new Snapshot(unsigned.deploymentId(), revision, unsigned.issuedAt(), unsigned.expiresAt(), keys,
                    sign(root, snapshotBytes(unsigned)));
        }

        List<Proof> signAll(Envelope e) throws Exception {
            var list = new ArrayList<Proof>();
            for (Purpose purpose : Purpose.values()) {
                list.add(signProof(e, purpose, id(20 + purpose.ordinal()),
                        purpose == Purpose.PERMIT ? list : List.of()));
            }
            return List.copyOf(list);
        }

        Proof signProof(Envelope e, Purpose purpose, UUID nonce, List<Proof> evidence) throws Exception {
            var placeholder = new Proof(purpose, purpose.name(), nonce, e.issuedAt(), e.expiresAt(), EMPTY_SIGNATURE);
            return new Proof(purpose, placeholder.keyId(), nonce, placeholder.issuedAt(), placeholder.expiresAt(),
                    sign(signing.get(purpose), proofBytes(e, placeholder, evidence)));
        }

        Result verify(Envelope e, UUID permit, Binding expected, Snapshot s, ExternalPin p, List<Proof> values,
                      Instant now) {
            return new MessageExecutionPermitVerifier(Clock.fixed(now, ZoneOffset.UTC))
                    .verify(e, permit, expected, s, p, values);
        }

        Result verify(List<Proof> values) {
            return verify(envelope, envelope.permitId(), binding, snapshot, pin, values, NOW);
        }
    }

    private static UUID id(long number) { return new UUID(0, number); }

    private static String hex(KeyPair key) { return HexFormat.of().formatHex(key.getPublic().getEncoded()); }

    private static String sign(KeyPair key, byte[] bytes) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(key.getPrivate());
        signature.update(bytes);
        return HexFormat.of().formatHex(signature.sign());
    }

    private static ExternalPin pin(Snapshot s, KeyPair root) throws Exception {
        return new ExternalPin(s.deploymentId(), s.revision(), digest(snapshotBytes(s)), hex(root));
    }

    private void check(String label, boolean ok) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    private void denied(String label, Result result) { check(label, result == Result.DENIED); }

    private static List<Proof> replace(List<Proof> source, int index, Proof value) {
        var result = new ArrayList<>(source);
        result.set(index, value);
        return result;
    }

    // Exercise every binding component without silently missing newly added record fields.
    private static <T extends Record> T with(Class<T> type, T original, String name, Object value) throws Exception {
        RecordComponent[] components = type.getRecordComponents();
        var types = new Class<?>[components.length];
        var args = new Object[components.length];
        boolean found = false;
        for (int i = 0; i < components.length; i++) {
            var component = components[i];
            types[i] = component.getType();
            if (component.getName().equals(name)) {
                args[i] = value;
                found = true;
            } else {
                args[i] = component.getAccessor().invoke(original);
            }
        }
        if (!found) throw new AssertionError("Unknown record field: " + name);
        return type.getDeclaredConstructor(types).newInstance(args);
    }

    private void run() throws Exception {
        var f = new Fixture();
        var e = f.envelope;
        check("valid envelope only", f.verify(f.proofs) == Result.VERIFIED_ENVELOPE_ONLY);
        check("proof order cannot change canonical bytes", f.verify(f.proofs.reversed()) == Result.VERIFIED_ENVELOPE_ONLY);
        String commitment = permitCommitment(e, f.proofs);
        check("commitment is SHA-256", commitment.matches("[0-9a-f]{64}"));
        check("canonical commitment independent of list order", commitment.equals(permitCommitment(e, f.proofs.reversed())));
        check("signature included in commitment", !commitment.equals(permitCommitment(e,
                replace(f.proofs, 3, with(Proof.class, f.proofs.getLast(), "signature", EMPTY_SIGNATURE)))));
        check("previous evidence included in commitment", !commitment.equals(permitCommitment(e,
                replace(f.proofs, 0, with(Proof.class, f.proofs.getFirst(), "signature", EMPTY_SIGNATURE)))));
        try {
            new Envelope(e.permitId(), e.binding(), e.trustRevision(), e.trustDigest(),
                    e.issuedAt().plusNanos(1), e.expiresAt());
            check("sub-microsecond timestamps cannot be stored exactly", false);
        } catch (IllegalArgumentException expected) {
            check("sub-microsecond timestamps cannot be stored exactly", true);
        }
        denied("no proofs", f.verify(List.of()));
        denied("duplicate purpose", f.verify(replace(f.proofs, 1, f.proofs.getFirst())));
        denied("missing proof", f.verify(f.proofs.subList(0, 3)));
        denied("bad signature", f.verify(replace(f.proofs, 0,
                with(Proof.class, f.proofs.getFirst(), "signature", EMPTY_SIGNATURE))));
        denied("foreign permit", f.verify(e, id(99), f.binding, f.snapshot, f.pin, f.proofs, NOW));
        denied("wrong key id", f.verify(replace(f.proofs, 0,
                with(Proof.class, f.proofs.getFirst(), "keyId", "foreign"))));
        denied("expired", f.verify(e, e.permitId(), f.binding, f.snapshot, f.pin, f.proofs, e.expiresAt()));
        denied("not yet issued", f.verify(e, e.permitId(), f.binding, f.snapshot, f.pin, f.proofs,
                e.issuedAt().minusNanos(1)));
        denied("wrong root", f.verify(e, e.permitId(), f.binding, f.snapshot,
                pin(f.snapshot, KeyPairGenerator.getInstance("Ed25519").generateKeyPair()), f.proofs, NOW));
        denied("wrong trust digest", f.verify(e, e.permitId(), f.binding, f.snapshot,
                with(ExternalPin.class, f.pin, "snapshotDigest", C), f.proofs, NOW));
        denied("wrong root signature", f.verify(e, e.permitId(), f.binding,
                with(Snapshot.class, f.snapshot, "rootSignature", EMPTY_SIGNATURE), f.pin, f.proofs, NOW));
        var newer = f.signedSnapshot(f.snapshot.keys(), 6);
        denied("old trust against new external pin", f.verify(e, e.permitId(), f.binding, f.snapshot,
                pin(newer, f.root), f.proofs, NOW));
        denied("different deployment pin", f.verify(e, e.permitId(), f.binding, f.snapshot,
                with(ExternalPin.class, f.pin, "deploymentId", id(99)), f.proofs, NOW));
        denied("no trusted state", f.verify(e, e.permitId(), f.binding, f.snapshot, null, f.proofs, NOW));

        // New proof signed with the legitimate key and unchanged envelope:
        // the final signature must bind the actual previous proof, not just its purpose.
        var swapped = f.signProof(e, Purpose.IDENTITY, id(99), List.of());
        denied("independently valid proof substituted", f.verify(replace(f.proofs, 0, swapped)));
        var evidence = new ArrayList<>(f.proofs.subList(0, 3));
        evidence.set(1, f.signProof(e, Purpose.MANIFEST, evidence.getFirst().nonce(), List.of()));
        evidence.add(f.signProof(e, Purpose.PERMIT, id(23), evidence));
        denied("duplicate signed nonce", f.verify(evidence));

        // Every field must affect verification even when the expected binding is
        // also changed to match the tampered envelope (signature must fail).
        for (RecordComponent component : Binding.class.getRecordComponents()) {
            String name = component.getName();
            Object value = switch (name) {
                case "scope" -> Scope.AI_RESPONSE_CONTENT;
                case "versions" -> new Versions(2,2,3,4,5,6,7,8,9,10);
                case "intakeDigest", "manifestDigest", "evidenceDigest" -> "44".repeat(32);
                default -> id(99);
            };
            var changed = with(Binding.class, f.binding, name, value);
            var modified = with(Envelope.class, e, "binding", changed);
            denied("expected binding mismatch: " + name,
                    f.verify(e, e.permitId(), changed, f.snapshot, f.pin, f.proofs, NOW));
            denied("signed binding mismatch: " + name,
                    f.verify(modified, e.permitId(), changed, f.snapshot, f.pin, f.proofs, NOW));
        }
        for (RecordComponent component : Versions.class.getRecordComponents()) {
            var changed = with(Binding.class, f.binding, "versions",
                    with(Versions.class, f.binding.versions(), component.getName(), 99L));
            denied("signed version mismatch: " + component.getName(),
                    f.verify(with(Envelope.class, e, "binding", changed), e.permitId(), changed,
                            f.snapshot, f.pin, f.proofs, NOW));
        }
        // Real signatures for the changed trust snapshot, envelope and all proof purposes.
        for (String scenario : List.of("revoked", "shared key", "root as key", "future key", "expired key")) {
            var keys = new ArrayList<>(f.snapshot.keys());
            TrustedKey key = keys.getFirst();
            key = switch (scenario) {
                case "revoked" -> with(TrustedKey.class, key, "revoked", true);
                case "shared key" -> with(TrustedKey.class, key, "publicKeyHex", keys.get(1).publicKeyHex());
                case "root as key" -> with(TrustedKey.class, key, "publicKeyHex", hex(f.root));
                case "future key" -> with(TrustedKey.class, key, "validFrom", NOW.plusSeconds(5));
                default -> with(TrustedKey.class, key, "validUntil", NOW.plusSeconds(5));
            };
            keys.set(0, key);
            Snapshot snapshot = f.signedSnapshot(keys, 5);
            ExternalPin current = pin(snapshot, f.root);
            Envelope updated = with(Envelope.class, e, "trustDigest", current.snapshotDigest());
            KeyPair original = f.signing.get(Purpose.IDENTITY);
            try {
                if (scenario.equals("shared key")) {
                    f.signing.put(Purpose.IDENTITY, f.signing.get(Purpose.MANIFEST));
                } else if (scenario.equals("root as key")) {
                    f.signing.put(Purpose.IDENTITY, f.root);
                }
                denied(scenario, f.verify(updated, updated.permitId(), f.binding, snapshot, current,
                        f.signAll(updated), NOW));
            } finally {
                f.signing.put(Purpose.IDENTITY, original);
            }
        }
        // Even a legitimately signed full-chat frame must fail under this domain.
        var first = f.proofs.getFirst();
        byte[] messageFrame = proofBytes(e, first, List.of());
        byte[] otherDomain = "SAFEAI_CHAT_EXECUTION_PERMIT_CHALLENGE_BOUND_V2".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var foreign = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.DataOutputStream(foreign)) {
            out.writeShort(otherDomain.length);
            out.write(otherDomain);
            int header = 2 + "SAFEAI_MESSAGE_ERASURE_CANDIDATE_V1".length();
            out.write(messageFrame, header, messageFrame.length - header);
        }
        denied("cross-domain substitution", f.verify(replace(f.proofs, 0,
                with(Proof.class, first, "signature", sign(f.signing.get(Purpose.IDENTITY), foreign.toByteArray())))));
        // A valid envelope deliberately verifies twice; replay prevention belongs
        // to the transactional admission consumer, not this stateless verifier.
        check("no claim of replay consumption", f.verify(f.proofs) == Result.VERIFIED_ENVELOPE_ONLY);
    }

    static int runAll() throws Exception {
        var suite = new MessageExecutionPermitChecks();
        suite.run();
        return suite.checks;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("MESSAGE PERMIT CANDIDATE OFFLINE PASS: " + runAll()
                + " checks; verified envelope only; no admission or execution");
    }
}
