// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/knowledge/service/KnowledgeSignedPermit.java
package ru.safeai.gateway.knowledge.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

/** Проверка обеих подписей V116 по закреплённой независимо от БД конфигурации. */
final class KnowledgeSignedPermit {
    private static final String DOMAIN = "SAFEAI-KNOWLEDGE-PERMIT-2";
    private static final UUID ZERO = new UUID(0, 0);

    record Trust(String deployment, String key, int version, long revision, String issuer, String approver) {
        Trust {
            if (deployment == null || !deployment.matches("[a-z][a-z0-9_-]{1,62}")
                    || key == null || !key.matches("[a-z][a-z0-9_-]{1,62}")
                    || version <= 0 || revision <= 0 || issuer == null || issuer.equals(approver)) {
                throw new IllegalArgumentException("Invalid independent Knowledge trust configuration");
            }
            try {
                publicKey(issuer);
                publicKey(approver);
            } catch (GeneralSecurityException | IllegalArgumentException failure) {
                throw new IllegalArgumentException("Invalid Knowledge Ed25519 pin", failure);
            }
        }
    }

    record Target(UUID operation, UUID tenant, UUID base, UUID document, UUID actor, long version) { }

    private KnowledgeSignedPermit() { }

    private static java.security.PublicKey publicKey(String pin) throws GeneralSecurityException {
        if (pin == null || pin.length() != 60) throw new IllegalArgumentException("Invalid key");
        byte[] der = Base64.getDecoder().decode(pin);
        if (der.length != 44 || !pin.equals(Base64.getEncoder().encodeToString(der))
                || !HexFormat.of().formatHex(der, 0, 12).equals("302a300506032b6570032100")) {
            throw new IllegalArgumentException("Invalid Ed25519 SPKI");
        }
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
    }

    private static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        if (id.equals(ZERO) || !id.toString().equals(value)) throw new IllegalArgumentException("Invalid UUID");
        return id;
    }

    private static long number(String value) {
        if (!value.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid number");
        return Long.parseLong(value);
    }

    private static void verifySignature(String pin, byte[] bytes, String signature)
            throws GeneralSecurityException {
        if (!signature.matches("[0-9a-f]{128}")) throw new IllegalArgumentException("Invalid signature");
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(publicKey(pin));
        verifier.update(bytes);
        if (!verifier.verify(HexFormat.of().parseHex(signature))) throw new IllegalArgumentException("Signature rejected");
    }

    static void verify(Target target, String envelope, Trust trust, long now) {
        try {
            if (envelope == null || envelope.length() > 2060
                    || !StandardCharsets.US_ASCII.newEncoder().canEncode(envelope)) throw new IllegalArgumentException();
            String[] f = envelope.split("[|]", -1);
            if (f.length != 28 || !DOMAIN.equals(f[0])
                    || !trust.deployment().equals(f[1]) || !trust.key().equals(f[2])
                    || !Integer.toString(trust.version()).equals(f[3]) || !trust.issuer().equals(f[4])
                    || !target.operation().equals(uuid(f[5])) || !target.tenant().equals(uuid(f[6]))
                    || !target.base().equals(uuid(f[7]))
                    || !(target.document() == null ? "BASE" : target.document().toString()).equals(f[8])
                    || !target.actor().equals(uuid(f[9])) || target.version() != number(f[10])
                    || uuid(f[11]).equals(uuid(f[12])) || target.actor().equals(uuid(f[15]))
                    || !f[21].matches("[0-9a-f]{64}") || !f[23].matches("[0-9a-f]{64}")
                    || !Long.toString(trust.revision()).equals(f[24]) || !trust.approver().equals(f[25])) {
                throw new IllegalArgumentException("Signed Knowledge permit binding");
            }
            for (int i : new int[]{16, 17, 18, 19, 20, 22}) number(f[i]);
            long issued = number(f[13]);
            long deadline = number(f[14]);
            if (issued <= 0 || issued > now || deadline <= now || deadline - issued > 300)
                throw new IllegalArgumentException("Signed Knowledge permit expired");
            byte[] body = String.join("|", java.util.Arrays.copyOf(f, 26)).getBytes(StandardCharsets.US_ASCII);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            byte[] approval = ("SAFEAI-KNOWLEDGE-APPROVAL-2|" + digest).getBytes(StandardCharsets.US_ASCII);
            verifySignature(trust.approver(), approval, f[26]);
            verifySignature(trust.issuer(), body, f[27]);
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new SecurityException("KNOWLEDGE_SIGNED_PERMIT_REJECTED", failure);
        }
    }
}
