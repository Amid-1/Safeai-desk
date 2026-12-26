package ru.safeai.gateway.testsupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

/**
 * Общее окружение интеграционных проверок с настоящим PostgreSQL.
 *
 * <p>Контейнер и таблицы используются совместно в рамках JVM. Поэтому тесты,
 * наследующие этот класс, не могут одновременно очищать общую базу. JUnit
 * резервирует указанную блокировку на весь жизненный цикл каждого теста,
 * включая {@code @BeforeEach} и {@code @AfterEach}. Внутренняя конкуренция,
 * создаваемая самими тестами через отдельные соединения, остаётся доступной.</p>
 */
// Указываем полный Spring Boot-контекст для анализа IDE и для наследников,
// не имеющих собственной @SpringBootTest. Аннотация наследуется; явная
// конфигурация конкретного теста имеет приоритет. SpringExtension уже
// зарегистрирован самой @SpringBootTest и повторно не требуется.
@SpringBootTest(classes = ru.safeai.gateway.SafeaiBackendApplication.class)
@ResourceLock(value = AbstractPostgresIntegrationTest.SHARED_DATABASE_RESOURCE,
        mode = ResourceAccessMode.READ_WRITE)
public abstract class AbstractPostgresIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(AbstractPostgresIntegrationTest.class);

    /** Общая блокировка JUnit для тестовых классов, работающих с этим контейнером. */
    public static final String SHARED_DATABASE_RESOURCE = "safeai.shared.postgresql.integration";

    /** Повторяем только подтверждённый PostgreSQL deadlock, а не произвольные ошибки. */
    private static final String DEADLOCK_SQL_STATE = "40P01";
    private static final int CLEANUP_MAX_ATTEMPTS = 4;
    private static final long CLEANUP_RETRY_BASE_MILLIS = 40L;

    public static final UUID PLATFORM_ORGANIZATION_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");
    public static final UUID ADMIN_ROLE_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");
    public static final UUID USER_ROLE_ID =
            UUID.fromString("22222222-2222-2222-2222-222222222222");
    public static final UUID SUPER_ADMIN_ROLE_ID =
            UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static final String TEST_JWT_SECRET =
            Base64.getEncoder()
                    .encodeToString(
                            new byte[32]
                    );

    private static final String TEST_JWT_ISSUER =
            String.join(
                    "",
                    "http",
                    "://",
                    "safeai-test"
            );

    /**
     * Один PostgreSQL-контейнер запускается на весь JVM-процесс
     * выполнения интеграционных тестов.
     */
    protected static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("pgvector/pgvector:pg16")
                    .withDatabaseName("safeai_test")
                    .withUsername("safeai")
                    .withPassword("safeai_password");

    static {
        POSTGRES.start();
        PostgresTestMigrationBootstrap.prepare(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () ->
                "org.postgresql.Driver");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.open-in-view", () -> "false");
        registry.add("spring.flyway.enabled", () -> "true");
        // Root credentials remain solely the existing shared fixture/data-source
        // path. Flyway uses the same dedicated migration identity as production.
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> PostgresTestMigrationBootstrap.MIGRATOR);
        registry.add("spring.flyway.password", () -> PostgresTestMigrationBootstrap.MIGRATOR_PASSWORD);
        registry.add("spring.flyway.locations", PostgresTestMigrationBootstrap::productionLocation);
        registry.add(
                "spring.flyway.postgresql.transactional-lock",
                () -> "false"
        );

        registry.add(
                "app.security.jwt.secret",
                () -> TEST_JWT_SECRET
        );
        registry.add(
                "app.security.jwt.issuer",
                () -> TEST_JWT_ISSUER
        );
        registry.add("app.security.jwt.audience", () ->
                "safeai-test-api");

        registry.add("safeai.ai.provider", () -> "mock");
        registry.add("safeai.security.user-status-cache.enabled", () ->
                "false");
        registry.add("safeai.security.user-status-cache.ttl", () ->
                "60s");
        registry.add("safeai.security.user-status-cache.key-prefix", () ->
                "safeai:test:user-status:");
        registry.add(
                "safeai.user-management.permanent-deletion-retention",
                () -> "0s"
        );
        registry.add("safeai.audit.outbox.batch-size", () -> "100");
        registry.add("safeai.audit.outbox.poll-delay-ms", () ->
                "3600000");
        registry.add("safeai.audit.retention.enabled", () -> "false");
        // Shared database fixtures must not race with an automatic analytics
        // rebuild from any cached Spring context. Keep the scheduler bean and
        // its services available for explicit invocations in tests.
        registry.add("safeai.usage.rollup.cron", () -> "-");
        registry.add("safeai.auth.cookies.secure", () -> "false");
        registry.add("safeai.auth.cookies.same-site", () -> "Lax");
        registry.add("safeai.rate-limit.login.enabled", () -> "false");
        registry.add("safeai.rate-limit.ai-messages.enabled", () ->
                "false");
    }

    /**
     * Зависимости внедряются Spring Test в экземпляр теста до вызова @BeforeEach.
     * Абстрактный класс не объявляется Spring-бином; получение зависимостей
     * обеспечивается унаследованным расширением SpringExtension.
     */
    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected PlatformTransactionManager transactionManager;

    /**
     * Выполняет очистку и восстановление платформенной организации атомарно.
     *
     * <p>Повтор разрешён только после подтверждённой взаимной блокировки
     * PostgreSQL (40P01). Каждая попытка запускается в новой транзакции.
     * Остальные ошибки не перехватываются и не маскируются.</p>
     */
    @BeforeEach
    protected void cleanDatabase() {
        // Явная диагностика на случай ошибочного запуска без SpringExtension.
        Objects.requireNonNull(jdbcTemplate,
                "Spring Test не внедрил JdbcTemplate");
        Objects.requireNonNull(transactionManager,
                "Spring Test не внедрил PlatformTransactionManager");

        // Ordinary Spring Flyway does not run DatabaseMigrationMain's reviewed routine grants.
        // Restore exactly that production ACL subsection before the first shared-fixture test.
        PostgresTestMigrationBootstrap.installReviewedInvokerAcl(POSTGRES);

        int attempt = 0;
        while (true) {
            attempt++;
            try {
                TransactionTemplate cleanup = new TransactionTemplate(transactionManager);
                // Каждая попытка — отдельная транзакция. При 40P01 Spring
                // откатывает её до выхода из executeWithoutResult().
                cleanup.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                cleanup.executeWithoutResult(status -> {
                    // CASCADE also clears chat_turns, chat_quota_reservations
                    // and usage_daily_quality_rollups via their organization
                    // foreign keys. Do not truncate them again in chat fixtures.
                    jdbcTemplate.execute("""
                            TRUNCATE TABLE
                                public.erasure_request_events_v103,
                                public.erasure_requests_v103,
                                public.erasure_previews_v103,
                                public.audit_outbox,
                                public.audit_events,
                                public.refresh_tokens,
                                public.chat_messages,
                                public.chat_sessions,
                                public.usage_daily_user_model_rollups,
                                public.usage_daily_org_model_rollups,
                                public.user_ai_quotas,
                                public.organization_ai_quotas,
                                public.user_roles,
                                public.users,
                                public.organizations
                            CASCADE
                            """);

                    // Платформенная организация восстанавливается атомарно
                    // с очисткой, чтобы тест не увидел промежуточное состояние.
                    insertOrganization(
                            PLATFORM_ORGANIZATION_ID,
                            "SafeAI Platform",
                            true
                    );
                });
                return;
            } catch (RuntimeException failure) {
                // Не повторяем ошибки ограничений, некорректные миграции,
                // потерю соединения и любые SQLSTATE, кроме 40P01.
                if (!isPostgresDeadlock(failure)) {
                    throw failure;
                }
                if (attempt >= CLEANUP_MAX_ATTEMPTS) {
                    throw new IllegalStateException(
                            "Очистка PostgreSQL завершилась взаимной блокировкой после "
                                    + attempt + " попыток. Проверьте фоновые транзакции "
                                    + "и параллельные тесты.",
                            failure
                    );
                }
                log.warn(
                        "PostgreSQL deadlock (40P01) при подготовке тестовой БД: "
                                + "попытка {} из {}. Повтор только после отката транзакции.",
                        attempt, CLEANUP_MAX_ATTEMPTS, failure
                );
                pauseBeforeRetry(attempt, failure);
            }
        }
    }

    /**
     * Определяет deadlock исключительно по SQLSTATE PostgreSQL 40P01.
     * Другие нарушения ограничений, тайм-ауты и сбои подключения не повторяем.
     */
    private static boolean isPostgresDeadlock(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException) {
                for (SQLException sql = sqlException; sql != null; sql = sql.getNextException()) {
                    if (DEADLOCK_SQL_STATE.equals(sql.getSQLState())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Короткая ограниченная задержка уменьшает вероятность повторной гонки. */
    private static void pauseBeforeRetry(int attempt, Throwable previousFailure) {
        try {
            Thread.sleep(CLEANUP_RETRY_BASE_MILLIS * attempt);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Поток прерван при повторной очистке PostgreSQL",
                    previousFailure
            );
        }
    }

    protected void insertOrganization(
            UUID id,
            String name,
            boolean enabled
    ) {
        jdbcTemplate.update("""
                    insert into public.organizations (
                        id,
                        name,
                        normalized_name,
                        enabled,
                        created_at,
                        updated_at,
                        version
                    ) values (
                        ?,
                        ?,
                        public.normalize_organization_name(?),
                        ?,
                        current_timestamp,
                        current_timestamp,
                        0
                    )
                    """,
                id,
                name,
                name,
                enabled
        );
    }

    protected void insertUser(
            UUID id,
            UUID organizationId,
            String email,
            boolean enabled,
            String role,
            Instant createdAt
    ) {
        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        transaction.executeWithoutResult(status -> {
            Instant disabledAt = enabled
                    ? null
                    : createdAt.minus(Duration.ofDays(1));

            jdbcTemplate.update("""
                            insert into public.users (
                                id,
                                organization_id,
                                email,
                                password_hash,
                                full_name,
                                enabled,
                                disabled_at,
                                created_at,
                                updated_at,
                                token_version,
                                version
                            ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0)
                            """,
                    id,
                    organizationId,
                    email,
                    "encoded-password",
                    "Test User " + id,
                    enabled,
                    timestamp(disabledAt),
                    timestamp(createdAt),
                    timestamp(createdAt)
            );

            jdbcTemplate.update("""
                            insert into public.user_roles (user_id, role_id)
                            values (?, ?)
                            """,
                    id,
                    roleId(role)
            );
        });
    }

    /**
     * Создаёт активный refresh-токен для фактической версии пользователя.
     *
     * <p>Версия читается из PostgreSQL, а не задаётся постоянным нулём.
     * Проверка работает и после изменения token_version в тестовом сценарии.
     * Специализированный метод с явной версией ниже сохранён для сценариев
     * проверки отозванных или устаревших токенов.</p>
     */
    protected UUID insertActiveRefreshToken(UUID userId) {
        Objects.requireNonNull(userId, "userId не должен быть null");
        Long actualTokenVersion = jdbcTemplate.queryForObject(
                "select token_version from public.users where id = ?",
                Long.class, userId
        );
        if (actualTokenVersion == null) {
            throw new IllegalStateException(
                    "PostgreSQL вернул null для token_version пользователя " + userId
            );
        }
        return insertActiveRefreshToken(userId, actualTokenVersion);
    }

    /**
     * Создаёт refresh-токен с явно указанной версией.
     * Нужен в регрессионных тестах отзыва сессий и устаревших токенов.
     */
    protected UUID insertActiveRefreshToken(
            UUID userId,
            long issuedTokenVersion
    ) {
        Objects.requireNonNull(userId, "userId не должен быть null");
        if (issuedTokenVersion < 0) {
            throw new IllegalArgumentException(
                    "Версия refresh-токена не может быть отрицательной"
            );
        }
        Instant createdAt =
                Instant.now().minus(
                        Duration.ofHours(1)
                );

        Instant expiresAt =
                Instant.now().plus(
                        Duration.ofDays(1)
                );

        Instant familyExpiresAt =
                Instant.now().plus(
                        Duration.ofDays(30)
                );

        Long issuedOrganizationAuthVersion =
                jdbcTemplate.queryForObject("""
                                select organization.auth_version
                                from public.users app_user
                                join public.organizations organization
                                  on organization.id =
                                     app_user.organization_id
                                where app_user.id = ?
                                """,
                        Long.class,
                        userId
                );

        if (issuedOrganizationAuthVersion == null) {
            throw new IllegalStateException(
                    "Не удалось определить "
                            + "organization auth version "
                            + "для пользователя " + userId
            );
        }

        UUID familyId = UUID.randomUUID();
        jdbcTemplate.update("""
                        insert into public.refresh_tokens (
                            id,
                            user_id,
                            token_hash,
                            token_family_id,
                            replaced_by_token_id,
                            expires_at,
                            revoked_at,
                            last_used_at,
                            created_at,
                            created_by_ip,
                            user_agent,
                            issued_token_version,
                            issued_organization_auth_version,
                            family_created_at,
                            family_expires_at,
                            revocation_reason
                        ) values (
                            ?, ?, ?, ?, null,
                            ?, null, null,
                            ?, ?, ?,
                            ?, ?,
                            ?, ?,
                            null
                        )
                        """,
                UUID.randomUUID(),
                userId,
                randomSha256Hex(),
                familyId,
                timestamp(expiresAt),
                timestamp(createdAt),
                "127.0.0.1",
                "integration-test",
                issuedTokenVersion,
                issuedOrganizationAuthVersion,
                timestamp(createdAt),
                timestamp(familyExpiresAt)
        );
        return familyId;
    }

    protected void insertChatSession(
            UUID sessionId,
            UUID userId,
            UUID organizationId
    ) {
        jdbcTemplate.update("""
                        insert into public.chat_sessions (
                            id,
                            user_id,
                            organization_id,
                            title,
                            created_at,
                            updated_at,
                            version
                        ) values (?, ?, ?, ?, current_timestamp, current_timestamp, 0)
                        """,
                sessionId,
                userId,
                organizationId,
                "Integration chat"
        );
    }

    protected void insertUserQuota(UUID userId) {
        jdbcTemplate.update("""
                        insert into public.user_ai_quotas (
                            user_id,
                            enabled,
                            created_at,
                            updated_at,
                            version
                        ) values (?, true, current_timestamp, current_timestamp, 0)
                        """,
                userId
        );
    }

    protected void insertAuditDependency(
            UUID userId,
            UUID organizationId,
            String email
    ) {
        jdbcTemplate.update("""
                        insert into public.audit_events (
                            id,
                            actor_user_id,
                            actor_organization_id,
                            actor_email,
                            actor_display_name,
                            organization_id,
                            event_type,
                            details,
                            created_at
                        ) values (?, ?, ?, ?, ?, ?, 'USER_CREATED',
                                  '{}'::jsonb, current_timestamp)
                        """,
                UUID.randomUUID(),
                userId,
                organizationId,
                email,
                "Test User",
                organizationId
        );
    }

    protected void insertAuditOutboxDependency(
            UUID userId,
            UUID organizationId,
            String email
    ) {
        jdbcTemplate.update("""
                        insert into public.audit_outbox (
                            id,
                            actor_user_id,
                            actor_organization_id,
                            actor_email,
                            actor_display_name,
                            organization_id,
                            event_type,
                            details,
                            occurred_at,
                            created_at,
                            attempt_count,
                            next_attempt_at
                        ) values (?, ?, ?, ?, ?, ?, 'USER_CREATED',
                                  '{}'::jsonb, current_timestamp,
                                  current_timestamp, 0, current_timestamp)
                        """,
                UUID.randomUUID(),
                userId,
                organizationId,
                email,
                "Test User",
                organizationId
        );
    }

    protected long activeAdminCount(UUID organizationId) {
        Long count = jdbcTemplate.queryForObject("""
                        select count(*)
                        from public.users app_user
                        join public.user_roles user_role
                          on user_role.user_id = app_user.id
                        join public.roles role
                          on role.id = user_role.role_id
                        where app_user.organization_id = ?
                          and app_user.enabled = true
                          and role.name = 'ADMIN'
                        """,
                Long.class,
                organizationId
        );

        return count == null ? 0L : count;
    }

    protected boolean userExists(UUID userId) {
        Boolean exists = jdbcTemplate.queryForObject("""
                        select exists (
                            select 1
                            from public.users
                            where id = ?
                        )
                        """,
                Boolean.class,
                userId
        );

        return Boolean.TRUE.equals(exists);
    }

    protected long tokenVersion(UUID userId) {
        Long version = jdbcTemplate.queryForObject("""
                        select token_version
                        from public.users
                        where id = ?
                        """,
                Long.class,
                userId
        );

        return version == null ? -1L : version;
    }

    protected boolean userEnabled(UUID userId) {
        Boolean enabled = jdbcTemplate.queryForObject("""
                        select enabled
                        from public.users
                        where id = ?
                        """,
                Boolean.class,
                userId
        );

        return Boolean.TRUE.equals(enabled);
    }

    protected UUID roleId(String role) {
        return switch (role) {
            case "ADMIN" -> ADMIN_ROLE_ID;
            case "USER" -> USER_ROLE_ID;
            case "SUPER_ADMIN" -> SUPER_ADMIN_ROLE_ID;
            default -> throw new IllegalArgumentException(
                    "Unknown role: " + role
            );
        };
    }

    protected static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private String randomSha256Hex() {
        String value = UUID.randomUUID()
                .toString()
                .replace("-", "");
        return value + value;
    }
}
