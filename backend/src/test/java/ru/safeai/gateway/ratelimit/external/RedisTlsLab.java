package ru.safeai.gateway.ratelimit.external;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.cluster.ClusterClientOptions;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Only the disposable, loopback-only Redis TLS lab; never an external endpoint. */
final class RedisTlsLab {
    static final String HOST = "127.0.0.1";
    static final String MASTER = "safeai-lab";
    static final List<Integer> SENTINELS = List.of(26379, 26380, 26381);
    static final List<Integer> REPLICAS = List.of(16380, 16381);
    static final List<String> CLUSTER_NODES = List.of(
            HOST + ":17000", HOST + ":17001", HOST + ":17002",
            HOST + ":17003", HOST + ":17004", HOST + ":17005");
    static final int WRONG_IDENTITY_PORT = 16400;
    private static final Path MATERIAL = Path.of("/lab-client");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private RedisTlsLab() {
    }

    private static Path file(String name) {
        if (!"true".equals(System.getenv("SAFEAI_REDIS_TLS_LAB"))) {
            throw new IllegalStateException("Disposable Redis TLS lab was not enabled");
        }
        Path path = MATERIAL.resolve(name);
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) {
            throw new IllegalStateException("Missing Redis TLS lab material");
        }
        return path;
    }

    private static String credential(String name) {
        try {
            String value = Files.readString(file(name)).strip();
            if (!value.matches("[0-9a-f]{64}")) {
                throw new IllegalStateException("Invalid lab credential");
            }
            return value;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read lab credential", failure);
        }
    }

    static RedisPassword dataPassword() {
        return RedisPassword.of(credential("data-auth"));
    }

    static RedisPassword sentinelPassword() {
        return RedisPassword.of(credential("sentinel-auth"));
    }

    private static SslOptions ssl() {
        return SslOptions.builder().jdkSslProvider()
                .trustManager(file("ca.crt").toFile())
                .keyManager(file("client.crt").toFile(), file("client.key").toFile(), null)
                .handshakeTimeout(TIMEOUT)
                .build();
    }

    static LettuceClientConfiguration clientConfiguration(boolean cluster) {
        ClientOptions options = cluster
                ? ClusterClientOptions.builder().sslOptions(ssl()).build()
                : ClientOptions.builder().sslOptions(ssl()).build();
        return LettuceClientConfiguration.builder()
                .useSsl().verifyPeer(SslVerifyMode.FULL).and()
                .clientOptions(options).commandTimeout(TIMEOUT).build();
    }

    static RedisClient directClient(int port, boolean sentinel) {
        List<Integer> allowed = sentinel ? SENTINELS
                : List.of(16379, 16380, 16381, WRONG_IDENTITY_PORT);
        if (!allowed.contains(port)) {
            throw new IllegalArgumentException("Unexpected lab port");
        }
        RedisURI uri = RedisURI.Builder.redis(HOST, port)
                .withSsl(true).withVerifyPeer(SslVerifyMode.FULL)
                .withPassword(credential(sentinel ? "sentinel-auth" : "data-auth").toCharArray())
                .withTimeout(TIMEOUT).build();
        RedisClient client = RedisClient.create(uri);
        // No reconnect or implicit replay for the administrative operation.
        client.setOptions(ClientOptions.builder().sslOptions(ssl()).autoReconnect(false).build());
        return client;
    }
}
