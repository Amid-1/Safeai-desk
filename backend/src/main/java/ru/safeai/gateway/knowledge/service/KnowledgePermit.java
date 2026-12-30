// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/knowledge/service/KnowledgePermit.java
package ru.safeai.gateway.knowledge.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

/** Проверка точных байтов независимо от регистрации в БД. Закрытого ключа в backend нет. */
record KnowledgePermit(UUID operation, UUID tenant, UUID base, UUID document, UUID actor, long version, UUID lease) {
    void reserve(JdbcTemplate worker, KnowledgeErasureReviewGate gate, boolean first) {
        if (gate.legacyTest()) return;
        if (gate.signedMode()) {
            String envelope = worker.queryForObject("SELECT knowledge_guard.reserve_v117(?,?,?)",
                    String.class, operation, lease, first);
            KnowledgeSignedPermit.verify(new KnowledgeSignedPermit.Target(operation, tenant, base, document, actor, version),
                    envelope, gate.signedTrust(), Instant.now().getEpochSecond());
            return;
        }
        String envelope = worker.queryForObject("SELECT knowledge_guard.reserve(?,?,?)",
                String.class, operation, lease, first);
        verify(envelope, gate.pin(), Instant.now().getEpochSecond());
    }

    void finish(JdbcTemplate worker, KnowledgeErasureReviewGate gate) {
        if (gate.signedMode()) {
            worker.queryForObject("SELECT knowledge_guard.finish_v117(?,?)", Object.class, operation, lease);
        } else if (!gate.legacyTest()) {
            worker.queryForObject("SELECT knowledge_guard.finish(?,?)", Object.class, operation, lease);
        }
    }

    void verify(String envelope, String pin, long now) {
        try {
            if (envelope == null || envelope.length() > 1600) throw new IllegalArgumentException();
            String[] f = envelope.split("[|]", -1);
            if (f.length != 21 || !"SAFEAI-KNOWLEDGE-LAB-1".equals(f[0])
                    || !operation.toString().equals(f[1]) || !tenant.toString().equals(f[2])
                    || !base.toString().equals(f[3]) || !(document == null ? "BASE" : document.toString()).equals(f[4])
                    || !actor.toString().equals(f[5]) || !Long.toString(version).equals(f[6])
                    || actor.equals(UUID.fromString(f[11])) || f[20].length() != 128) {
                throw new IllegalArgumentException();
            }
            for (int index : new int[]{7, 8, 11}) {
                UUID id = UUID.fromString(f[index]);
                if (!id.toString().equals(f[index]) || id.equals(new UUID(0, 0))) throw new IllegalArgumentException();
            }
            for (int index : new int[]{9, 10, 12, 13, 14, 15, 16, 18}) {
                if (!f[index].matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
            }
            long start = Long.parseLong(f[9]);
            long end = Long.parseLong(f[10]);
            if (start > now || end <= now || end - start > 300 || !f[17].matches("[a-f0-9]{64}")
                    || !f[19].matches("[a-f0-9]{64}")) throw new IllegalArgumentException();
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(pin))));
            verifier.update(envelope.substring(0, envelope.lastIndexOf('|')).getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(HexFormat.of().parseHex(f[20]))) throw new IllegalArgumentException();
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new SecurityException("KNOWLEDGE_PERMIT_REJECTED", failure);
        }
    }
}
