package ru.safeai.gateway.chat.service;

import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import ru.safeai.gateway.auth.service.JwtService;
import ru.safeai.gateway.chat.integration.AbstractChatPostgresIntegrationTest;
import ru.safeai.gateway.chat.service.MessageErasureRequests.State;
import ru.safeai.gateway.chat.service.MessageErasureRequests.View;
import ru.safeai.gateway.common.security.AccessTokenSubject;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** V114, real Spring Security/JWT and PostgreSQL. No permission to execute a deletion. */
@ActiveProfiles("test")
class MessageErasureHttpIT extends AbstractChatPostgresIntegrationTest {
    private static final String AUTH = HttpHeaders.AUTHORIZATION;
    private static final String KEY = "Idempotency-Key";
    private static final String TAG = "If-Match";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    @Autowired JwtService jwt;
    private MockMvc mvc;
    private String bearer;
    private UUID message;
    private String url;

    @DynamicPropertySource
    static void enableIntake(DynamicPropertyRegistry registry) {
        registry.add("safeai.erasure.message.requests.enabled", () -> "true");
    }

    private String token(UUID user, UUID organization, String role) {
        return "Bearer " + jwt.generateToken(new AccessTokenSubject(user, organization, 0, 0,
                Set.of(role), insertActiveRefreshToken(user, 0L)));
    }

