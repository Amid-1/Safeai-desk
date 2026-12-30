// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/knowledge/service/KnowledgePermitTest.java
package ru.safeai.gateway.knowledge.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;

class KnowledgePermitTest {
    @Test
    void bindsBothScopesEveryFieldClockAndPinnedKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        var signer = generator.generateKeyPair();
        var key = Base64.getEncoder().encodeToString(signer.getPublic().getEncoded());
        var wrong = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
        for (UUID doc : new UUID[]{null, UUID.randomUUID()}) {
            var p = new KnowledgePermit(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                    doc, UUID.randomUUID(), 3L, UUID.randomUUID());
            String body = String.join("|", "SAFEAI-KNOWLEDGE-LAB-1", p.operation().toString(),
                    p.tenant().toString(), p.base().toString(), doc == null ? "BASE" : doc.toString(),
                    p.actor().toString(), "3", UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                    "100", "400", UUID.randomUUID().toString(), "1", "0", "0", "0", "0",
                    "a".repeat(64), "7", "b".repeat(64));
            var ed = Signature.getInstance("Ed25519");
            ed.initSign(signer.getPrivate());
            ed.update(body.getBytes(StandardCharsets.UTF_8));
            String envelope = body + "|" + HexFormat.of().formatHex(ed.sign());
            p.verify(envelope, key, 100);
            p.verify(envelope, key, 399);
            assertThrows(SecurityException.class, () -> p.verify(envelope, wrong, 200));
            assertThrows(SecurityException.class, () -> p.verify(envelope, key, 99));
            assertThrows(SecurityException.class, () -> p.verify(envelope, key, 400));
            for (int i = 0; i < 21; i++) {
                String[] fields = envelope.split("[|]");
                fields[i] += "1";
                assertThrows(SecurityException.class, () -> p.verify(String.join("|", fields), key, 200));
            }
        }
    }
}
