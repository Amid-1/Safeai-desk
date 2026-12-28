package ru.safeai.gateway.ratelimit.external;

import io.lettuce.core.RedisConnectionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import ru.safeai.gateway.ratelimit.DualRateLimitResult;
import ru.safeai.gateway.ratelimit.RateLimitKeyFactory;
import ru.safeai.gateway.ratelimit.RateLimitRedisKeyProperties;
import ru.safeai.gateway.ratelimit.RedisFixedWindowRateLimiter;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.net.ssl.SSLHandshakeException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "SAFEAI_REDIS_TLS_LAB", matches = "true")
class RedisSentinelFailoverIT {

    private static final Duration RATE_LIMIT_WINDOW =
            Duration.ofMinutes(10);

    private static final Duration FAILOVER_TIMEOUT =
            Duration.ofSeconds(60);

    private static final Duration FAILOVER_POLL_INTERVAL =
            Duration.ofMillis(500);

    @Test
    @Timeout(120)
    void rateLimiterRecoversAfterSentinelFailover()
            throws Exception {
        RedisSentinelConfiguration configuration =
                new RedisSentinelConfiguration().master(RedisTlsLab.MASTER);
        for (int port : RedisTlsLab.SENTINELS) {
            configuration.sentinel(RedisTlsLab.HOST, port);
        }
        configuration.setPassword(RedisTlsLab.dataPassword());
        configuration.setSentinelPassword(RedisTlsLab.sentinelPassword());

        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(configuration, RedisTlsLab.clientConfiguration(false));

        factory.afterPropertiesSet();
        factory.start();

        try {
            StringRedisTemplate template =
                    new StringRedisTemplate(factory);

            template.afterPropertiesSet();

            // Destructive failover is only for a fresh, dedicated test topology.
            // Never overwrite an existing epoch or delete someone else's keys.
            assertThat(template.keys("*")).as("Dedicated empty Sentinel test database").isEmpty();
            var keys = new RateLimitKeyFactory(new RateLimitRedisKeyProperties("sentinel-test",
                    "test-only-sentinel-epoch-secret-0123456789", "v1"));
            var environment = new MockEnvironment().withProperty("safeai.rate-limit.redis.epoch-fence-enabled", "true");
            var limiter = new RedisFixedWindowRateLimiter(template, keys, environment);
            var admin = new DefaultRedisScript<>(new ClassPathResource("ratelimit/epoch-admin.lua")
                    .getContentAsString(StandardCharsets.UTF_8), String.class);
            String fence = "safeai:rate-limit:guard:{login}:epoch";
            List<String> fenceKeys = List.of(fence);
            String fingerprint = keys.epochFingerprint();
            assertThat(template.execute(admin, fenceKeys, "initialize-empty", fingerprint, fingerprint)).isEqualTo("ACTIVE");
            assertThat(attempt(limiter, "before").allowed()).isTrue();
            assertThat(attempt(limiter, "before").allowed()).isFalse();
            String email = "sentinel:{login}:email:before";
            String ip = "sentinel:{login}:ip:before";
            String refresh = keys.refreshIp("192.0.2.10");
            assertThat(limiter.incrementRefreshAndGet(refresh, RATE_LIMIT_WINDOW).count()).isEqualTo(1);
            var priorKeys = Objects.requireNonNull(template.keys("*"));
            String priorFence = template.opsForValue().get(fence);
            long priorTtl = Objects.requireNonNull(template.getExpire(email));

            // Confirm both possible promotion candidates have the exact values before
            // this planned failover. Do not retry writes to manufacture preservation.
            awaitReplicas(Map.of(fence, Objects.requireNonNull(priorFence),
                    email, "2", ip, "2", refresh, "1"));
            requestFailover();

            await()
                    .alias(
                            "Lettuce connection recovery "
                                    + "after Redis Sentinel failover"
                    )
                    .atMost(
                            FAILOVER_TIMEOUT
                    )
                    .pollInterval(
                            FAILOVER_POLL_INTERVAL
                    )
                    .ignoreExceptions()
                    .untilAsserted(() -> assertThat(template.execute(admin, fenceKeys, "status", "", ""))
                            .isEqualTo("PRIMARY_CHANGED"));

            // No writes or retries may be hidden by the recovery polling.
            assertThatThrownBy(() -> attempt(limiter, "after"))
                    .hasStackTraceContaining("RATE_LIMIT_EPOCH_UNAVAILABLE");
            assertThat(template.keys("*")).isEqualTo(priorKeys);
            assertThat(template.opsForValue().get(fence)).isEqualTo(priorFence);
            assertThat(template.opsForValue().get(email)).isEqualTo("2");
            assertThat(template.opsForValue().get(ip)).isEqualTo("2");
            assertThat(template.opsForValue().get(refresh)).isEqualTo("1");
            assertThat(template.getExpire(email)).isPositive().isLessThanOrEqualTo(priorTtl);
            assertThat(template.getExpire(ip)).isPositive();
            assertThat(template.getExpire(refresh)).isPositive();
            // Dedicated planned failover, no other backend writes; exact old
            // key set and counter values have now been verified on the new primary.
            assertThat(template.execute(admin, fenceKeys, "rebind-preserved", fingerprint, fingerprint)).isEqualTo("ACTIVE");
            assertThat(attempt(limiter, "before").allowed()).isFalse();
            assertThat(limiter.incrementRefreshAndGet(refresh, RATE_LIMIT_WINDOW).count()).isEqualTo(2);
            assertThat(attempt(limiter, "after").allowed()).isTrue();
        } finally {
            factory.destroy();
        }
    }

    private DualRateLimitResult attempt(
            RedisFixedWindowRateLimiter limiter,
            String suffix
    ) {
        String email =
                "sentinel:{login}:email:"
                        + suffix;

        String ip =
                "sentinel:{login}:ip:"
                        + suffix;

        return limiter.incrementBothAndCheck(
                email,
                email + ":exceeded",
                1,
                ip,
                ip + ":exceeded",
                1,
                RATE_LIMIT_WINDOW
        );
    }

    private static void requestFailover() {
        var client = RedisTlsLab.directClient(RedisTlsLab.SENTINELS.getFirst(), true);
        try (var connection = client.connectSentinel()) {
            assertThat(connection.sync().failover(RedisTlsLab.MASTER)).isEqualTo("OK");
        } finally {
            client.shutdown();
        }
    }

    private static void awaitReplicas(Map<String, String> values) {
        for (int port : RedisTlsLab.REPLICAS) {
            var client = RedisTlsLab.directClient(port, false);
            try (var connection = client.connect()) {
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                    for (var entry : values.entrySet()) {
                        assertThat(connection.sync().get(entry.getKey())).isEqualTo(entry.getValue());
                    }
                });
            } finally {
                client.shutdown();
            }
        }
    }

    @Test
    @Timeout(20)
    void rejectsTrustedCertificateWithWrongServerIdentity() {
        var client = RedisTlsLab.directClient(RedisTlsLab.WRONG_IDENTITY_PORT, false);
        try {
            assertThatThrownBy(() -> {
                try (var connection = client.connect()) {
                    connection.sync().ping();
                }
            }).isInstanceOf(RedisConnectionException.class).satisfies(failure -> {
                Throwable cause = failure;
                boolean handshakeFailure = false;
                while (cause != null) {
                    if (cause instanceof SSLHandshakeException) {
                        handshakeFailure = true;
                        break;
                    }
                    cause = cause.getCause();
                }
                assertThat(handshakeFailure).as("TLS handshake must reject the server identity").isTrue();
            });
        } finally {
            client.shutdown();
        }
    }
}
