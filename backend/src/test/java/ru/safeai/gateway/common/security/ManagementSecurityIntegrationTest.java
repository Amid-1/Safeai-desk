package ru.safeai.gateway.common.security;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the real management chain over loopback HTTP, without application data. */
class ManagementSecurityIntegrationTest {

    private static ConfigurableApplicationContext context;
    private static int applicationPort;
    private static int managementPort;
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @BeforeAll
    static void startServers() throws Exception {
        // Reserve a distinct port number: two zero-valued properties can select
        // the same-port management configuration. No production port is used.
        int requestedPort;
        try (ServerSocket socket = new ServerSocket(0, 1,
                InetAddress.getByName("127.0.0.1"))) {
            requestedPort = socket.getLocalPort();
        }
        try {
            context = new SpringApplicationBuilder(TestApplication.class)
                    .run(
                            "--spring.config.location=optional:classpath:/management-security-test-only/",
                            "--spring.main.banner-mode=off",
                            "--server.address=127.0.0.1",
                            "--server.port=0",
                            "--management.server.address=127.0.0.1",
                            "--management.server.port=" + requestedPort,
                            "--management.endpoints.web.base-path=/actuator",
                            "--management.endpoints.web.exposure.include=health,info,prometheus,env",
                            "--management.endpoint.env.show-values=never",
                            "--management.health.defaults.enabled=false",
                            "--management.prometheus.metrics.export.enabled=true"
                    );
            applicationPort = context.getEnvironment()
                    .getRequiredProperty("local.server.port", Integer.class);
            managementPort = context.getEnvironment()
                    .getRequiredProperty("local.management.port", Integer.class);
            assertThat(managementPort).isEqualTo(requestedPort);
            assertThat(applicationPort).isPositive().isNotEqualTo(managementPort);
        } catch (Exception | AssertionError failure) {
            stopServers();
            throw failure;
        }
    }

    @AfterAll
    static void stopServers() {
        if (context != null) {
            context.close();
            context = null;
        }
    }

    @Test
    void healthInfoAndPrometheusAreAvailableWithoutAuthentication() throws Exception {
        for (String endpoint : new String[]{"health", "info", "prometheus"}) {
            var response = request(managementPort, "GET", "/actuator/" + endpoint);
            assertThat(response.statusCode()).as(endpoint).isEqualTo(200);
            assertThat(response.headers().allValues("Set-Cookie")).as(endpoint).isEmpty();
        }
    }

    @Test
    void exposedButForbiddenEndpointIsDenied() throws Exception {
        var response = request(managementPort, "GET", "/actuator/env");
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
    }

    @Test
    void postWithoutCsrfIsDeniedEvenForAllowedEndpoint() throws Exception {
        var response = request(managementPort, "POST", "/actuator/info");
        assertThat(response.statusCode()).isEqualTo(403);
        var cookies = response.headers().allValues("Set-Cookie");
        assertThat(cookies)
                .isNotEmpty()
                .allMatch(cookie -> cookie.startsWith("SAFEAI-MANAGEMENT-XSRF-TOKEN="));
    }

    @Test
    void applicationPortDoesNotExposeManagementInfoOrPrometheus() throws Exception {
        for (String endpoint : new String[]{"info", "prometheus", "env"}) {
            assertThat(request(applicationPort, "GET", "/actuator/" + endpoint).statusCode())
                    .as(endpoint).isEqualTo(403);
        }
    }

    private static HttpResponse<String> request(int port, String method, String path)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
    })
    @Import(ManagementSecurityConfig.class)
    static class TestApplication {

        // Deliberately deny all unmatched requests in this isolated harness.
        // This is NOT a replacement for the application's real SecurityConfig.
        @Bean
        @Order(100)
        SecurityFilterChain testFallbackChain(HttpSecurity http) throws Exception {
            // Error dispatches can reach this chain. Keep the harness stateless
            // like the real application chain, including when authorization fails.
            return http
                    .requestCache(AbstractHttpConfigurer::disable)
                    .sessionManagement(session -> session
                            .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(auth -> auth.anyRequest().denyAll())
                    .build();
        }
    }
}
