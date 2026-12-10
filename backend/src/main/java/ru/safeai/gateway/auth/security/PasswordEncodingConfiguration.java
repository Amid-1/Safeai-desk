package ru.safeai.gateway.auth.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.AbstractValidatingPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Production password encoder.
 *
 * <p>New hashes always use {@code {bcrypt}} and BCrypt cost 12.</p>
 *
 * <p>Legacy unprefixed BCrypt matching is an explicit migration compatibility
 * switch. Keep it enabled only while legacy rows remain; after migration set
 * {@code safeai.security.password.allow-legacy-unprefixed-bcrypt=false}.</p>
 */
@Configuration(proxyBeanMethods = false)
public class PasswordEncodingConfiguration {

    private static final String BCRYPT_ID =
            "bcrypt";

    private static final int BCRYPT_STRENGTH =
            12;

    private static final Pattern LEGACY_HASH =
            Pattern.compile("\\$2[aby]\\$[0-9]{2}\\$[./A-Za-z0-9]{53}");

    private final boolean allowLegacyUnprefixedBcrypt;

    public PasswordEncodingConfiguration(
            @Value("${safeai.security.password.allow-legacy-unprefixed-bcrypt:false}")
            boolean allowLegacyUnprefixedBcrypt) {
        this.allowLegacyUnprefixedBcrypt = allowLegacyUnprefixedBcrypt;
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        BCryptPasswordEncoder bcrypt =
                new BCryptPasswordEncoder(
                        BCRYPT_STRENGTH
                );

        DelegatingPasswordEncoder delegating =
                new DelegatingPasswordEncoder(
                        BCRYPT_ID,
                        Map.of(
                                BCRYPT_ID,
                                bcrypt
                        )
                );

        // Spring Security 7 handles null and empty inputs in its final public
        // methods. Only the non-null matching path reaches this fallback.
        delegating.setDefaultPasswordEncoderForMatches(
                new AbstractValidatingPasswordEncoder() {
                    @Override
                    protected String encodeNonNullPassword(String rawPassword) {
                        throw new UnsupportedOperationException("Match-only legacy encoder");
                    }

                    @Override
                    protected boolean matchesNonNull(String rawPassword, String encodedPassword) {
                        return allowLegacyUnprefixedBcrypt
                                && LEGACY_HASH.matcher(encodedPassword).matches()
                                && bcrypt.matches(rawPassword, encodedPassword);
                    }
                }
        );

        return delegating;
    }
}
