package ru.safeai.attestation;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

/** Fixed identity key/version, independently supplied public pin. No generic signing endpoint. */
final class LabTransitSigner {
    private static final String SIGN = "http://127.0.0.1:18200/v1/transit/sign/lab-identity";
    private final PublicKey pin;
    private final Clock clock;

    LabTransitSigner(String publicKey, Clock clock) throws Exception {
        byte[] raw = Base64.getDecoder().decode(publicKey);
        if (raw.length != 32 || !Base64.getEncoder().encodeToString(raw).equals(publicKey))
            throw new IllegalArgumentException("Expected pinned raw Ed25519 public key");
        byte[] spki = new byte[44];
        System.arraycopy(HexFormat.of().parseHex("302a300506032b6570032100"), 0, spki, 0, 12);
        System.arraycopy(raw, 0, spki, 12, 32);
        pin = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
        this.clock = java.util.Objects.requireNonNull(clock);
    }

    void signAndVerify(LabEvidence evidence, char[] token) throws Exception {
        if (token == null || token.length < 8 || token.length > 1024) throw new IllegalArgumentException("Missing scoped token");
        if (!fresh(evidence)) throw new IllegalStateException("Signature window expired");
        byte[] bytes = evidence.bytes();
        String body = "{\"input\":\"" + Base64.getEncoder().encodeToString(bytes) + "\",\"key_version\":1}";
        Map<?, ?> response = StrictJson.object(LabHttp.exchange(SIGN, body, "application/json", new String(token)));
        if (!(response.get("data") instanceof Map<?, ?> data) || !(data.get("signature") instanceof String value)
            || !verify(evidence, value) || !fresh(evidence)) throw new IllegalStateException("External signature rejected");
    }

    boolean verify(LabEvidence evidence, String signature) throws Exception {
        if (signature == null || !signature.startsWith("vault:v1:")) return false;
        String encoded = signature.substring("vault:v1:".length());
        byte[] value = Base64.getDecoder().decode(encoded);
        if (value.length != 64 || !Base64.getEncoder().encodeToString(value).equals(encoded)) return false;
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(pin);
        verifier.update(evidence.bytes());
        return verifier.verify(value);
    }

    private boolean fresh(LabEvidence evidence) {
        var now = clock.instant();
        return !now.isBefore(evidence.signedAt()) && now.isBefore(evidence.consumed().consumedAt().plusSeconds(15));
    }
}