    @BeforeEach
    void prepareMvc() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
        bearer = token(USER_ID, ORGANIZATION_ID, "USER");
        message = insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(), "private-prompt", NOW);
        url = endpoint(CHAT_ID, message);
    }

    private static String endpoint(UUID chat, UUID id) {
        return "/api/chats/" + chat + "/messages/" + id + "/erasure";
    }

    private static String tag(View view) {
        return "\"" + view.revision() + "\"";
    }

    private ResultActions send(String path, View prior, UUID key) throws Exception {
        return mvc.perform(post(path).header(AUTH, bearer).header(TAG, tag(prior)).header(KEY, key.toString()));
    }

    private View read(String path) throws Exception {
        return view(mvc.perform(get(path).header(AUTH, bearer)));
    }

    private View view(ResultActions actions) throws Exception {
        var response = actions.andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.executionAvailable").value(false))
                .andExpect(jsonPath("$.completionProven").value(false))
                .andReturn().getResponse();
        var body = response.getContentAsByteArray();
        assertEquals(9, JSON.readTree(body).size());
        var result = JSON.readValue(body, View.class);
        assertEquals(tag(result), response.getHeader(HttpHeaders.ETAG));
        assertTrue(result.revision().matches("[a-f0-9]{64}"));
        return result;
    }

    @Test
    void submitsAndWithdrawsWithoutChangingContent() throws Exception {
        mvc.perform(get("/api/chats/message-erasure/capability").header(AUTH, bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.requestsEnabled").value(true))
                .andExpect(jsonPath("$.executionAvailable").value(false));
        UUID reply = insertCompletedAssistant(CHAT_ID, ORGANIZATION_ID, message, "private-answer",
                "COMPLETED", NOW.plusSeconds(1));
        String answer = endpoint(CHAT_ID, reply);
        ResultActions preview = mvc.perform(get(url).header(AUTH, bearer));
        View initial = view(preview);
        assertEquals(CHAT_ID, initial.chatId());
        assertEquals(message, initial.messageId());
        assertEquals("MESSAGE_CONTENT", initial.scope());
        assertEquals(State.NONE, initial.state());
        assertNull(initial.requestId());
        assertTrue(initial.submissionAvailable());
        UUID submit = UUID.randomUUID();
        ResultActions submission = send(url, initial, submit);
        View submitted = view(submission);
        assertEquals(State.SUBMITTED, submitted.state());
        assertNotNull(submitted.requestId());
        assertFalse(submitted.submissionAvailable());
        assertEquals(submitted, read(url));
        assertEquals(submitted, view(send(url, initial, submit)));
        View other = read(answer);
        assertEquals("AI_RESPONSE_CONTENT", other.scope());
        assertEquals(State.NONE, other.state());
        var acceptedReply = view(send(answer, other, UUID.randomUUID()));
        assertEquals(State.SUBMITTED, acceptedReply.state());
        assertNotEquals(submitted.requestId(), acceptedReply.requestId());
        UUID cancel = UUID.randomUUID();
        ResultActions withdrawal = send(url + "/withdraw", submitted, cancel);
        View withdrawn = view(withdrawal);
        assertEquals(State.WITHDRAWN, withdrawn.state());
        assertEquals(submitted.requestId(), withdrawn.requestId());
        assertEquals(withdrawn, view(send(url + "/withdraw", submitted, cancel)));
        assertEquals(acceptedReply, read(answer));
        View next = view(send(url, withdrawn, UUID.randomUUID()));
        assertNotEquals(withdrawn.requestId(), next.requestId());
        send(url + "/withdraw", submitted, cancel).andExpect(status().isConflict());
        assertEquals(next, read(url));
        assertEquals(List.of("private-prompt", "private-answer"), jdbcTemplate.queryForList(
                "SELECT content FROM public.chat_messages WHERE session_id=? ORDER BY created_at", String.class, CHAT_ID));
        assertEquals(0, jdbcTemplate.queryForObject("""
                SELECT (SELECT count(*) FROM public.message_admission_r3b)
                     + (SELECT count(*) FROM public.message_journal_r3b)
                     + (SELECT count(*) FROM public.chat_erasure_operations_v86)
                     + (SELECT count(*) FROM public.erasure_requests_v103)
                """, Integer.class));
        // The combined run passes ONLY these three public JSON responses from
        // this disposable fixture to the UI parser, never JWTs or request headers.
        if ("1".equals(System.getenv("SAFEAI_MESSAGE_UI_CONTRACT"))) {
            var responses = JSON.createArrayNode();
            for (var action : List.of(preview, submission, withdrawal)) {
                responses.add(JSON.readTree(action.andReturn().getResponse().getContentAsByteArray()));
            }
            Files.write(Path.of("target", "message-ui-contract.json"), JSON.writeValueAsBytes(responses),
                    StandardOpenOption.CREATE_NEW);
        }
        System.out.println("MESSAGE API JDBC JWT V114 REQUESTS PASS");
    }

    @Test
    void protectsOtherChatsAndTenants() throws Exception {
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        var current = read(url);
        UUID admin = UUID.randomUUID();
        insertUser(admin, ORGANIZATION_ID, "message-admin@example.test", true, "ADMIN", NOW);
        for (String stranger : List.of(token(OTHER_USER_ID, OTHER_ORGANIZATION_ID, "USER"),
                token(admin, ORGANIZATION_ID, "ADMIN"))) {
            mvc.perform(get(url).header(AUTH, stranger)).andExpect(status().isNotFound());
            mvc.perform(post(url).header(AUTH, stranger).header(TAG, tag(current)).header(KEY, UUID.randomUUID()))
                    .andExpect(status().isNotFound());
        }
        mvc.perform(get(endpoint(OTHER_CHAT_ID, message)).header(AUTH, bearer)).andExpect(status().isNotFound());
        mvc.perform(get(endpoint(CHAT_ID, UUID.randomUUID())).header(AUTH, bearer)).andExpect(status().isNotFound());
        assertEquals(current, read(url));
        mvc.perform(post("/api/chats/" + CHAT_ID + "/archive").header(AUTH, bearer))
                .andExpect(status().isNoContent());
        mvc.perform(get(url).header(AUTH, bearer)).andExpect(status().isNotFound());
    }

    @Test
    void rejectsStaleInputAndConflictingRetries() throws Exception {
        View initial = read(url);
        jdbcTemplate.update("UPDATE public.chat_sessions SET version=version+1 WHERE id=?", CHAT_ID);
        send(url, initial, UUID.randomUUID()).andExpect(status().isConflict());
        var current = read(url);
        UUID key = UUID.randomUUID();
        View sent = view(send(url, current, key));
        send(url, initial, key).andExpect(status().isConflict());
        send(url, current, UUID.randomUUID()).andExpect(status().isConflict());
        send(url + "/withdraw", sent, key).andExpect(status().isConflict());
        String other = endpoint(CHAT_ID, insertUserMessage(CHAT_ID, ORGANIZATION_ID, UUID.randomUUID(),
                "second", NOW.plusSeconds(1)));
        send(other, read(other), key).andExpect(status().isConflict());
        send(other, current, UUID.randomUUID()).andExpect(status().isConflict());
        assertEquals(State.NONE, read(other).state());
        assertEquals(sent.requestId(), read(url).requestId());
    }

    @Test
    void refusesSubmissionUnderHoldButAllowsWithdrawal() throws Exception {
        View sent = view(send(url, read(url), UUID.randomUUID()));
        jdbcTemplate.update("""
                INSERT INTO public.chat_retention_holds_v86(id,chat_id,organization_id,reason_code)
                VALUES(?,?,?,'LEGAL_HOLD')
                """, UUID.randomUUID(), CHAT_ID, ORGANIZATION_ID);
        View held = read(url);
        assertNotEquals(sent.revision(), held.revision());
        send(url + "/withdraw", sent, UUID.randomUUID()).andExpect(status().isConflict());
        var result = view(send(url + "/withdraw", held, UUID.randomUUID()));
        assertEquals(State.WITHDRAWN, result.state());
        assertFalse(result.submissionAvailable());
        send(url, result, UUID.randomUUID()).andExpect(status().isConflict());
    }

    @Test
    void serializesConcurrentSubmissions() throws Exception {
        View initial = read(url);
        var ready = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> command = () -> {
                ready.countDown();
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                return send(url, initial, UUID.randomUUID()).andReturn().getResponse().getStatus();
            };
            var one = pool.submit(command);
            var two = pool.submit(command);
            assertEquals(Set.of(200, 409), Set.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS)));
        }
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT count(*) FROM public.message_erasure_requests_v114 WHERE message_id=?
                """, Integer.class, message));
        assertEquals(State.SUBMITTED, read(url).state());
    }

    @Test
    void rejectsInvalidCommandsAndInactiveTurns() throws Exception {
        var initial = read(url);
        String id = UUID.randomUUID().toString();
        mvc.perform(post(url).cookie(new jakarta.servlet.http.Cookie("XSRF-TOKEN", "csrf-fixture"))
                .header(TAG, tag(initial)).header(KEY, id)).andExpect(status().is4xxClientError());
        mvc.perform(post(url).header(AUTH, bearer)).andExpect(status().isBadRequest());
        mvc.perform(post(url).header(AUTH, bearer).header(TAG, "*").header(KEY, id)).andExpect(status().isBadRequest());
        mvc.perform(post(url).header(AUTH, bearer).header(TAG, tag(initial)).header(KEY, "invalid"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(url).header(AUTH, bearer).header(TAG, tag(initial)).header(KEY, id, id))
                .andExpect(status().isBadRequest());
        mvc.perform(post(url).header(AUTH, bearer).header(TAG, tag(initial)).header(KEY, id)
                .contentType("application/json").content("{\"scope\":\"FULL_CHAT_CONTENT\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(url).header(AUTH, bearer).header(TAG, tag(initial)).header(KEY, id)
                .queryParam("owner", OTHER_USER_ID.toString())).andExpect(status().isBadRequest());
        assertEquals(initial, read(url));
        UUID request = UUID.randomUUID();
        UUID pending = insertUserMessage(CHAT_ID, ORGANIZATION_ID, request, "pending", NOW.plusSeconds(2));
        insertProcessingTurn(CHAT_ID, ORGANIZATION_ID, USER_ID, request, pending, UUID.randomUUID(),
                NOW.plusSeconds(60), NOW.plusSeconds(3));
        var busy = read(url);
        assertFalse(busy.submissionAvailable());
        send(url, busy, UUID.randomUUID()).andExpect(status().isConflict());
    }

    @Test
    void enforcesAppPrivileges() throws Exception {
        var app = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), "safeai_app", "test-only-app-password"));
        var sent = view(send(url, read(url), UUID.randomUUID()));
        assertEquals(sent.requestId(), app.queryForObject("""
                SELECT id FROM public.message_erasure_requests_v114 WHERE message_id=?
                """, UUID.class, message));
        for (String sql : List.of("DELETE FROM public.message_erasure_requests_v114 WHERE id=?",
                "UPDATE public.message_erasure_requests_v114 SET scope='AI_RESPONSE_CONTENT' WHERE id=?",
                "SELECT operation_id FROM public.message_admission_r3b WHERE operation_id=?",
                "SELECT operation_id FROM public.message_journal_r3b WHERE operation_id=?")) {
            var failure = assertThrows(DataAccessException.class, () -> {
                if (sql.startsWith("SELECT")) app.queryForList(sql, sent.requestId());
                else app.update(sql, sent.requestId());
            });
            assertInstanceOf(java.sql.SQLException.class, failure.getMostSpecificCause());
            assertEquals("42501", ((java.sql.SQLException) failure.getMostSpecificCause()).getSQLState());
        }
        var result = view(send(url + "/withdraw", sent, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> app.update("""
                UPDATE public.message_erasure_requests_v114 SET withdraw_key=? WHERE id=?
                """, UUID.randomUUID(), result.requestId()));
        assertEquals(result, read(url));
    }
}
