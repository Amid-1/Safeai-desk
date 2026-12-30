// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/knowledge/service/KnowledgeLegalHoldIT.java
package ru.safeai.gateway.knowledge.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.safeai.gateway.common.exception.ConflictException;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import ru.safeai.gateway.erasure.ErasureCaseMutations;
import ru.safeai.gateway.erasure.ErasureCaseService;
import ru.safeai.gateway.erasure.ErasureCaseTypes;
import ru.safeai.gateway.erasure.ErasureReviewService;
import ru.safeai.gateway.erasure.ErasureReviewTypes;
import ru.safeai.gateway.testsupport.AbstractPostgresIntegrationTest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ActiveProfiles("test")
class KnowledgeLegalHoldIT extends AbstractPostgresIntegrationTest {
    private static final String PROOF = "11".repeat(32);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("safeai.erasure.review.actor-proof-key", () -> PROOF);
    }

    @Autowired private ErasureCaseService intake;
    @Autowired private ErasureCaseMutations mutations;
    @Autowired private ErasureReviewService reviews;
    @Autowired private KnowledgeErasureReviewGate gate;
    @Autowired private KnowledgeDocumentDeletionAcceptanceService acceptance;

    private SafeAiUserPrincipal admin(UUID org) {
        UUID id = UUID.randomUUID();
        insertUser(id, org, "legal-" + id + "@example.test", true, "ADMIN", Instant.now().minusSeconds(600));
        return SafeAiUserPrincipal.accessTokenPrincipal(id, org, 0, 0,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    }

    @Test
    void documentHoldBlocksDocumentAndParentButNotAnotherBase() {
        UUID org = UUID.randomUUID(), base = UUID.randomUUID(), doc = UUID.randomUUID();
        insertOrganization(org, "Legal " + org, true);
        var owner = admin(org);
        var legal = admin(org);
        jdbcTemplate.update("""
                INSERT INTO public.knowledge_bases(id,organization_id,name,visibility,enabled,created_by_user_id,version)
                VALUES (?,?,'Legal','ORGANIZATION',true,?,0)
                """, base, org, owner.getId());
        jdbcTemplate.update("""
                INSERT INTO public.knowledge_documents(id,organization_id,knowledge_base_id,name,enabled,created_by_user_id,version)
                VALUES (?,?,?,'Restricted',true,?,0)
                """, doc, org, base, owner.getId());
        jdbcTemplate.update("""
                INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret)
                VALUES (1,decode(?,'hex')) ON CONFLICT(key_id) DO UPDATE SET secret=EXCLUDED.secret
                """, PROOF);
        jdbcTemplate.update("""
                INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled)
                VALUES (?,?,'LEGAL',true)
                """, org, legal.getId());
        gate.check(org, base, doc);
        var target = new ErasureCaseTypes.Target(ErasureCaseTypes.ResourceType.KNOWLEDGE_DOCUMENT,
                doc, ErasureCaseTypes.Operation.DELETE_OBJECT, "FULL_DOCUMENT");
        var preview = intake.preview(target, owner);
        var draft = mutations.create(new ErasureCaseTypes.DraftCreate(target, preview.previewId(),
                preview.previewDigest(), preview.expectedResourceVersion(), "OWNER_REQUEST"),
                UUID.randomUUID().toString(), owner);
        mutations.submit(draft.requestId(), 0, UUID.randomUUID().toString(), owner);
        assertThrows(ConflictException.class, () -> gate.check(org, base, doc));
        var held = reviews.hold(draft.requestId(), 0, UUID.randomUUID().toString(),
                new ErasureReviewTypes.HoldBody("LEGAL_REQUEST"), legal);
        assertTrue(held.holdActive());
        assertThrows(ConflictException.class, () -> gate.check(org, base, null));
        assertThrows(ConflictException.class, () -> acceptance.accept(base, doc, 0,
                UUID.randomUUID().toString(), owner));
        gate.check(org, UUID.randomUUID(), null);
    }
}
