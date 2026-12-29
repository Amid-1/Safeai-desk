package ru.safeai.attestation;

import ru.safeai.attestation.IdentityBindingService.Active;
import ru.safeai.attestation.IdentityBindingService.Reference;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Policy;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

/** Offline protocol controls. Real disposable RS256 signatures, no IdP account or real credential. */
final class LiveMessageIdentityTest {
    private static final String AMR = "[\"webauthn\",\"pwd\",\"mfa\"]";
    private final KeyPair rsa;
    private final byte[] jwks;

    LiveMessageIdentityTest() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        rsa = generator.generateKeyPair();
        var key = (RSAPublicKey) rsa.getPublic();
        jwks = ("{\"keys\":[{\"kid\":\"lab\",\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\",\"n\":\""
                + unsigned(key.getModulus().toByteArray()) + "\",\"e\":\""
                + unsigned(key.getPublicExponent().toByteArray()) + "\"}]}").getBytes(StandardCharsets.US_ASCII);
    }

    private static String unsigned(byte[] bytes) {
        return StepUpOidc.urlEncode(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    String spkiDigest() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rsa.getPublic().getEncoded()));
    }

    StepUpOidc.Verified verify(UUID subject, String nonce, Instant started, Clock clock) throws Exception {
        String claims = claims(subject, nonce, started);
        return signed(claims, subject, nonce, started, clock.instant());
    }

    private static String claims(UUID subject, String nonce, Instant started) {
        long auth = started.getEpochSecond();
        return "{\"iss\":\"" + StepUpOidc.ISSUER + "\",\"aud\":\"" + StepUpOidc.CLIENT
                + "\",\"sub\":\"" + subject + "\",\"nonce\":\"" + nonce + "\",\"acr\":\"2\",\"auth_time\":"
                + auth + ",\"iat\":" + auth + ",\"exp\":" + (auth + 120) + ",\"amr\":" + AMR + "}";
    }

    private StepUpOidc.Verified signed(String body, UUID subject, String nonce, Instant start, Instant now)
            throws Exception {
        String header = "{\"alg\":\"RS256\",\"kid\":\"lab\",\"typ\":\"JWT\"}";
        String payload = StepUpOidc.urlEncode(header.getBytes(StandardCharsets.US_ASCII)) + "."
                + StepUpOidc.urlEncode(body.getBytes(StandardCharsets.US_ASCII));
        var signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(rsa.getPrivate());
        signer.update(payload.getBytes(StandardCharsets.US_ASCII));
        String jwt = payload + "." + StepUpOidc.urlEncode(signer.sign());
        return StepUpOidc.validate(jwt, jwks, subject, nonce, start, now);
    }

    @FunctionalInterface
    private interface Probe { void run() throws Exception; }

    private static void denied(Probe probe) throws Exception {
        try {
            probe.run();
            throw new AssertionError("Invalid message authentication accepted");
        } catch (IllegalArgumentException | IllegalStateException expected) {
            // Expected from the JWT verifier or the message-specific binding check.
        }
    }

    private static UUID id(int value) { return new UUID(0, value); }

    private static Policy policy(String digest, Instant from, Instant until) throws Exception {
        var attestor = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        return new Policy(id(1), StepUpOidc.ISSUER, StepUpOidc.CLIENT, 1, "12".repeat(32),
                digest, HexFormat.of().formatHex(attestor.getPublic().getEncoded()), from, until);
    }

    public static void main(String[] args) throws Exception {
        var oidc = new LiveMessageIdentityTest();
        Instant start = Instant.parse("2030-01-01T00:00:00.500Z");
        Instant now = start.plusSeconds(2);
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        String nonce = LabBrowserOidc.random();
        String digest = StepUpOidc.digest(nonce);
        var actor = new Active(new Reference(id(2), StepUpOidc.ISSUER, id(3).toString(), 1), id(4), id(5));
        String claims = claims(id(3), nonce, start);
        var valid = oidc.verify(id(3), nonce, start, clock);
        var pin = policy(oidc.spkiDigest(), start.minusSeconds(1), now.plusSeconds(120));
        var event = LiveMessageIdentity.checkedEvent(id(6), actor, digest, start, now, valid, pin);
        if (!event.event().equals(id(6)) || !event.binding().equals(id(2)) || !event.subject().equals(id(3))
                || !event.nonceDigest().equals(digest) || !event.tokenDigest().equals(valid.tokenDigest())) {
            throw new AssertionError("Event commitment changed");
        }

        for (String methods : new String[]{"[]", "[\"pwd\",\"mfa\",\"otp\"]", "[\"webauthn\",\"pwd\"]",
                "[\"webauthn\",\"pwd\",\"mfa\",\"mfa\"]", "[\"mfa\",\"pwd\",\"webauthn\",\"otp\"]"}) {
            var changed = oidc.signed(claims.replace(AMR, methods), id(3), nonce, start, now);
            denied(() -> LiveMessageIdentity.checkedEvent(id(6), actor, digest, start, now, changed, pin));
        }
        var absent = oidc.signed(claims.replace(",\"amr\":" + AMR, ""), id(3), nonce, start, now);
        denied(() -> LiveMessageIdentity.checkedEvent(id(6), actor, digest, start, now, absent, pin));
        for (String changed : new String[]{claims.replace(StepUpOidc.ISSUER, "https://invalid.example"),
                claims.replace("\"aud\":\"" + StepUpOidc.CLIENT, "\"aud\":\"other"),
                claims.replace("\"acr\":\"2\"", "\"acr\":\"1\""), claims.replace(nonce, LabBrowserOidc.random()),
                claims.replace(id(3).toString(), id(7).toString())}) {
            denied(() -> oidc.signed(changed, id(3), nonce, start, now));
        }
        var alien = oidc.verify(id(7), nonce, start, clock);
        denied(() -> LiveMessageIdentity.checkedEvent(id(6), actor, digest, start, now, alien, pin));
        denied(() -> LiveMessageIdentity.checkedEvent(id(6), actor, "ab".repeat(32), start, now, valid, pin));
        denied(() -> LiveMessageIdentity.checkedEvent(id(6), actor, digest, start.plusSeconds(1), now, valid, pin));
        denied(() -> LiveMessageIdentity.checkedEvent(id(6), actor, digest, start, valid.expiresAt(), valid, pin));
        for (var bad : new Policy[]{policy("ab".repeat(32), pin.validFrom(), pin.validUntil()),
                policy(oidc.spkiDigest(), start, pin.validUntil()),
                policy(oidc.spkiDigest(), pin.validFrom(), now)}) {
            denied(() -> LiveMessageIdentity.checkedEvent(id(6), actor, digest, start, now, valid, bad));
        }
        System.out.println("MESSAGE OIDC OFFLINE PASS: signed RS256 controls, AMR, actor, pin and expiry");
    }
}
