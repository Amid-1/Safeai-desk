// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/knowledge/service/KnowledgeSignedWorkerIT.java
package ru.safeai.gateway.knowledge.service;

import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.SetBucketVersioningArgs;
import io.minio.messages.VersioningConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.audit.service.AuditEventService;
import ru.safeai.gateway.erasure.ErasureCaseMutations;
import ru.safeai.gateway.erasure.ErasureCaseService;
import ru.safeai.gateway.erasure.ErasureCaseTypes;
import ru.safeai.gateway.erasure.ErasureReviewService;
import ru.safeai.gateway.erasure.ErasureReviewTypes;
import ru.safeai.gateway.knowledge.config.KnowledgeErasureWorkerDatabaseConfig.WorkerConnections;
import ru.safeai.gateway.knowledge.rag.KnowledgeRagExecutionPermitService;
import ru.safeai.gateway.knowledge.storage.KnowledgeStorageProperties;
import ru.safeai.gateway.knowledge.storage.KnowledgeStorageType;
import ru.safeai.gateway.knowledge.storage.S3ObjectStorage;
import ru.safeai.gateway.knowledge.testsupport.KnowledgeErasureTestJournal;
import ru.safeai.gateway.testsupport.PostgresTestMigrationBootstrap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Изолированная приёмка V117: Flyway, реальный Transit OpenBao, настоящие версии S3
 * и штатный Java worker. Дев-контейнеры не подтверждают production TLS/MFA или IAM.
 */
