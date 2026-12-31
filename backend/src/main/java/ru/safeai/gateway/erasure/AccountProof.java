// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/AccountProof.java
package ru.safeai.gateway.erasure;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;

/** Проверка повторной аутентификации и ответа Transit до записи решения. */
final class AccountProof {
    private AccountProof() {}

    record Step(String issuer, String subject, String audience, String client, String acr,
                Set<String> methods, Instant authenticated, Instant issued, Instant expires,
                String nonce, String id) {}

    static void validate(Step step, String issuer, UUID subject, String audience,
                         String challenge, Instant now) {
        if (!issuer.equals(step.issuer()) || !subject.toString().equals(step.subject())
                || !audience.equals(step.audience()) || !audience.equals(step.client())
                || !"2".equals(step.acr()) || step.methods() == null
                || !step.methods().contains("pwd")
                || !(step.methods().contains("otp") || step.methods().contains("webauthn"))
                || step.authenticated() == null || step.issued() == null || step.expires() == null
                || step.authenticated().isBefore(now.minusSeconds(120))
                || step.authenticated().isAfter(step.issued()) || step.issued().isAfter(now)
                || !step.expires().isAfter(now) || !challenge.equals(step.nonce())
                || step.id() == null || !step.id().matches("[A-Za-z0-9._:-]{1,160}")) {
            throw new SecurityException("R6_STEP_UP");
        }
    }

    static byte[] verify(String pin, int version, String payload, String response) {
        String prefix = "vault:v" + version + ":";
        if (version < 1 || response == null || !response.startsWith(prefix))
            throw new SecurityException("R6_KEY_VERSION");
        try {
            var decoder = Base64.getDecoder();
            byte[] signature = decoder.decode(response.substring(prefix.length()));
            var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(decoder.decode(pin)));
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(payload.getBytes(StandardCharsets.UTF_8));
            if (signature.length == 64 && verifier.verify(signature)) return signature;
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new SecurityException("R6_SIGNATURE", failure);
        }
        throw new SecurityException("R6_SIGNATURE");
    }
}
