package ru.safeai.attestation;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/** Shared encoding and verification only. Signing endpoints and domains remain separate. */
final class LabEd25519 {
    private LabEd25519() { }

    static PublicKey pinnedKey(String encoded) throws Exception {
        if (encoded == null || encoded.length() != 44) {
            throw new IllegalArgumentException("Invalid pinned key");
        }
        byte[] raw = Base64.getDecoder().decode(encoded);
        if (raw.length != 32 || !Base64.getEncoder().encodeToString(raw).equals(encoded)) {
            throw new IllegalArgumentException("Invalid pinned key");
        }
        byte[] spki = Arrays.copyOf(HexFormat.of().parseHex("302a300506032b6570032100"), 44);
        System.arraycopy(raw, 0, spki, 12, 32);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
    }

    static boolean verify(PublicKey pin, byte[] bytes, String signature) throws Exception {
        if (signature == null || signature.length() != 97 || !signature.startsWith("vault:v1:")) {
            return false;
        }
        byte[] value;
        String encoded = signature.substring("vault:v1:".length());
        try {
            value = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        if (value.length != 64 || !Base64.getEncoder().encodeToString(value).equals(encoded)) return false;
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(pin);
        verifier.update(bytes);
        try {
            return verifier.verify(value);
        } catch (java.security.SignatureException invalid) {
            return false;
        }
    }

    static String requestBody(byte[] bytes) {
        return "{\"input\":\"" + Base64.getEncoder().encodeToString(bytes) + "\",\"key_version\":1}";
    }
}
