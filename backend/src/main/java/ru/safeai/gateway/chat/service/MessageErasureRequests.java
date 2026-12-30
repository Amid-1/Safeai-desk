package ru.safeai.gateway.chat.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.safeai.gateway.chat.repository.ChatTurnMutexRepository;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Observation;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Scope;
import ru.safeai.gateway.chat.service.MessageErasureInventory.Target;
import ru.safeai.gateway.common.exception.BadRequestException;
import ru.safeai.gateway.common.exception.ConflictException;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;
import ru.safeai.gateway.common.exception.ResourceNotFoundException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.erasure.ErasureCaseAuthority;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

/** Owner intake only. A request never authorizes or schedules an erasure. */
@Service
public class MessageErasureRequests {
    private final JdbcTemplate jdbc;
    private final ChatTurnMutexRepository mutex;
    private final ErasureCaseAuthority authority;
    private final boolean enabled;

    public MessageErasureRequests(JdbcTemplate jdbc, ChatTurnMutexRepository mutex,
                                  ErasureCaseAuthority authority, Environment environment) {
        this.jdbc = jdbc;
        this.mutex = mutex;
        this.authority = authority;
        enabled = environment.matchesProfiles("local", "test")
                && Set.of("local", "local-nginx", "test").containsAll(java.util.List.of(environment.getActiveProfiles()))
                && "true".equals(environment.getProperty("safeai.erasure.message.requests.enabled"));
    }

    public enum State { NONE, SUBMITTED, WITHDRAWN }
    public record Capability(boolean requestsEnabled, boolean executionAvailable) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(UUID chatId, UUID messageId, String scope, State state, @Nullable UUID requestId,
                       String revision, boolean submissionAvailable, boolean executionAvailable,
                       boolean completionProven) { }

    private record Snapshot(Observation observation, long policyVersion, boolean allowed) { }
    private record Entry(UUID id, UUID submitKey, String submitRevision, @Nullable UUID withdrawKey,
                         @Nullable String withdrawRevision) {
        State state() { return withdrawKey == null ? State.SUBMITTED : State.WITHDRAWN; }
    }

    public Capability capability(SafeAiUserPrincipal actor) {
        requireRole(actor);
        return new Capability(enabled, false);
    }

    private static void requireRole(SafeAiUserPrincipal actor) {
        if (actor == null || !actor.isEnabled() || actor.authorityNames().contains("ROLE_SUPER_ADMIN")
                || !(actor.authorityNames().contains("ROLE_USER") || actor.authorityNames().contains("ROLE_ADMIN"))) {
            throw new ForbiddenOperationException("Недостаточно прав для работы с сообщением.");
        }
    }

    private void authorize(SafeAiUserPrincipal actor) {
        requireRole(actor);
        if (!enabled) throw missing();
        // Keep the lock order of ChatLifecycleService: principal first, then chat.
        authority.requireActor(actor);
    }

    @Transactional(timeout = 10)
    public View status(SafeAiUserPrincipal actor, UUID chat, UUID message) {
        authorize(actor);
        var snapshot = snapshot(actor, chat, message);
        return view(snapshot, actor, latest(snapshot.observation().target()));
    }

    @Transactional(timeout = 10)
    public View change(SafeAiUserPrincipal actor, UUID chat, UUID message, boolean withdraw,
                       String ifMatch, String idempotencyKey) {
        authorize(actor);
        if (ifMatch == null || !ifMatch.matches("\"[a-f0-9]{64}\"") || idempotencyKey == null
                || !idempotencyKey.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || idempotencyKey.equals("00000000-0000-0000-0000-000000000000")) {
            throw new BadRequestException("Проверьте If-Match и Idempotency-Key.");
        }
        String revision = ifMatch.substring(1, 65);
        UUID key = UUID.fromString(idempotencyKey);
        // Two-int lock space is separate from the bigint chat mutex. One key spans
        // both commands and every chat of this actor, including concurrent requests.
        jdbc.query("SELECT pg_advisory_xact_lock(114,hashtext(?))", rs -> { },
                actor.getOrganizationId() + "/" + actor.getId() + "/" + key);
        mutex.lockChat(chat);
        var snapshot = snapshot(actor, chat, message);
        Target target = snapshot.observation().target();
        Entry last = latest(target);
        View current = view(snapshot, actor, last);
        if (last != null && (withdraw
                ? key.equals(last.withdrawKey()) && revision.equals(last.withdrawRevision())
                : last.state() == State.SUBMITTED && key.equals(last.submitKey())
                    && revision.equals(last.submitRevision()))) {
            return current;
        }
        if (!revision.equals(current.revision()) || usedKey(target, key)) throw conflict();
        UUID id;
        if (withdraw) {
            if (last == null || last.state() != State.SUBMITTED) throw conflict();
            id = last.id();
            if (jdbc.update("""
                    UPDATE public.message_erasure_requests_v114 SET withdraw_key=?,withdraw_revision=?,
                       withdrawn_at=greatest(created_at,clock_timestamp())
                     WHERE id=? AND organization_id=? AND owner_id=? AND chat_id=? AND message_id=?
                       AND scope=? AND withdrawn_at IS NULL
                    """, key, revision, id, target.organization(), target.owner(), chat, message,
                    target.scope().name()) != 1) throw conflict();
        } else {
            if (!current.submissionAvailable()) throw conflict();
            id = UUID.randomUUID();
            if (jdbc.update("""
                    INSERT INTO public.message_erasure_requests_v114
                    (id,organization_id,owner_id,chat_id,message_id,scope,submit_key,submit_revision,created_at)
                    VALUES (?,?,?,?,?,?,?,?,greatest(clock_timestamp(),
                        (SELECT withdrawn_at + interval '1 microsecond'
                         FROM public.message_erasure_requests_v114 WHERE id=?)))
                    ON CONFLICT DO NOTHING
                    """, id, target.organization(), target.owner(), chat, message, target.scope().name(),
                    key, revision, last == null ? null : last.id()) != 1) throw conflict();
        }
        var result = view(snapshot, actor, latest(target));
        if (!id.equals(result.requestId()) || result.state() != (withdraw ? State.WITHDRAWN : State.SUBMITTED)) {
            throw conflict();
        }
        return result;
    }

