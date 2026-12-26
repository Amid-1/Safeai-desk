import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;

/** Local smoke test only: uses JDK cryptography, not an implementation of JOSE. */
class LabSignature {
    public static void main(String[] args) throws Exception {
        var decoder = Base64.getDecoder();
        try (var input = new BufferedReader(new InputStreamReader(System.in))) {
            String mode = input.readLine();
            PublicKey key;
            String algorithm;
            if ("RS256".equals(mode)) {
                var n = new BigInteger(1, decoder.decode(input.readLine()));
                var e = new BigInteger(1, decoder.decode(input.readLine()));
                if (n.bitLength() < 2048 || n.bitLength() > 8192 || !e.equals(BigInteger.valueOf(65537))) {
                    throw new IllegalArgumentException("Unexpected RSA key parameters");
                }
                key = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e));
                algorithm = "SHA256withRSA";
            } else if ("Ed25519".equals(mode)) {
                byte[] raw = decoder.decode(input.readLine());
                if (raw.length != 32) throw new IllegalArgumentException("Invalid Ed25519 key");
                byte[] spki = HexFormat.of().parseHex("302a300506032b6570032100" + HexFormat.of().formatHex(raw));
                key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
                algorithm = "Ed25519";
            } else {
                throw new IllegalArgumentException("Unsupported algorithm");
            }
            var signature = Signature.getInstance(algorithm);
            signature.initVerify(key);
            signature.update(decoder.decode(input.readLine()));
            if (!signature.verify(decoder.decode(input.readLine()))) System.exit(1);
        }
    }
}
