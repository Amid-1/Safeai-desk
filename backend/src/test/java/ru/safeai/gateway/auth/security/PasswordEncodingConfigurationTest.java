package ru.safeai.gateway.auth.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;

class PasswordEncodingConfigurationTest {

    private static final String PASSWORD =
            "correct horse battery staple";

    private final PasswordEncoder encoder =
            new PasswordEncodingConfiguration(false)
                    .passwordEncoder();

    @Test
    void newHashesUseBcryptPrefixAndStrengthTwelve() {
        String hash =
                encoder.encode(PASSWORD);

        assertThat(hash)
                .startsWith(
                        "{bcrypt}$2"
                )
                .matches(
                        "\\{bcrypt}\\$2[aby]\\$12\\$.*"
                );

        assertThat(
                encoder.matches(
                        PASSWORD,
                        hash
                )
        ).isTrue();
    }

    @Test
    void legacyUnprefixedBcryptHashStillMatchesDuringMigration() {
        String legacyHash =
                new BCryptPasswordEncoder()
                        .encode(
                                "password"
                        );

        assertThat(legacyHash)
                .doesNotStartWith(
                        "{bcrypt}"
                );

        assertThat(
                new PasswordEncodingConfiguration(true).passwordEncoder().matches(
                        "password",
                        legacyHash
                )
        ).isTrue();
    }

    @Test
    void incorrectPasswordDoesNotMatch() {
        String hash =
                encoder.encode(PASSWORD);

        assertThat(
                encoder.matches(
                        "incorrect password",
                        hash
                )
        ).isFalse();
    }
    @Test
    void strictModeRejectsLegacyAndUnknownFormats() {
        String legacy = new BCryptPasswordEncoder(4).encode(PASSWORD);
        assertThat(encoder.matches(PASSWORD, legacy)).isFalse();
        assertThat(encoder.matches(PASSWORD, "{noop}" + PASSWORD)).isFalse();
        PasswordEncoder migration = new PasswordEncodingConfiguration(true).passwordEncoder();
        assertThat(migration.matches(PASSWORD, legacy)).isTrue();
        assertThat(migration.matches("incorrect", legacy)).isFalse();
        assertThat(migration.matches(PASSWORD, "{unknown}" + legacy)).isFalse();
        assertThat(migration.matches(PASSWORD, "not-a-hash")).isFalse();
    }

    @Test
    void nullAndEmptyInputsNeverAuthenticateInEitherMode() {
        String legacy = new BCryptPasswordEncoder(4).encode(PASSWORD);
        String prefixed = "{bcrypt}" + legacy;
        for (boolean allowLegacy : new boolean[]{false, true}) {
            PasswordEncoder candidate = new PasswordEncodingConfiguration(allowLegacy).passwordEncoder();
            for (String hash : new String[]{legacy, prefixed}) {
                assertThat(candidate.matches(null, hash)).isFalse();
                assertThat(candidate.matches("", hash)).isFalse();
            }
            assertThat(candidate.matches(PASSWORD, null)).isFalse();
            assertThat(candidate.matches(PASSWORD, "")).isFalse();
            assertThat(candidate.matches(null, null)).isFalse();
            assertThat(candidate.encode(null)).isNull();
        }
    }
}
