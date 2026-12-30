package ru.safeai.gateway.chat.service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import ru.safeai.gateway.chat.integration.AbstractChatPostgresIntegrationTest;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Scope;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Target;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Review;

import java.util.Set;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.safeai.gateway.chat.service.MessageErasureInventory.inspect;

@SpringBootTest
@ActiveProfiles("test")
class MessageErasureInventoryIT extends AbstractChatPostgresIntegrationTest {
    private SafeAiUserPrincipal principal(long token, long epoch, String role) {
        return SafeAiUserPrincipal.accessTokenPrincipal(USER_ID, ORGANIZATION_ID, token, epoch,
            Set.of(new SimpleGrantedAuthority(role)));
    }

    private SafeAiUserPrincipal owner() {
        return principal(0, 0, "ROLE_USER");
    }

    @Test
    void distinguishesProviderReferencesFromStoredQueryContent() {
        UUID id = insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(), "prompt", NOW);
        UUID reply = insertCompletedAssistant(CHAT_ID, ORGANIZATION_ID, id, "answer", "COMPLETED", NOW.plusSeconds(1));
        var target = new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, reply, version(), Scope.AI_RESPONSE_CONTENT);
        var links = inspect(jdbcTemplate, owner(), target).orElseThrow().dependencies();
        assertThat(links.providerReference()).isTrue();
        assertThat(links.unmaskedQueries()).isZero();
        assertThat(links.passports()).isZero();
        assertThat(links.citations()).isZero();
        assertThat(links.needsReview()).isTrue();
    }

    @Test
    void requiresLiveMembershipAndMatchingEpochsEvenForTheOwner() {
        UUID id = insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(), "private", NOW);
        var target = new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, id, version(), Scope.MESSAGE_CONTENT);
        assertThat(MessageErasureInventory.assess(jdbcTemplate, owner(), target)).isEqualTo(Review.REVIEW_ONLY);
        for (var actor : java.util.List.of(principal(1, 0, "ROLE_USER"), principal(0, 1, "ROLE_USER"),
            principal(0, 0, "ROLE_ADMIN"), principal(0, 0, "ROLE_SUPER_ADMIN"))) {
            assertThat(MessageErasureInventory.assess(jdbcTemplate, actor, target)).isEqualTo(Review.UNAVAILABLE);
        }
        assertThat(MessageErasureInventory.assess(jdbcTemplate, null, target)).isEqualTo(Review.UNAVAILABLE);
    }

    private long version() {
        return Objects.requireNonNull(jdbcTemplate.queryForObject(
            "SELECT version FROM public.chat_sessions WHERE id=?", Long.class, CHAT_ID));
    }

    @Test
    void separatesQuestionFromAnswerWithoutChangingNeighbors() {
        UUID question = insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(), "question", NOW);
        UUID reply = insertCompletedAssistant(CHAT_ID, ORGANIZATION_ID, question, "answer", "COMPLETED", NOW.plusSeconds(1));
        insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(), "neighbor", NOW.plusSeconds(2));
        long v = version();
        var user = new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, question, v, Scope.MESSAGE_CONTENT);
        var ai = new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, reply, v, Scope.AI_RESPONSE_CONTENT);
        assertThat(MessageErasureInventory.assess(jdbcTemplate, owner(), user)).isEqualTo(Review.DEPENDENCIES);
        assertThat(MessageErasureInventory.assess(jdbcTemplate, owner(), ai)).isEqualTo(Review.DEPENDENCIES);
        assertThat(inspect(jdbcTemplate, owner(), user).orElseThrow().replies()).isEqualTo(1);
        assertThat(inspect(jdbcTemplate, owner(), ai).orElseThrow().replyTo()).isEqualTo(question);
        assertThat(inspect(jdbcTemplate, owner(), new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, reply, v,
            Scope.MESSAGE_CONTENT))).isEmpty();
        assertThat(jdbcTemplate.queryForList("""
            SELECT content FROM public.chat_messages WHERE session_id=? ORDER BY created_at
            """, String.class, CHAT_ID)).containsExactly("question", "answer", "neighbor");
    }

    @Test
    void deniesWrongIdentityChatVersionAndScope() {
        UUID id = insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(), "private", NOW);
        long v = version();
        var scope = Scope.MESSAGE_CONTENT;
        assertThat(inspect(jdbcTemplate, owner(), new Target(OTHER_ORGANIZATION_ID, USER_ID, CHAT_ID, id, v, scope))).isEmpty();
        assertThat(inspect(jdbcTemplate, owner(), new Target(ORGANIZATION_ID, OTHER_USER_ID, CHAT_ID, id, v, scope))).isEmpty();
        assertThat(inspect(jdbcTemplate, owner(), new Target(ORGANIZATION_ID, USER_ID, OTHER_CHAT_ID, id, v, scope))).isEmpty();
        assertThat(inspect(jdbcTemplate, owner(), new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, id, v + 1, scope))).isEmpty();
        assertThat(inspect(jdbcTemplate, owner(), new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, id, v,
            Scope.AI_RESPONSE_CONTENT))).isEmpty();
    }

    @Test
    void flagsActiveTurnEvenWithExpiredLease() {
        UUID request = UUID.randomUUID();
        UUID id = insertUserMessage(CHAT_ID, ORGANIZATION_ID, request, "pending", NOW);
        insertProcessingTurn(CHAT_ID, ORGANIZATION_ID, USER_ID, request, id, UUID.randomUUID(),
            NOW.plusSeconds(60), NOW.plusSeconds(1));
        var target = new Target(ORGANIZATION_ID, USER_ID, CHAT_ID, id, version(), Scope.MESSAGE_CONTENT);
        var observation = inspect(jdbcTemplate, owner(), target).orElseThrow();
        assertThat(MessageErasureInventory.assess(jdbcTemplate, owner(), target)).isEqualTo(Review.UNSETTLED);
        assertThat(observation.dependencies().providerReference()).isTrue();
        assertThat(observation.turns()).isEqualTo(1);
        assertThat(observation.unsettled()).isTrue();
    }
}
