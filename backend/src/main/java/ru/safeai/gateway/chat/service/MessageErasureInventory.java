package ru.safeai.gateway.chat.service;

import org.springframework.jdbc.core.JdbcTemplate;

import ru.safeai.gateway.common.security.SafeAiUserPrincipal;

import java.util.Optional;
import java.util.UUID;

/** Internal read-only projection. Neither a permission nor proof of absence of external copies. */
final class MessageErasureInventory {
    enum Scope { MESSAGE_CONTENT, AI_RESPONSE_CONTENT }
    record Target(UUID organization, UUID owner, UUID chat, UUID message, long chatVersion, Scope scope) { }
    // References must survive content masking. A linked query belongs to the prompt, not the answer.
    record Dependencies(long unmaskedQueries, long passports, long citations, boolean providerReference) {
        boolean needsReview() {
            return unmaskedQueries > 0 || passports > 0 || citations > 0 || providerReference;
        }
    }

    record Observation(Target target, UUID replyTo, long replies, long turns, long retrievals,
                       boolean held, boolean unsettled, Dependencies dependencies) { }

    private MessageErasureInventory() { }

    enum Review { UNAVAILABLE, LEGAL_HOLD, UNSETTLED, DEPENDENCIES, REVIEW_ONLY }

    static Review assess(JdbcTemplate jdbc, SafeAiUserPrincipal actor, Target target) {
        var result = inspect(jdbc, actor, target);
        if (result.isEmpty()) return Review.UNAVAILABLE;
        var item = result.orElseThrow();
        if (item.held()) return Review.LEGAL_HOLD;
        if (item.unsettled()) return Review.UNSETTLED;
        if (item.dependencies().needsReview() || item.replyTo() != null || item.replies() > 0 || item.turns() > 0 || item.retrievals() > 0) {
            return Review.DEPENDENCIES;
        }
        return Review.REVIEW_ONLY;
    }

    static Optional<Observation> inspect(JdbcTemplate jdbc, SafeAiUserPrincipal actor, Target target) {
        if (target == null || target.scope() == null || target.chatVersion() < 0) return Optional.empty();
        if (actor == null || !actor.isEnabled() || !actor.getId().equals(target.owner())
            || !actor.getOrganizationId().equals(target.organization())
            || actor.authorityNames().contains("ROLE_SUPER_ADMIN")) return Optional.empty();
        // Compare the authenticated principal and the persisted membership in the same snapshot.
        String role = switch (target.scope()) {
            case MESSAGE_CONTENT -> "USER";
            case AI_RESPONSE_CONTENT -> "ASSISTANT";
        };
        var rows = jdbc.query("""
            SELECT m.reply_to_message_id,
              (SELECT count(*) FROM public.chat_messages a WHERE a.reply_to_message_id=m.id
                AND a.session_id=c.id AND a.organization_id=c.organization_id) AS replies,
              links.turns,links.retrievals,links.unmasked,links.passports,links.citations,
              (m.provider_message_id IS NOT NULL OR m.provider_request_id IS NOT NULL
                OR links.dispatched) AS provider_reference,
              (EXISTS (SELECT FROM public.chat_retention_holds_v86 h WHERE h.chat_id=c.id
                 AND h.organization_id=c.organization_id AND h.released_at IS NULL)
               OR EXISTS (SELECT FROM public.erasure_review_holds_v105 h JOIN public.erasure_requests_v103 q
                 ON q.id=h.request_id AND q.organization_id=h.organization_id
                 WHERE q.organization_id=c.organization_id AND q.resource_type='CHAT'
                   AND q.resource_id=c.id AND h.released_at IS NULL)) AS held,
              (public.chat_has_active_execution_v86(c.id) IS NOT FALSE OR EXISTS (
                 SELECT FROM public.chat_turns t WHERE t.session_id=c.id
                   AND (t.state IS NULL OR t.state NOT IN ('SUCCEEDED','FAILED') OR t.outcome_ambiguous IS NOT FALSE)
              )) AS unsettled
            FROM public.chat_sessions c JOIN public.chat_messages m
              ON m.session_id=c.id AND m.organization_id=c.organization_id
            CROSS JOIN LATERAL (
                SELECT count(DISTINCT t.id) AS turns, count(DISTINCT r.id) AS retrievals,
                  count(DISTINCT r.id) FILTER (WHERE r.query_text IS DISTINCT FROM '[REDACTED:SHA256_ONLY]') AS unmasked,
                  count(DISTINCT p.id) AS passports, count(DISTINCT x.id) AS citations,
                  count(t.provider_call_started_at)>0 AS dispatched
                FROM public.chat_turns t
                LEFT JOIN public.knowledge_retrieval_runs r ON r.chat_turn_id=t.id
                  AND r.organization_id=t.organization_id AND r.user_id=t.user_id
                LEFT JOIN public.knowledge_answer_passports p ON p.chat_turn_id=t.id
                  AND p.organization_id=t.organization_id AND p.user_id=t.user_id AND p.chat_id=t.session_id
                  AND p.assistant_message_id=t.assistant_message_id AND p.retrieval_run_id=r.id
                LEFT JOIN public.knowledge_answer_citations x ON x.answer_passport_id=p.id
                  AND x.organization_id=p.organization_id AND x.retrieval_run_id=r.id
                WHERE t.session_id=c.id AND t.organization_id=c.organization_id AND t.user_id=c.user_id
                  AND (t.user_message_id=m.id OR t.assistant_message_id=m.id)
            ) links
            WHERE c.organization_id=? AND c.user_id=? AND c.id=? AND m.id=? AND c.version=?
              AND c.erasure_state='AVAILABLE' AND m.role=? AND m.status='COMPLETED'
              AND EXISTS (
                SELECT FROM public.users u JOIN public.organizations o ON o.id=u.organization_id
                JOIN public.user_roles ur ON ur.user_id=u.id JOIN public.roles r ON r.id=ur.role_id
                WHERE u.id=c.user_id AND o.id=c.organization_id AND u.enabled AND o.enabled
                  AND u.token_version=? AND o.auth_version=?
                  AND ((r.name='USER' AND ?) OR (r.name='ADMIN' AND ?))
                  AND NOT EXISTS (SELECT FROM public.user_roles x JOIN public.roles y ON y.id=x.role_id
                                  WHERE x.user_id=u.id AND y.name='SUPER_ADMIN'))
              AND m.content<>'[СОДЕРЖИМОЕ УДАЛЕНО]'
              AND ((m.role='USER' AND m.reply_to_message_id IS NULL)
                OR (m.role='ASSISTANT' AND EXISTS (SELECT FROM public.chat_messages u
                  WHERE u.id=m.reply_to_message_id AND u.session_id=c.id
                    AND u.organization_id=c.organization_id AND u.role='USER')))
            """, (rs, index) -> new Observation(target, rs.getObject("reply_to_message_id", UUID.class),
                rs.getLong("replies"), rs.getLong("turns"), rs.getLong("retrievals"),
                rs.getBoolean("held"), rs.getBoolean("unsettled"),
                new Dependencies(rs.getLong("unmasked"), rs.getLong("passports"),
                    rs.getLong("citations"), rs.getBoolean("provider_reference"))),
            target.organization(), target.owner(), target.chat(), target.message(), target.chatVersion(), role,
            actor.getTokenVersion(), actor.getOrganizationAuthVersion(),
            actor.authorityNames().contains("ROLE_USER"), actor.authorityNames().contains("ROLE_ADMIN"));
        return rows.size() == 1 ? Optional.of(rows.getFirst()) : Optional.empty();
    }
}
