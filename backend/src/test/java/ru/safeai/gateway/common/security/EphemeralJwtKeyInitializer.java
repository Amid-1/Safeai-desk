package ru.safeai.gateway.common.security;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/** Test-classpath only: one fresh RSA key pair per JVM, never a deployment credential. */
public final class EphemeralJwtKeyInitializer
        implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    static final String PUBLIC_PEM = "safeai.test.jwt.public-pem";
    static final String PRIVATE_PEM = "safeai.test.jwt.private-pem";

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        ConfigurableEnvironment environment = context.getEnvironment();
        if (ProductionEnvironmentCondition.isProduction(environment)
                || Arrays.stream(environment.getActiveProfiles()).noneMatch(
                        profile -> "test".equals(profile) || "auth-postgres-it".equals(profile))) {
            return;
        }
        // Supply only the two test placeholders. Explicit app.security.jwt overrides
        // used by individual tests retain their existing precedence.
        environment.getPropertySources().addFirst(new MapPropertySource(
                "safeaiEphemeralTestJwt", Map.of(
                        PUBLIC_PEM, pem("PUBLIC KEY", Keys.PAIR.getPublic().getEncoded()),
                        PRIVATE_PEM, pem("PRIVATE KEY", Keys.PAIR.getPrivate().getEncoded())
                )));
    }

    private static String pem(String type, byte[] encoded) {
        String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(encoded);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----";
    }

    private static final class Keys {
        private static final KeyPair PAIR = generate();

        private static KeyPair generate() {
            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                generator.initialize(3072);
                return generator.generateKeyPair();
            } catch (GeneralSecurityException error) {
                throw new IllegalStateException("Cannot generate ephemeral test RSA key", error);
            }
        }
    }
}
