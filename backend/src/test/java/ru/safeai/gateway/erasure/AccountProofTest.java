// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/AccountProofTest.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class AccountProofTest {
    @Test
    void refusesProductionAndMixedCredentials() {
        var env = new org.springframework.mock.env.MockEnvironment();
        env.setActiveProfiles("prod");
        assertThrows(IllegalStateException.class, () -> new AccountLifecycleService(env));
        env.setActiveProfiles("dev","prod");
        assertThrows(IllegalStateException.class, () -> new AccountLifecycleService(env));
        env.setActiveProfiles("dev");
        assertThrows(IllegalStateException.class, () -> new AccountLifecycleService(env));
        env.setProperty("safeai.r6.isolated","true");
        assertDoesNotThrow(() -> new AccountLifecycleService(env));
        env.setProperty("safeai.r6.api-password","unused");
        env.setProperty("safeai.r6.verifier-password","unused");
        var authority = org.mockito.Mockito.mock(ErasureCaseAuthority.class);
        assertThrows(IllegalStateException.class, () -> new AccountLifecycleController(env,authority));
        assertThrows(IllegalStateException.class, () -> new AccountDecisionController(env,authority));
    }

    @Test
    void rejectsWrongActorNonceIssuerAndOldMfa() {
        var now = Instant.ofEpochSecond(200);
        var sub = UUID.randomUUID();
        var step = new AccountProof.Step("issuer",sub.toString(),"client","client","2",Set.of("pwd","otp"),
                now,now,now.plusSeconds(180),"challenge","id");
        AccountProof.validate(step,"issuer",sub,"client","challenge",now);
        assertThrows(SecurityException.class,()->AccountProof.validate(step,"issuer",sub,"client","other",now));
        assertThrows(SecurityException.class,()->AccountProof.validate(step,"issuer",UUID.randomUUID(),"client","challenge",now));
        assertThrows(SecurityException.class,()->AccountProof.validate(step,"wrong",sub,"client","challenge",now));
        assertThrows(SecurityException.class,()->AccountProof.validate(step,"issuer",sub,"client","challenge",now.plusSeconds(121)));
        assertThrows(SecurityException.class,()->AccountProof.validate(step,"issuer",sub,"client","challenge",now.minusSeconds(1)));
        for (var amr : List.of(Set.of("pwd"),Set.of("otp"),Set.of("sso"))) {
            var weak = new AccountProof.Step("issuer",sub.toString(),"client","client","2",amr,now,now,now.plusSeconds(30),"challenge","id");
            assertThrows(SecurityException.class,()->AccountProof.validate(weak,"issuer",sub,"client","challenge",now));
        }
    }

    @Test
    void verifiesDetachedTransitResponseWithPinnedKey() throws Exception {
        var gen = KeyPairGenerator.getInstance("Ed25519");
        var key = gen.generateKeyPair();
        var encoder = Base64.getEncoder();
        String pin = encoder.encodeToString(key.getPublic().getEncoded());
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        String body = "R6|operation|tenant|reviewer|nonce";
        signer.update(body.getBytes(StandardCharsets.UTF_8));
        byte[] sig = signer.sign();
        String response = "vault:v3:"+encoder.encodeToString(sig);
        assertArrayEquals(sig,AccountProof.verify(pin,3,body,response));
        assertThrows(SecurityException.class,()->AccountProof.verify(pin,4,body,response));
        assertThrows(SecurityException.class,()->AccountProof.verify(pin,3,body+"x",response));
        assertThrows(SecurityException.class,()->AccountProof.verify(pin,3,body,"vault:v3:bad"));
        String rotated = encoder.encodeToString(gen.generateKeyPair().getPublic().getEncoded());
        assertThrows(SecurityException.class,()->AccountProof.verify(rotated,3,body,response));
    }
}
