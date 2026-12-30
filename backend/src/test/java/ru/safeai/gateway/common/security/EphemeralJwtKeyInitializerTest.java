package ru.safeai.gateway.common.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import ru.safeai.gateway.auth.security.JwtRsaKeyRing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class EphemeralJwtKeyInitializerTest {

    @Test
    void bothProfilesBindARealMatchingKeyPair() {
        for (String profile : new String[]{"test", "auth-postgres-it"}) {
            SpringApplication application = new SpringApplication(MinimalApplication.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.setBannerMode(Banner.Mode.OFF);
            application.setLogStartupInfo(false);
            try (var context = application.run("--spring.profiles.active=" + profile,
                    "--spring.config.location=classpath:/application-" + profile + ".yml")) {
                JwtProperties properties = Binder.get(context.getEnvironment())
                        .bind("app.security.jwt", JwtProperties.class)
                        .orElseThrow(() -> new AssertionError(
                                "Missing test JWT properties for " + profile));
                // The real key ring parses both PEMs, validates RSA strength and matching modulus.
                assertNotNull(new JwtRsaKeyRing(properties));
                assertEquals("test-rsa-2026-08", properties.activeKeyId());
            }
        }
    }

    @Test
    void productionAndUnknownProfilesDoNotReceiveTestKeys() {
        for (String[] profiles : new String[][]{
                {}, {"local"}, {"prod"}, {"test", "prod"}, {"test", "unknown"}}) {
            try (GenericApplicationContext context = new GenericApplicationContext()) {
                MockEnvironment environment = new MockEnvironment();
                environment.setActiveProfiles(profiles);
                context.setEnvironment(environment);
                new EphemeralJwtKeyInitializer().initialize(context);
                assertNull(environment.getProperty(EphemeralJwtKeyInitializer.PRIVATE_PEM));
            }
        }
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            MockEnvironment environment = new MockEnvironment().withProperty("safeai.environment", "production");
            environment.setActiveProfiles("test");
            context.setEnvironment(environment);
            new EphemeralJwtKeyInitializer().initialize(context);
            assertNull(environment.getProperty(EphemeralJwtKeyInitializer.PRIVATE_PEM));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class MinimalApplication {
    }
}
