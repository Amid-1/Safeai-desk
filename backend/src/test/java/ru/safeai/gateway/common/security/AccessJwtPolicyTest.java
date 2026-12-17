package ru.safeai.gateway.common.security;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AccessJwtPolicyTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration TTL = Duration.ofMinutes(15);
    private static final Duration SKEW = Duration.ofSeconds(30);

    @Test
    void uuidMustBeCanonicalAndNonNil() {
        String valid = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        assertThat(AccessJwtPolicy.parseCanonicalUuid(valid)).isEqualTo(UUID.fromString(valid));
        for (String invalid : new String[]{"", "1-1-1-1-1", valid.toUpperCase(java.util.Locale.ROOT),
                " " + valid, "00000000-0000-0000-0000-000000000000"}) {
            assertThatThrownBy(() -> AccessJwtPolicy.parseCanonicalUuid(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void strictLifetimeAndNotBeforeBoundaries() {
        assertThat(valid(NOW, NOW.plus(TTL), null)).isTrue();
        assertThat(valid(NOW, NOW.plus(TTL).plusSeconds(1), null)).isFalse();
        assertThat(valid(NOW, NOW, null)).isFalse();
        assertThat(valid(NOW, NOW.minusSeconds(1), null)).isFalse();
        assertThat(valid(null, NOW, null)).isFalse();
        assertThat(valid(NOW, null, null)).isFalse();
        assertThat(valid(NOW.plusSeconds(30), NOW.plusSeconds(60), null)).isTrue();
        assertThat(valid(NOW.plusSeconds(31), NOW.plusSeconds(60), null)).isFalse();
        assertThat(valid(NOW, NOW.plusSeconds(60), NOW)).isTrue();
        assertThat(valid(NOW, NOW.plusSeconds(60), NOW.minusSeconds(1))).isFalse();
        assertThat(valid(NOW, NOW.plusSeconds(60), NOW.plusSeconds(60))).isFalse();
    }

    private static boolean valid(@Nullable Instant iat, @Nullable Instant exp, @Nullable Instant nbf) {
        return AccessJwtPolicy.validLifetime(iat, exp, nbf, NOW, TTL, SKEW);
    }
}