    private Snapshot snapshot(SafeAiUserPrincipal actor, UUID chat, UUID message) {
        record Row(long version, Scope scope, long policyVersion, boolean allowed) { }
        var rows = jdbc.query("""
                SELECT c.version, m.role, p.version, p.chat_allowed AND NOT EXISTS (
                     SELECT FROM public.chat_erasure_operations_v86 op
                     WHERE op.organization_id=c.organization_id AND op.chat_id=c.id AND op.state<>'CANCELLED')
                  FROM public.chat_sessions c JOIN public.chat_messages m
                    ON m.session_id=c.id AND m.organization_id=c.organization_id
                  CROSS JOIN public.platform_erasure_policy_v102 p
                 WHERE c.organization_id=? AND c.user_id=? AND c.id=? AND m.id=?
                   AND c.erasure_state='AVAILABLE' AND c.archived_at IS NULL
                   AND m.role IN ('USER','ASSISTANT') AND p.singleton
                 FOR SHARE OF c,p
                """, (rs, i) -> new Row(rs.getLong(1),
                "USER".equals(rs.getString(2)) ? Scope.MESSAGE_CONTENT : Scope.AI_RESPONSE_CONTENT,
                rs.getLong(3), rs.getBoolean(4)), actor.getOrganizationId(), actor.getId(), chat, message);
        if (rows.size() != 1) throw missing();
        Row row = rows.getFirst();
        var target = new Target(actor.getOrganizationId(), actor.getId(), chat, message, row.version(), row.scope());
        var observation = MessageErasureInventory.inspect(jdbc, actor, target).orElseThrow(MessageErasureRequests::missing);
        return new Snapshot(observation, row.policyVersion(), row.allowed());
    }

    private @Nullable Entry latest(Target target) {
        var entries = jdbc.query("""
                SELECT id,submit_key,submit_revision,withdraw_key,withdraw_revision,scope
                  FROM public.message_erasure_requests_v114
                 WHERE organization_id=? AND owner_id=? AND chat_id=? AND message_id=?
                 ORDER BY created_at DESC,id DESC LIMIT 1
                """, (rs, i) -> {
            if (!target.scope().name().equals(rs.getString(6))) throw conflict();
            return new Entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                    rs.getObject(4, UUID.class), rs.getString(5));
        }, target.organization(), target.owner(), target.chat(), target.message());
        return entries.isEmpty() ? null : entries.getFirst();
    }

    private boolean usedKey(Target target, UUID key) {
        return !Boolean.FALSE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM public.message_erasure_requests_v114
                 WHERE organization_id=? AND owner_id=? AND (submit_key=? OR withdraw_key=?))
                """, Boolean.class, target.organization(), target.owner(), key, key));
    }

    private static View view(Snapshot snapshot, SafeAiUserPrincipal actor, @Nullable Entry last) {
        Observation observed = snapshot.observation();
        Target target = observed.target();
        State state = last == null ? State.NONE : last.state();
        UUID id = last == null ? null : last.id();
        boolean available = state != State.SUBMITTED && snapshot.allowed() && !observed.held() && !observed.unsettled();
        // This ETag contains no message text and is never used as an authorization credential.
        String binding = "message-intake-v1/" + snapshot + "/" + actor.getTokenVersion()
                + "/" + actor.getOrganizationAuthVersion() + "/" + state + "/" + id;
        try {
            String tag = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(binding.getBytes(StandardCharsets.UTF_8)));
            return new View(target.chat(), target.message(), target.scope().name(), state, id, tag, available, false, false);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 недоступен", failure);
        }
    }

    private static ResourceNotFoundException missing() {
        return new ResourceNotFoundException("Сообщение недоступно.");
    }

    private static ConflictException conflict() {
        return new ConflictException("Проверьте текущее состояние заявки.");
    }
}