@SpringBootTest(properties = {
        "safeai.knowledge.deletion.executor-enabled=false",
        "safeai.knowledge.base-deletion.executor-enabled=false",
        "safeai.rate-limit.ai-messages.enabled=false",
        "safeai.security.user-status-cache.enabled=false",
        "safeai.erasure.review.actor-proof-key=" + KnowledgeSignedWorkerIT.PROOF
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
@WithMockUser(roles = "ADMIN")
class KnowledgeSignedWorkerIT {
    static final String PROOF = "1111111111111111111111111111111111111111111111111111111111111111";
    private static final String ROOT_TOKEN = UUID.randomUUID().toString();
    private static final String S3_ACCESS = "drill-" + UUID.randomUUID();
    private static final String S3_SECRET = UUID.randomUUID().toString();
    private static final String VERIFIER_PASSWORD = UUID.randomUUID().toString();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final KeyPair APPROVER = generate();
    private static String issuer;
    private static String transitToken;

    // Separate cluster. An irreversible signed cutover must never affect the shared integration DB.
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("pgvector/pgvector:pg16")
            .withDatabaseName("safeai_test").withUsername("safeai").withPassword(UUID.randomUUID().toString());
    // Жизненным циклом контейнера управляет расширение JUnit Testcontainers.
    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> BAO = new GenericContainer<>(DockerImageName.parse("openbao/openbao:2.7.3"))
            .withEnv("BAO_DEV_ROOT_TOKEN_ID", ROOT_TOKEN)
            .withCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
            .withExposedPorts(8200).waitingFor(Wait.forHttp("/v1/sys/health").forPort(8200).forStatusCode(200));
    // Жизненным циклом контейнера управляет расширение JUnit Testcontainers.
    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> S3 = new GenericContainer<>(
            DockerImageName.parse("pgsty/silo:RELEASE.2026-10-18T00-00-00Z"))
            .withEnv("MINIO_ROOT_USER", S3_ACCESS).withEnv("MINIO_ROOT_PASSWORD", S3_SECRET)
            .withCommand("server", "/data", "--console-address", ":9001")
            .withExposedPorts(9000).waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).forStatusCode(200));

    private static KeyPair generate() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String approverPin() {
        return Base64.getEncoder().encodeToString(APPROVER.getPublic().getEncoded());
    }

    private static JsonNode bao(String token, String path, Map<String, ?> body) throws Exception {
        // X-Vault-Token — официальный заголовок аутентификации OpenBao.
        //noinspection UastIncorrectHttpHeaderInspection
        var builder = HttpRequest.newBuilder(URI.create("http://" + BAO.getHost() + ":" + BAO.getMappedPort(8200)
                + "/v1/" + path)).timeout(Duration.ofSeconds(10)).header("X-Vault-Token", token);
        if (body != null) {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isBetween(200, 299);
            return response.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(response.body());
        }
    }

    /** Обязательное строковое поле: отсутствующие, пустые и нестроковые значения недопустимы. */
    private static String requiredText(JsonNode node, String field) {
        return node.stringValueOpt()
                .filter(value -> !value.isBlank())
                .orElseThrow(() -> new IllegalStateException("Invalid OpenBao response field: " + field));
    }

    private static synchronized void startKeys() throws Exception {
        if (issuer != null) return;
        if (!BAO.isRunning()) BAO.start();
        bao(ROOT_TOKEN, "sys/mounts/transit", Map.of("type", "transit"));
        bao(ROOT_TOKEN, "transit/keys/knowledge", Map.of("type", "ed25519", "exportable", false));
        String rawKey = requiredText(bao(ROOT_TOKEN, "transit/keys/knowledge", null)
                .path("data").path("keys").path("1").path("public_key"), "public_key");
        byte[] raw = Base64.getDecoder().decode(rawKey.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "").replaceAll("\\s", ""));
        if (raw.length == 32) {
            byte[] der = new byte[44];
            System.arraycopy(HexFormat.of().parseHex("302a300506032b6570032100"), 0, der, 0, 12);
            System.arraycopy(raw, 0, der, 12, 32);
            raw = der;
        }
        issuer = Base64.getEncoder().encodeToString(raw);
        bao(ROOT_TOKEN, "sys/policies/acl/knowledge-drill", Map.of("policy",
                "path \"transit/sign/knowledge\" { capabilities = [\"update\"] }"));
        transitToken = requiredText(bao(ROOT_TOKEN, "auth/token/create", Map.of(
                "policies", List.of("knowledge-drill"), "no_default_policy", true, "ttl", "10m"))
                .path("auth").path("client_token"), "client_token");
        new KnowledgeSignedPermit.Trust("isolated", "knowledge", 1, 1, issuer, approverPin());
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        PostgresTestMigrationBootstrap.configureSpring(registry, DB);
        startKeys();
        registry.add("safeai.knowledge.signed.enabled", () -> true);
        registry.add("safeai.knowledge.signed.deployment", () -> "isolated");
        registry.add("safeai.knowledge.signed.key", () -> "knowledge");
        registry.add("safeai.knowledge.signed.version", () -> 1);
        registry.add("safeai.knowledge.signed.revision", () -> 1);
        registry.add("safeai.knowledge.signed.issuer-spki", () -> issuer);
        registry.add("safeai.knowledge.signed.approver-spki", KnowledgeSignedWorkerIT::approverPin);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private KnowledgeDocumentDeletionAcceptanceService acceptance;
    @Autowired private KnowledgeErasureReviewGate gate;
    @Autowired private KnowledgeRagExecutionPermitService rag;
    @Autowired private ErasureCaseService intake;
    @Autowired private ErasureCaseMutations mutations;
    @Autowired private ErasureReviewService reviews;
    @Autowired private AuditEventService audit;

    private record Target(UUID org, UUID base, UUID doc, SafeAiUserPrincipal actor, SafeAiUserPrincipal reviewer) { }

    private SafeAiUserPrincipal admin(UUID org) {
        UUID id = UUID.randomUUID();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO public.users(id,organization_id,email,password_hash,full_name,enabled,
                        created_at,updated_at,token_version,version)
                    VALUES(?,?,?,'encoded-password','Drill admin',true,now(),now(),0,0)
                    """, id, org, "signed-" + id + "@example.test");
            jdbc.update("INSERT INTO public.user_roles(user_id,role_id) SELECT ?,id FROM public.roles WHERE name='ADMIN'", id);
        });
        return SafeAiUserPrincipal.accessTokenPrincipal(id, org, 0, 0,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    }

    private Target target(String key) {
        UUID org = UUID.randomUUID(), base = UUID.randomUUID(), doc = UUID.randomUUID();
        String name = "Signed drill " + org;
        jdbc.update("""
                INSERT INTO public.organizations(id,name,normalized_name,enabled,created_at,updated_at,version)
                VALUES(?,?,public.normalize_organization_name(?),true,now(),now(),0)
                """, org, name, name);
        var actor = admin(org);
        var reviewer = admin(org);
        jdbc.update("""
                INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled)
                VALUES(?,?,'REVIEW',true)
                """, org, reviewer.getId());
        jdbc.update("""
                INSERT INTO public.knowledge_bases(id,organization_id,name,visibility,enabled,created_by_user_id,version)
                VALUES(?,?,?,'ORGANIZATION',true,?,0)
                """, base, org, "Base " + base, actor.getId());
        jdbc.update("""
                INSERT INTO public.knowledge_documents(id,organization_id,knowledge_base_id,name,enabled,created_by_user_id,version)
                VALUES(?,?,?,'Document',true,?,0)
                """, doc, org, base, actor.getId());
        jdbc.update("""
                INSERT INTO public.knowledge_document_versions(id,organization_id,knowledge_base_id,
                     document_id,version_number,original_filename,media_type,size_bytes,sha256,storage_key,created_by_user_id)
                VALUES(?,?,?,?,1,'document.txt','text/plain',6,?,?,?)
                """, UUID.randomUUID(), org, base, doc, "a".repeat(64), key, actor.getId());
        return new Target(org, base, doc, actor, reviewer);
    }

    private UUID approve(Target t, boolean base) {
        var resource = new ErasureCaseTypes.Target(base ? ErasureCaseTypes.ResourceType.KNOWLEDGE_BASE
                : ErasureCaseTypes.ResourceType.KNOWLEDGE_DOCUMENT, base ? t.base() : t.doc(),
                ErasureCaseTypes.Operation.DELETE_OBJECT, base ? "FULL_BASE" : "FULL_DOCUMENT");
        var preview = intake.preview(resource, t.actor());
        var draft = mutations.create(new ErasureCaseTypes.DraftCreate(resource, preview.previewId(),
                preview.previewDigest(), preview.expectedResourceVersion(), "OWNER_REQUEST"),
                UUID.randomUUID().toString(), t.actor());
        mutations.submit(draft.requestId(), 0, UUID.randomUUID().toString(), t.actor());
        reviews.decide(draft.requestId(), 0, UUID.randomUUID().toString(),
                new ErasureReviewTypes.DecisionBody("APPROVED_REVIEW_ONLY", "VERIFIED_OWNER_REQUEST"), t.reviewer());
        return draft.requestId();
    }

    private void sign(JdbcTemplate verifier, UUID operation, UUID request, boolean validApproval) throws Exception {
        UUID nonce = UUID.randomUUID();
        long issued = Instant.now().getEpochSecond(), expires = issued + 240;
        String plan = Objects.requireNonNull(
                verifier.queryForObject("SELECT knowledge_guard.plan(?,?,?,?,?)",
                        String.class, operation, request, nonce, issued, expires),
                "Missing Knowledge signing plan");
        String labPrefix = "SAFEAI-KNOWLEDGE-LAB-1|";
        assertThat(plan).startsWith(labPrefix);
        String body = "SAFEAI-KNOWLEDGE-PERMIT-2|isolated|knowledge|1|" + issuer + "|"
                + plan.substring(labPrefix.length()) + "|1|" + approverPin();
        byte[] bytes = body.getBytes(StandardCharsets.US_ASCII);
        var sig = Signature.getInstance("Ed25519");
        sig.initSign(APPROVER.getPrivate());
        sig.update(("SAFEAI-KNOWLEDGE-APPROVAL-2|" +
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
                .getBytes(StandardCharsets.US_ASCII));
        byte[] approval = sig.sign();
        if (!validApproval) approval[0] ^= 1;
        String record = "SELECT knowledge_guard.record_v116(?,?,?,?,?,?,?,?)";
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertThat(verifier.queryForObject(record, String.class, operation, request, nonce, issued, expires,
                body, approval, null)).isEqualTo(digest);
        String signed = requiredText(bao(transitToken, "transit/sign/knowledge",
                Map.of("input", Base64.getEncoder().encodeToString(bytes), "key_version", 1))
                .path("data").path("signature"), "signature");
        assertThat(signed).startsWith("vault:v1:");
        byte[] signature = Base64.getDecoder().decode(signed.substring("vault:v1:".length()));
        assertThat(verifier.queryForObject(record, String.class, operation, request, nonce, issued, expires,
                body, approval, signature)).isEqualTo(digest);
    }

    @Test
    void rejectsMalformedOpenBaoResponseFields() {
        for (String body : List.of("{}", "{\"value\":null}", "{\"value\":42}",
                "{\"value\":true}", "{\"value\":[]}", "{\"value\":{}}",
                "{\"value\":\"\"}", "{\"value\":\"   \"}")) {
            JsonNode field = JSON.readTree(body).path("value");
            assertThatThrownBy(() -> requiredText(field, "value"))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(requiredText(JSON.readTree("{\"value\":\"vault:v1:example\"}").path("value"), "value"))
                .isEqualTo("vault:v1:example");
    }

    @Test
    void actualTransitSignatureControlsActualVersionPurgeAndTamperPreservesData() throws Exception {
        PostgresTestMigrationBootstrap.installReviewedInvokerAcl(DB);
        jdbc.update("""
                INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret)
                VALUES(1,decode(?,'hex')) ON CONFLICT(key_id) DO UPDATE SET secret=EXCLUDED.secret
                """, PROOF);
        jdbc.update("INSERT INTO knowledge_guard.trust_v116 VALUES(1,'isolated','knowledge',1,?,?,true)",
                issuer, approverPin());
        jdbc.update("INSERT INTO knowledge_guard.mode_v117(deployment,activation_id) VALUES('isolated',?)",
                UUID.randomUUID());
        // Random disposable credential, only for local Testcontainers verifier.
        jdbc.execute("ALTER ROLE safeai_knowledge_verifier LOGIN PASSWORD '" + VERIFIER_PASSWORD + "'");
        JdbcTemplate verifier = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(),
                "safeai_knowledge_verifier", VERIFIER_PASSWORD));
        String endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        String bucket = "signed-drill-" + UUID.randomUUID();
        try (var client = MinioClient.builder().endpoint(endpoint).credentials(S3_ACCESS, S3_SECRET).build();
             var worker = new WorkerConnections(DB.getJdbcUrl(), "safeai_knowledge_erasure_worker",
                     "test-only-knowledge-worker-password")) {
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            client.setBucketVersioning(SetBucketVersioningArgs.builder().bucket(bucket)
                    .config(new VersioningConfiguration(VersioningConfiguration.Status.ENABLED, false)).build());
            var storage = new S3ObjectStorage(new KnowledgeStorageProperties(KnowledgeStorageType.S3,
                    null, 26214400L, endpoint, S3_ACCESS, S3_SECRET, bucket));
            try {
                var executor = new KnowledgeDocumentDeletionExecutor(worker.jdbc(), worker.transactionManager(),
                        storage, rag, KnowledgeErasureTestJournal.INSTANCE);
                executor.installReviewGate(gate);
                for (boolean valid : new boolean[]{true, false}) {
                    String key = "signed/" + UUID.randomUUID();
                    storage.put(key, new ByteArrayInputStream("first".getBytes(StandardCharsets.UTF_8)));
                    storage.put(key, new ByteArrayInputStream("second".getBytes(StandardCharsets.UTF_8)));
                    storage.delete(key);
                    String neighbor = key + "-neighbor";
                    storage.put(neighbor, new ByteArrayInputStream("neighbor".getBytes(StandardCharsets.UTF_8)));
                    Target t = target(key);
                    UUID request = approve(t, false);
                    var operation = acceptance.accept(t.base(), t.doc(), 0, UUID.randomUUID().toString(), t.actor()).operationId();
                    sign(verifier, operation, request, valid);
                    assertThat(exactVersions(client, bucket, key)).isEqualTo(3);
                    executor.pollOperation(operation);
                    executor.pollOperation(operation); // no replay with the same signed permit
                    assertThat(jdbc.queryForObject("SELECT state FROM public.knowledge_document_deletions_v78 WHERE id=?",
                            String.class, operation)).isEqualTo(valid ? "DELETED" : "NEEDS_REVIEW");
                    assertThat(exactVersions(client, bucket, key)).isEqualTo(valid ? 0 : 3);
                    assertThat(exactVersions(client, bucket, neighbor)).isEqualTo(1);
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_guard.execution_v117 WHERE op=? AND completed_at IS NOT NULL",
                            Long.class, operation)).isEqualTo(valid ? 1L : 0L);
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.knowledge_documents WHERE id=?",
                            Long.class, t.doc())).isEqualTo(valid ? 0L : 1L);
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.knowledge_erasure_commit_outbox_v89 WHERE operation_id=?",
                            Long.class, operation)).isEqualTo(valid ? 1L : 0L);
                    if (valid) {
                        UUID parentRequest = approve(t, true);
                        Long version = jdbc.queryForObject("SELECT version FROM public.knowledge_bases WHERE id=?",
                                Long.class, t.base());
                        var service = new KnowledgeBaseDeletionService(jdbc, audit, true, true, true, true);
                        service.installReviewGate(gate);
                        var parent = java.util.Objects.requireNonNull(new TransactionTemplate(transactions).execute(tx ->
                                service.accept(t.base(), java.util.Objects.requireNonNull(version),
                                        UUID.randomUUID().toString(), t.actor()))).operationId();
                        sign(verifier, parent, parentRequest, true);
                        var baseExecutor = new KnowledgeBaseDeletionExecutor(worker.jdbc(),
                                worker.transactionManager(), true, rag, KnowledgeErasureTestJournal.INSTANCE);
                        baseExecutor.installReviewGate(gate);
                        baseExecutor.processOperation(parent);
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM public.knowledge_bases WHERE id=?",
                                Long.class, t.base())).isZero();
                        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_guard.execution_v117 WHERE op=? AND completed_at IS NOT NULL",
                                Long.class, parent)).isEqualTo(1L);
                    }
                }
            } finally {
                ReflectionTestUtils.invokeMethod(storage, "closeClient");
            }
        }
    }

    private static long exactVersions(MinioClient client, String bucket, String key) throws Exception {
        long count = 0;
        for (var item : client.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(key)
                .recursive(true).includeVersions(true).build())) {
            if (item.get().objectName().equals(key)) count++;
        }
        return count;
    }
}
