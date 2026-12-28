package ru.safeai.gateway.ratelimit.external;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import ru.safeai.gateway.ratelimit.DualRateLimitResult;
import ru.safeai.gateway.ratelimit.RateLimitKeyFactory;
import ru.safeai.gateway.ratelimit.RateLimitRedisKeyProperties;
import ru.safeai.gateway.ratelimit.RedisFixedWindowRateLimiter;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(
        named = "SAFEAI_REDIS_TLS_LAB",
        matches = "true"
)
class RedisClusterRateLimitIT {

    private static final String TEST_HMAC_SECRET =
            "0123456789abcdef0123456789abcdef";

    @Test
    void luaScriptsExecuteWithoutCrossSlot() {
        RedisClusterConfiguration configuration =
                new RedisClusterConfiguration(RedisTlsLab.CLUSTER_NODES);
        configuration.setPassword(RedisTlsLab.dataPassword());

        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(configuration, RedisTlsLab.clientConfiguration(true));

        factory.afterPropertiesSet();
        factory.start();

        try {
            StringRedisTemplate template =
                    new StringRedisTemplate(factory);

            template.afterPropertiesSet();

            RedisFixedWindowRateLimiter limiter =
                    new RedisFixedWindowRateLimiter(
                            template
                    );

            String testKeyVersion =
                    UUID.randomUUID()
                            .toString()
                            .replace("-", "");

            RateLimitKeyFactory keys =
                    new RateLimitKeyFactory(
                            new RateLimitRedisKeyProperties(
                                    "safeai:cluster-it",
                                    TEST_HMAC_SECRET,
                                    testKeyVersion
                            )
                    );

            String email =
                    keys.loginEmail(
                            "cluster@example.com"
                    );

            String ip =
                    keys.loginIp(
                            "203.0.113.50"
                    );

            DualRateLimitResult login =
                    limiter.incrementBothAndCheck(
                            email,
                            keys.exceededMarker(email),
                            10,
                            ip,
                            keys.exceededMarker(ip),
                            100,
                            Duration.ofMinutes(10)
                    );

            assertThat(login.allowed())
                    .isTrue();

            // Guard and individual IP counters can be on different primaries;
            // refresh must preserve the existing distributed key layout.
            String firstRefresh = keys.refreshIp("192.0.2.10");
            String secondRefresh = keys.refreshIp("192.0.2.11");
            Duration refreshWindow = Duration.ofMinutes(1);
            assertThat(limiter.incrementRefreshAndGet(firstRefresh, refreshWindow).count()).isEqualTo(1);
            assertThat(limiter.incrementRefreshAndGet(secondRefresh, refreshWindow).count()).isEqualTo(1);
            assertThat(limiter.incrementRefreshAndGet(firstRefresh, refreshWindow).count()).isEqualTo(2);

            UUID organizationId =
                    UUID.randomUUID();

            String user =
                    keys.aiMessageUser(
                            organizationId,
                            UUID.randomUUID()
                    );

            String organization =
                    keys.aiMessageOrganization(
                            organizationId
                    );

            DualRateLimitResult ai =
                    limiter.tryIncrementBoth(
                            user,
                            keys.exceededMarker(user),
                            10,
                            organization,
                            keys.exceededMarker(
                                    organization
                            ),
                            100,
                            Duration.ofHours(1)
                    );

            assertThat(ai.allowed())
                    .isTrue();
        } finally {
            factory.destroy();
        }
    }
}
