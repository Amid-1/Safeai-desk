package ru.safeai.attestation;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Fixed local Keycloak profile. ACR is meaningful only after the realm policy is reviewed. */
final class StepUpOidc {
    static final String ISSUER = IdentityBindingService.LAB_ISSUER;
    static final String CLIENT = "safeai-erasure-lab";
    private StepUpOidc() { }

    // Constructor private: only this verifier can make a verified event in this process.
    static final class Verified {
        private final UUID subject;
        private final String nonceDigest;
        private final Instant authenticatedAt;
        private final String tokenDigest;
        private final String keyId;
        private final String keySha256;
        private final List<String> authenticationMethods;
        private final Instant issuedAt;
        private final Instant expiresAt;
        private Verified(UUID subject, String nonceDigest, Instant authenticatedAt, String tokenDigest,
                         String keyId, String keySha256, List<String> authenticationMethods,
                         Instant issuedAt, Instant expiresAt) {
            this.subject = subject;
            this.nonceDigest = nonceDigest;
            this.authenticatedAt = authenticatedAt;
            this.tokenDigest = tokenDigest;
            this.keyId = keyId;
            this.keySha256 = keySha256;
            this.authenticationMethods = List.copyOf(authenticationMethods);
            this.issuedAt = issuedAt;
            this.expiresAt = expiresAt;
        }
        UUID subject() { return subject; }
        String nonceDigest() { return nonceDigest; }
        Instant authenticatedAt() { return authenticatedAt; }
        String tokenDigest() { return tokenDigest; }
        String keyId() { return keyId; }
        String keySha256() { return keySha256; }
        List<String> authenticationMethods() { return authenticationMethods; }
        Instant issuedAt() { return issuedAt; }
        Instant expiresAt() { return expiresAt; }
    }

    static Verified validate(String token, byte[] jwks, UUID subject, String nonce,
                             Instant started, Instant now) throws Exception {
        require(token != null && token.length() < 32768 && nonce != null
            && nonce.matches("[A-Za-z0-9_-]{43}") && subject != null && !subject.equals(new UUID(0, 0)));
        require(!now.isBefore(started) && now.isBefore(started.plusSeconds(120)));
        String[] parts = token.split("\\.", -1);
        require(parts.length == 3);
        Map<?, ?> header = StrictJson.object(urlDecode(parts[0]));
        Map<?, ?> claims = StrictJson.object(urlDecode(parts[1]));
        require("RS256".equals(header.get("alg")) && header.get("kid") instanceof String);
        String kid = (String) header.get("kid");
        require(kid.matches("[A-Za-z0-9_-]{1,128}"));
        for (String forbidden : List.of("jku", "jwk", "x5u", "crit", "b64", "x5c"))
            require(!header.containsKey(forbidden));
        require(!header.containsKey("typ") || "JWT".equals(header.get("typ")));
        Object keysObject = StrictJson.object(jwks).get("keys");
        require(keysObject instanceof List<?>);
        Map<?, ?> key = null;
        for (Object item : (List<?>) keysObject) {
            require(item instanceof Map<?, ?>);
            Map<?, ?> candidate = (Map<?, ?>) item;
            if (kid.equals(candidate.get("kid"))) {
                require(key == null);
                key = candidate;
            }
        }
        require(key != null && "RSA".equals(key.get("kty")) && "RS256".equals(key.get("alg"))
            && "sig".equals(key.get("use")));
        BigInteger n = new BigInteger(1, urlDecode((String) key.get("n")));
        BigInteger e = new BigInteger(1, urlDecode((String) key.get("e")));
        require(n.bitLength() >= 2048 && n.bitLength() <= 8192 && e.equals(BigInteger.valueOf(65537)));
        var rsa = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e));
        var verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(rsa);
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        require(verifier.verify(urlDecode(parts[2])));
        require(ISSUER.equals(claims.get("iss")) && subject.toString().equals(claims.get("sub")));
        require(CLIENT.equals(claims.get("aud")) || List.of(CLIENT).equals(claims.get("aud")));
        require(!claims.containsKey("azp") || CLIENT.equals(claims.get("azp")));
        require(nonce.equals(claims.get("nonce")) && "2".equals(claims.get("acr")));
        long auth = number(claims, "auth_time");
        long issued = number(claims, "iat");
        long expires = number(claims, "exp");
        long current = now.getEpochSecond();
        require(auth >= started.getEpochSecond() && auth <= issued && issued <= current
            && current < expires && expires <= Math.addExact(issued, 300)
            && current - auth <= 120);
        if (claims.containsKey("nbf")) require(number(claims, "nbf") <= current);
        // Preserve the historical diagnostic outcome. Only the V2 strict
        // policy path interprets signed AMR and the actual verifying SPKI.
        return new Verified(subject, digest(nonce), Instant.ofEpochSecond(auth), digest(token), kid,
            java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rsa.getEncoded())),
            methods(claims.get("amr")), Instant.ofEpochSecond(issued), Instant.ofEpochSecond(expires));
    }

    static String digest(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(text.getBytes(StandardCharsets.US_ASCII)));
    }

    static String urlEncode(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }

    private static byte[] urlDecode(String value) {
        require(value != null && value.matches("[A-Za-z0-9_-]+"));
        byte[] bytes = Base64.getUrlDecoder().decode(value);
        require(urlEncode(bytes).equals(value));
        return bytes;
    }

    private static List<String> methods(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > 8) return List.of();
        var result = new java.util.TreeSet<String>();
        for (Object method : list) {
            if (!(method instanceof String text) || !text.matches("[A-Za-z0-9._-]{1,32}") || !result.add(text))
                return List.of();
        }
        return List.copyOf(result);
    }

    private static long number(Map<?, ?> map, String name) {
        Object value = map.get(name);
        require(value instanceof Long);
        return (Long) value;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("OIDC validation denied");
    }
}
