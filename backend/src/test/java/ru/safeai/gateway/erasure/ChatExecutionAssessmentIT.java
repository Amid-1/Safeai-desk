// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/ChatExecutionAssessmentIT.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.safeai.gateway.common.exception.ResourceNotFoundException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.erasure.ErasureCaseTypes.*;
import ru.safeai.gateway.erasure.ErasureReviewTypes.*;
import ru.safeai.gateway.testsupport.AbstractPostgresIntegrationTest;
import ru.safeai.gateway.testsupport.PostgresTestMigrationBootstrap;

import java.sql.Connection;
import java.sql.SQLException;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.safeai.gateway.erasure.ChatExecutionAssessment.Blocker.*;

/** Actual V86/V102/V103/V105 PostgreSQL. No execution flags enabled. */
@ActiveProfiles("test")
class ChatExecutionAssessmentIT extends AbstractPostgresIntegrationTest {
    private static final String TEST_PROOF = "11".repeat(32);
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("safeai.erasure.review.actor-proof-key", () -> TEST_PROOF);
    }
    @Autowired ErasureCaseService intake;
    @Autowired ErasureCaseMutations mutations;
    @Autowired ErasureReviewService reviews;
    @Autowired ChatExecutionAssessment gate;
    private final UUID org = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID reviewer = UUID.randomUUID();
    private final UUID legal = UUID.randomUUID();
    private final UUID chat = UUID.randomUUID();
    private boolean originalPolicy;
    private boolean restorePolicy;

    @BeforeEach void fixture() {
        originalPolicy = Objects.requireNonNull(jdbcTemplate.queryForObject(
                "SELECT chat_allowed FROM public.platform_erasure_policy_v102 WHERE singleton",Boolean.class));
        restorePolicy = true;
        jdbcTemplate.update("UPDATE public.platform_erasure_policy_v102 SET chat_allowed=true WHERE singleton");
        jdbcTemplate.update("""
                INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret)
                VALUES (1,decode(?,'hex')) ON CONFLICT(key_id) DO UPDATE SET secret=EXCLUDED.secret
                """, TEST_PROOF);
        insertOrganization(org, "R3a assessment " + org, true);
        for (UUID id : List.of(owner, reviewer, legal)) {
            insertUser(id, org, "r3a-"+id+"@example.test", true,
                    id.equals(owner) ? "USER" : "ADMIN", Instant.now().minusSeconds(600));
        }
        insertChatSession(chat, owner, org);
        jdbcTemplate.update("""
                INSERT INTO public.chat_messages(id,session_id,organization_id,role,content,client_request_id,
                    created_at,status,usage_status,pricing_status)
                VALUES (?,?,?,'USER','R3A_PRESERVE_TEST',?,clock_timestamp(),'COMPLETED','NOT_APPLICABLE','NOT_APPLICABLE')
                """, UUID.randomUUID(), chat, org, UUID.randomUUID());
        jdbcTemplate.update("""
                UPDATE public.chat_sessions SET archived_at=clock_timestamp(),
                    archived_by_user_id=?,version=version+1 WHERE id=?
                """, owner, chat);
        grant(reviewer, "REVIEW");
        grant(legal, "LEGAL");
    }

    @AfterEach void restorePolicyFixture() {
        if (restorePolicy) jdbcTemplate.update(
                "UPDATE public.platform_erasure_policy_v102 SET chat_allowed=? WHERE singleton",originalPolicy);
    }

    private void grant(UUID id, String authority) {
        jdbcTemplate.update("""
                INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled)
                VALUES (?,?,?,true)
                """, org, id, authority);
    }

    private SafeAiUserPrincipal actor(UUID id, UUID organization, String role) {
        return SafeAiUserPrincipal.accessTokenPrincipal(id, organization, 0, 0,
                List.of(new SimpleGrantedAuthority("ROLE_"+role)));
    }
    private SafeAiUserPrincipal owner() { return actor(owner, org, "USER"); }
    private static String key() { return "r3a-assessment-"+UUID.randomUUID(); }

    private UUID submitted() {
        var target = new Target(ResourceType.CHAT, chat, Operation.REDACT_CONTENT, "FULL_CHAT_CONTENT");
        var preview = intake.preview(target, owner());
        var created = mutations.create(new DraftCreate(target,preview.previewId(),preview.previewDigest(),
                preview.expectedResourceVersion(),"SELF_REQUEST"),key(),owner());
        mutations.submit(created.requestId(),0,key(),owner());
        return created.requestId();
    }
    private void approve(UUID id) {
        reviews.decide(id,0,key(),new DecisionBody("APPROVED_REVIEW_ONLY","VERIFIED_OWNER_REQUEST"),
                actor(reviewer,org,"ADMIN"));
    }
    private void noIntent() {
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM public.chat_erasure_operations_v86 WHERE chat_id=?",
                Long.class,chat)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT erasure_state FROM public.chat_sessions WHERE id=?",
                String.class,chat)).isEqualTo("AVAILABLE");
        assertThat(jdbcTemplate.queryForObject("SELECT title FROM public.chat_sessions WHERE id=?",
                String.class,chat)).isEqualTo("Integration chat");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM public.chat_messages WHERE session_id=? AND content='R3A_PRESERVE_TEST'",
                Long.class,chat)).isEqualTo(1L);
    }

    @Test void pendingAndApprovedAreBothNonExecutableAndReadOnly() {
        UUID id = submitted();
        var pending = gate.assess(id,owner());
        assertThat(pending.blockers()).contains(REVIEW_NOT_APPROVED);
        assertThat(pending.binding()).isEmpty();
        approve(id);
        var approved = gate.assess(id,owner());
        assertThat(approved.blockers()).contains(VERIFIED_IDENTITY_REQUIRED, FROZEN_MANIFEST_REQUIRED,
                INDEPENDENT_EXECUTION_AUTHORITY_REQUIRED, UNIFIED_DB_EXECUTION_GATE_REQUIRED);
        assertThat(approved.binding()).isPresent();
        assertThat(approved.binding().orElseThrow().chatId()).isEqualTo(chat);
        assertThat(approved.permitIssued()).isFalse();
        assertThat(approved.executionAvailable()).isFalse();
        assertThat(gate.assess(id,owner())).isEqualTo(approved);
        noIntent();
    }

    @Test void holdInvalidatesObservationEvenIfAnotherCaseTargetsSameChat() {
        UUID id = submitted();
        approve(id);
        UUID otherCase = submitted();
        reviews.hold(otherCase,0,key(),new HoldBody("LEGAL_REQUEST"),actor(legal,org,"ADMIN"));
        var result = gate.assess(id,owner());
        assertThat(result.blockers()).contains(LEGAL_HOLD_V105);
        assertThat(result.binding()).isEmpty();
        noIntent();
    }

    @Test void grantRevocationAndChangedChatInvalidateObservation() {
        UUID id = submitted();
        approve(id);
        jdbcTemplate.update("""
                UPDATE public.erasure_review_authorities_v105 SET enabled=false
                WHERE organization_id=? AND user_id=? AND authority='REVIEW'
                """,org,reviewer);
        jdbcTemplate.update("UPDATE public.chat_sessions SET version=version+1 WHERE id=?",chat);
        var result = gate.assess(id,owner());
        assertThat(result.blockers()).contains(APPROVER_NOT_CURRENTLY_AUTHORIZED,RESOURCE_CHANGED);
        assertThat(result.binding()).isEmpty();
        noIntent();
    }

    @Test void v86HoldAndPlatformPauseAreIndependent() {
        UUID id = submitted();
        approve(id);
        jdbcTemplate.update("""
                INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code)
                VALUES (?,?,?,'LEGAL_REQUEST')
                """,UUID.randomUUID(),chat,org);
        jdbcTemplate.update("UPDATE public.platform_erasure_policy_v102 SET chat_allowed=false WHERE singleton");
        var result = gate.assess(id,owner());
        assertThat(result.blockers()).contains(LEGAL_HOLD_V86,POLICY_NOT_ALLOWED);
        assertThat(result.binding()).isEmpty();
        noIntent();
    }

    @Test void withdrawalCannotBecomeExecutionAuthority() {
        UUID id = submitted();
        approve(id);
        mutations.withdraw(id,1,key(),owner());
        var result = gate.assess(id,owner());
        assertThat(result.blockers()).contains(CASE_NOT_SUBMITTED,REVIEW_NOT_APPROVED);
        assertThat(result.binding()).isEmpty();
        noIntent();
    }

    @Test void staleOwnerTokenAndOrganizationVersionAreDenied() {
        UUID id = submitted();
        approve(id);
        var staleUser = SafeAiUserPrincipal.accessTokenPrincipal(owner,org,1,0,owner().getAuthorities());
        var staleOrg = SafeAiUserPrincipal.accessTokenPrincipal(owner,org,0,1,owner().getAuthorities());
        assertThatThrownBy(() -> gate.assess(id,staleUser)).isInstanceOf(ForbiddenOperationException.class);
        assertThatThrownBy(() -> gate.assess(id,staleOrg)).isInstanceOf(ForbiddenOperationException.class);
        noIntent();
    }

    @Test void sameTenantAdminAndForeignOwnerCannotReadObservation() {
        UUID id = submitted();
        approve(id);
        assertThatThrownBy(() -> gate.assess(id,actor(reviewer,org,"ADMIN")))
                .isInstanceOf(ResourceNotFoundException.class);
        UUID foreignOrg=UUID.randomUUID(), foreign=UUID.randomUUID();
        insertOrganization(foreignOrg,"R3a foreign "+foreignOrg,true);
        insertUser(foreign,foreignOrg,"r3a-"+foreign+"@example.test",true,"USER",Instant.now().minusSeconds(600));
        assertThatThrownBy(() -> gate.assess(id,actor(foreign,foreignOrg,"USER")))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> gate.assess(UUID.randomUUID(),owner()))
                .isInstanceOf(ResourceNotFoundException.class);
        noIntent();
    }

    // Real V110 function and test-only LOGIN credentials from the existing disposable
    // Testcontainers bootstrap. No ALTER ROLE, ACL changes or runtime endpoints.
    private DriverManagerDataSource authoritySource() {
        return new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                "safeai_erasure_authority_source", "test-only-v109-source-password");
    }

    private void executionGrant(UUID grantId, String event) throws SQLException {
        executionGrant(grantId,event,600);
    }

    private void executionGrant(UUID grantId, String event, int ttlSeconds) throws SQLException {
        // Only the offline fixture migrator can insert a grant event. The source
        // under test never receives this connection or its credentials.
        try (var c = PostgresTestMigrationBootstrap.migrationDataSource(POSTGRES).getConnection();
             var st = c.prepareStatement("""
                INSERT INTO public.erasure_execution_grant_events_v109
                    (event_id,organization_id,approver_id,grant_id,event_type,
                     operator_ref,approval_ref,approval_digest,expires_at)
                VALUES (?,?,?,?,?,?,?,?,clock_timestamp()+make_interval(secs=>?))
                """)) {
            st.setObject(1, UUID.randomUUID()); st.setObject(2, org); st.setObject(3, legal);
            st.setObject(4, grantId); st.setString(5, event);
            st.setObject(6, UUID.randomUUID()); st.setObject(7, UUID.randomUUID());
            st.setString(8, "a".repeat(64)); st.setInt(9,ttlSeconds);
            assertThat(st.executeUpdate()).isEqualTo(1);
        }
    }

    private UUID approvedAuthorityCase(UUID grantId) throws SQLException {
        PostgresTestMigrationBootstrap.verifyMigratedSchema(jdbcTemplate, false);
        UUID request = submitted();
        approve(request);
        executionGrant(grantId, "GRANTED");
        return request;
    }

    private static void deniedSql(Connection c, String sql, String state) {
        SQLException error = assertThrows(SQLException.class, () -> {
            try (var st = c.createStatement()) { st.execute(sql); }
        });
        assertThat(error.getSQLState()).isEqualTo(state);
    }

    @Test void v110IndependentJdbcSourceObservesAndRevocationIsImmediate() throws Exception {
        UUID grantId = UUID.randomUUID();
        UUID request = approvedAuthorityCase(grantId);
        var reader = new ChatExecutionAuthorityReader(authoritySource());
        var first = reader.observe(request, org, legal).orElseThrow();
        var second = reader.observe(request, org, legal).orElseThrow();
        assertThat(first.requestId()).isEqualTo(request);
        assertThat(first.organizationId()).isEqualTo(org);
        assertThat(first.ownerId()).isEqualTo(owner);
        assertThat(first.reviewerId()).isEqualTo(reviewer);
        assertThat(first.approverId()).isEqualTo(legal);
        assertThat(first.chatId()).isEqualTo(chat);
        assertThat(first.grantId()).isEqualTo(grantId);
        assertThat(first.grantRevision()).isEqualTo(1L);
        assertThat(first.grantExpiresAt()).isAfter(first.observedAt());
        assertThat(second.observedAt()).isAfterOrEqualTo(first.observedAt());
        assertThat(second.grantId()).isEqualTo(first.grantId());
        assertThat(second.grantRevision()).isEqualTo(first.grantRevision());
        assertThat(second.grantExpiresAt()).isEqualTo(first.grantExpiresAt());
        assertThat(second.authorityEpoch()).isEqualTo(first.authorityEpoch());
        assertThat(reader.observe(request, UUID.randomUUID(), legal)).isEmpty();
        assertThat(reader.observe(request, org, owner)).isEmpty();
        assertThat(reader.observe(UUID.randomUUID(), org, legal)).isEmpty();
        executionGrant(grantId, "REVOKED");
        assertThat(reader.observe(request, org, legal)).isEmpty();
        UUID replacement = UUID.randomUUID();
        executionGrant(replacement, "GRANTED");
        var after = reader.observe(request, org, legal).orElseThrow();
        assertThat(after.grantId()).isEqualTo(replacement);
        assertThat(after.grantRevision()).isEqualTo(3L);
        assertThat(after.authorityEpoch()).isGreaterThan(first.authorityEpoch());
        noIntent();
    }

    @Test void v110AuthoritySourceHasOnlyFunctionPrivilegeAndRealIsolationCheck() throws Exception {
        UUID request = approvedAuthorityCase(UUID.randomUUID());
        var source = authoritySource();
        assertThat(new ChatExecutionAuthorityReader(source).observe(request,org,legal)).isPresent();
        try (var c = source.getConnection()) {
            assertThat(c.getAutoCommit()).isTrue();
            assertThat(c.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
            deniedSql(c,"SELECT * FROM public.erasure_execution_grant_events_v109","42501");
            deniedSql(c,"SELECT * FROM public.users","42501");
            deniedSql(c,"UPDATE public.erasure_execution_grant_events_v109 SET approval_digest=approval_digest","42501");
            deniedSql(c,"CREATE TEMP TABLE authority_forbidden(id int)","42501");
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            deniedSql(c,"SET ROLE safeai_migrator","42501");
            SQLException isolationFailure = assertThrows(SQLException.class, () -> {
                try (var st = c.prepareStatement("SELECT * FROM public.observe_execution_authority_v109(?,?,?)")) {
                    st.setObject(1,request); st.setObject(2,org); st.setObject(3,legal);
                    st.executeQuery().close();
                }
            });
            assertThat(isolationFailure.getSQLState()).isEqualTo("23514");
        }
        // Authenticate as the actual application login, never SET ROLE from root.
        var app = new DriverManagerDataSource(POSTGRES.getJdbcUrl(),"safeai_app","test-only-app-password");
        SQLException rejected = assertThrows(SQLException.class,
                () -> new ChatExecutionAuthorityReader(app).observe(request,org,legal));
        assertThat(rejected.getSQLState()).isEqualTo("42501");
        noIntent();
    }

    @Test void v110AuthoritySourceDeniesNewHold() throws Exception {
        UUID request = approvedAuthorityCase(UUID.randomUUID());
        var reader = new ChatExecutionAuthorityReader(authoritySource());
        assertThat(reader.observe(request,org,legal)).isPresent();
        jdbcTemplate.update("""
                INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code)
                VALUES (?,?,?,'LEGAL_REQUEST')
                """, UUID.randomUUID(),chat,org);
        assertThat(reader.observe(request,org,legal)).isEmpty();
        noIntent();
    }

    @Test void v110AuthoritySourceDeniesChangedResourceVersion() throws Exception {
        UUID request = approvedAuthorityCase(UUID.randomUUID());
        var reader = new ChatExecutionAuthorityReader(authoritySource());
        assertThat(reader.observe(request,org,legal)).isPresent();
        jdbcTemplate.update("UPDATE public.chat_sessions SET version=version+1 WHERE id=?",chat);
        assertThat(reader.observe(request,org,legal)).isEmpty();
        noIntent();
    }

    @Test void v110AuthoritySourceDeniesChangedUserVersion() throws Exception {
        UUID request = approvedAuthorityCase(UUID.randomUUID());
        var reader = new ChatExecutionAuthorityReader(authoritySource());
        assertThat(reader.observe(request,org,legal)).isPresent();
        jdbcTemplate.update("UPDATE public.users SET token_version=token_version+1 WHERE id=?",legal);
        assertThat(reader.observe(request,org,legal)).isEmpty();
        noIntent();
    }

    @Test void v110AuthoritySourceDeniesChangedOrganizationVersion() throws Exception {
        UUID request = approvedAuthorityCase(UUID.randomUUID());
        var reader = new ChatExecutionAuthorityReader(authoritySource());
        assertThat(reader.observe(request,org,legal)).isPresent();
        jdbcTemplate.update("UPDATE public.organizations SET auth_version=auth_version+1 WHERE id=?",org);
        assertThat(reader.observe(request,org,legal)).isEmpty();
        noIntent();
    }

    @Test void v110AuthoritySourceDeniesRevokedReviewer() throws Exception {
        UUID request = approvedAuthorityCase(UUID.randomUUID());
        var reader = new ChatExecutionAuthorityReader(authoritySource());
        assertThat(reader.observe(request,org,legal)).isPresent();
        jdbcTemplate.update("""
                UPDATE public.erasure_review_authorities_v105 SET enabled=false
                WHERE organization_id=? AND user_id=? AND authority='REVIEW'
                """,org,reviewer);
        assertThat(reader.observe(request,org,legal)).isEmpty();
        noIntent();
    }
    @Test void v110AuthoritySourceDeniesWithdrawnCase() throws Exception {
        UUID request = approvedAuthorityCase(UUID.randomUUID());
        var reader = new ChatExecutionAuthorityReader(authoritySource());
        assertThat(reader.observe(request,org,legal)).isPresent();
        mutations.withdraw(request,1,key(),owner());
        assertThat(reader.observe(request,org,legal)).isEmpty();
        noIntent();
    }

    @Test void v110AuthoritySourceDeniesExpiredGrant() throws Exception {
        UUID request = submitted();
        approve(request);
        executionGrant(UUID.randomUUID(),"GRANTED",10);
        var reader = new ChatExecutionAuthorityReader(authoritySource());
        var before = reader.observe(request,org,legal).orElseThrow();
        // Wait on the disposable DB clock, not an arbitrary client-side delay.
        assertThat(jdbcTemplate.queryForObject("SELECT 1 FROM pg_sleep_until(?::timestamptz)",Integer.class,
                before.grantExpiresAt().atOffset(java.time.ZoneOffset.UTC))).isEqualTo(1);
        assertThat(reader.observe(request,org,legal)).isEmpty();
        noIntent();
    }
}
