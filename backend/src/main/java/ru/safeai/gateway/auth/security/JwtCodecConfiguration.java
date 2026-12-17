package ru.safeai.gateway.auth.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtAudienceValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import ru.safeai.gateway.common.security.JwtProperties;
import ru.safeai.gateway.common.security.AccessJwtPolicy;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;

@Configuration(proxyBeanMethods = false)
public class JwtCodecConfiguration {

    private static final Duration CLOCK_SKEW =
            Duration.ofSeconds(30);

    private static final String REQUIRED_TOKEN_TYPE =
            "JWT";

    @Bean
    JwtEncoder jwtEncoder(
            JwtRsaKeyRing keyRing
    ) {
        return new NimbusJwtEncoder(
                keyRing.signingJwkSource()
        );
    }

    @Bean
    JwtDecoder jwtDecoder(
            JwtRsaKeyRing keyRing,
            JwtProperties properties,
            Clock clock
    ) {
        NimbusJwtDecoder decoder =
                NimbusJwtDecoder
                        .withJwkSource(
                                keyRing.verificationJwkSource()
                        )
                        .build();

        // Require the original signed claims before default claim mapping.
        // Do not allow synthesized timestamps to satisfy the access-token schema.
        MappedJwtClaimSetConverter claimConverter =
                MappedJwtClaimSetConverter.withDefaults(Map.of());
        decoder.setClaimSetConverter(claims -> {
            if (claims.get(JwtClaimNames.IAT) == null
                    || claims.get(JwtClaimNames.EXP) == null) {
                throw new BadJwtException("Missing required access token timestamp");
            }
            return claimConverter.convert(claims);
        });

        decoder.setJwtValidator(
                createJwtValidator(
                        properties,
                        clock
                )
        );

        return decoder;
    }

    private OAuth2TokenValidator<Jwt>
    createJwtValidator(
            JwtProperties properties,
            Clock clock
    ) {
        return new DelegatingOAuth2TokenValidator<>(
                createTimestampValidator(clock),
                jwt -> AccessJwtPolicy.validLifetime(jwt.getIssuedAt(), jwt.getExpiresAt(),
                        jwt.getNotBefore(), clock.instant(),
                        Duration.ofMinutes(properties.expirationMinutes()), CLOCK_SKEW)
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(new OAuth2Error(
                                "invalid_token", "Invalid access token lifetime", null)),
                new JwtIssuerValidator(
                        properties.issuer()
                ),
                new JwtAudienceValidator(
                        properties.audience()
                ),
                createTypeValidator()
        );
    }

    private JwtTimestampValidator
    createTimestampValidator(
            Clock clock
    ) {
        JwtTimestampValidator validator =
                new JwtTimestampValidator(
                        CLOCK_SKEW
                );

        validator.setClock(clock);
        validator.setAllowEmptyExpiryClaim(false);
        validator.setAllowEmptyNotBeforeClaim(true);

        return validator;
    }

    private JwtTypeValidator createTypeValidator() {
        JwtTypeValidator validator =
                new JwtTypeValidator(
                        REQUIRED_TOKEN_TYPE
                );

        validator.setAllowEmpty(false);
        return validator;
    }
}
