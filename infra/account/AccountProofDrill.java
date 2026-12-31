// SafeAI-Desk/infra/account/AccountProofDrill.java
package ru.safeai.gateway.erasure;

import java.security.*;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/** Одноразовый ключ только на время теста. Проверяем байты плана из PostgreSQL. */
public final class AccountProofDrill {
    private AccountProofDrill() {}
    public static void main(String[] args) throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var input = System.in.readAllBytes();
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(key.getPrivate());
        signer.update(input);
        var b64 = Base64.getEncoder();
        String pin = b64.encodeToString(key.getPublic().getEncoded());
        String payload = new String(input, StandardCharsets.UTF_8);
        String response = "vault:v1:"+b64.encodeToString(signer.sign());
        for (String invalid : new String[]{payload+"x",payload.substring(1)}) {
            try {
                AccountProof.verify(pin,1,invalid,response);
                throw new AssertionError("Принята изменённая запись");
            } catch (SecurityException expected) {
                // Проверяем отказ для изменённого тела.
            }
        }
        System.out.print(HexFormat.of().formatHex(AccountProof.verify(pin,1,payload,response)));
    }
}
