// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/knowledge/service/KnowledgeErasureReviewGate.java
package ru.safeai.gateway.knowledge.service;

import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.safeai.gateway.common.exception.ConflictException;
import ru.safeai.gateway.common.security.ProductionEnvironmentCondition;

import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.common.exception.ForbiddenOperationException;

import java.util.List;
import java.util.UUID;

/** Только запрет. V105 APPROVED_REVIEW_ONLY не даёт права запускать удаление. */
@Component
final class KnowledgeErasureReviewGate {
    private final JdbcTemplate reader;
    private final boolean production;
    private final boolean legacyTest;
    private final String pin;
    private final KnowledgeSignedPermit.Trust signedTrust;

    KnowledgeErasureReviewGate(JdbcTemplate reader, Environment environment) {
        this.reader = reader;
        production = ProductionEnvironmentCondition.isProduction(environment);
        pin = environment.getProperty("safeai.knowledge.permit.spki", "");
        boolean signed = Boolean.TRUE.equals(environment.getProperty("safeai.knowledge.signed.enabled", Boolean.class, false));
        if (signed && !pin.isBlank()) throw new IllegalStateException("LAB and signed Knowledge pins cannot coexist");
        signedTrust = signed ? new KnowledgeSignedPermit.Trust(
                environment.getProperty("safeai.knowledge.signed.deployment"),
                environment.getProperty("safeai.knowledge.signed.key"),
                environment.getProperty("safeai.knowledge.signed.version", Integer.class, 0),
                environment.getProperty("safeai.knowledge.signed.revision", Long.class, 0L),
                environment.getProperty("safeai.knowledge.signed.issuer-spki"),
                environment.getProperty("safeai.knowledge.signed.approver-spki")) : null;
        legacyTest = !signed && !production && pin.isEmpty()
                && java.util.Arrays.equals(environment.getActiveProfiles(), new String[]{"test"});
    }

    boolean blocksClaims() {
        return signedTrust == null && (production || (!legacyTest && pin.isBlank()));
    }

    boolean legacyTest() {
        return legacyTest;
    }

    boolean signedMode() {
        return signedTrust != null;
    }

    KnowledgeSignedPermit.Trust signedTrust() {
        if (signedTrust == null) throw new IllegalStateException("Signed Knowledge permit unavailable");
        return signedTrust;
    }

    String pin() {
        if (blocksClaims() || legacyTest || signedMode()) throw new SecurityException("PERMIT unavailable");
        return pin;
    }

    void checkActor(SafeAiUserPrincipal actor, UUID base) {
        UUID org = actor.getOrganizationId();
        var organizations = reader.queryForList("""
                SELECT id FROM public.organizations
                WHERE id=? AND enabled AND auth_version=? FOR SHARE
                """, UUID.class, org, actor.getOrganizationAuthVersion());
        var roles = reader.queryForList("""
                SELECT r.name FROM public.users u
                JOIN public.user_roles ur ON ur.user_id=u.id JOIN public.roles r ON r.id=ur.role_id
                WHERE u.id=? AND u.organization_id=? AND u.enabled AND u.token_version=?
                FOR SHARE OF u,ur
                """, String.class, actor.getId(), org, actor.getTokenVersion());
        if (organizations.size() == 1) {
            if (roles.equals(List.of("ADMIN"))) return;
            if (base != null && roles.equals(List.of("USER"))
                    && reader.queryForList("""
                        SELECT id FROM public.knowledge_base_memberships
                        WHERE knowledge_base_id=? AND organization_id=? AND user_id=?
                          AND access_level='OWNER' FOR SHARE
                        """, UUID.class, base, org, actor.getId()).size() == 1) return;
        }
        throw new ForbiddenOperationException("Права на удаление изменились.");
    }

    void check(UUID org, UUID base, UUID document) {
        if (blocksClaims() || !Boolean.TRUE.equals(reader.queryForObject("""
                WITH target AS (SELECT ?::uuid AS org, ?::uuid AS base, ?::uuid AS doc)
                SELECT NOT EXISTS (
                    SELECT FROM public.erasure_requests_v103 q, target
                    WHERE q.organization_id=org
                      AND ((? AND q.state='SUBMITTED') OR EXISTS (
                          SELECT FROM public.erasure_review_holds_v105 h
                          WHERE h.request_id=q.id AND h.organization_id=q.organization_id
                            AND h.released_at IS NULL))
                      AND ((q.resource_type='ORGANIZATION' AND q.resource_id=org)
                        OR (q.resource_type='KNOWLEDGE_BASE' AND q.resource_id=base)
                        OR (q.resource_type='KNOWLEDGE_DOCUMENT' AND (
                            q.resource_id=doc OR (doc IS NULL AND EXISTS (
                                SELECT FROM public.knowledge_documents d
                                WHERE d.organization_id=org AND d.knowledge_base_id=base
                                  AND d.id=q.resource_id))))))
                """, Boolean.class, org, base, document, legacyTest))) {
            throw new ConflictException("Удаление требует независимого допуска и проверки удержаний.");
        }
    }
}
