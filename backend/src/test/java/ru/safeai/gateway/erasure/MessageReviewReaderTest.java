package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope.MESSAGE_CONTENT;

class MessageReviewReaderTest {
    private static final Instant NOW = Instant.parse("2026-01-02T03:04:05Z");
    private static final String DIGEST = "d".repeat(64);

    private static MessageExecutionPermitVerifier.Binding binding() {
        return new MessageExecutionPermitVerifier.Binding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                MESSAGE_CONTENT, UUID.randomUUID(), UUID.randomUUID(),
                new MessageExecutionPermitVerifier.Versions(1,2,3,4,5,6,7,8,9,10),
                "a".repeat(64),"b".repeat(64),"c".repeat(64));
    }

    @Test
    void matchesOnlyFreshExactResourceAndEpochs() {
        var b = binding();
        var key = new MessageExecutionResourceReader.Selector(b.tenantId(),b.chatId(),b.messageId(),b.scope());
        var deps = new MessageExecutionResourceReader.Dependencies(null,0,0,0,0,0,0,false);
        var versions = new MessageExecutionResourceReader.Versions(2,4,7,8,9,10,11);
        var resource = new MessageExecutionResourceReader.Resource(key, b.ownerId(),versions,deps,DIGEST);
        var review = new MessageReviewReader.Observation(b, UUID.randomUUID(), DIGEST, 11, NOW, NOW, NOW.plusSeconds(30));
        assertTrue(review.matches(resource, NOW));
        assertFalse(review.matches(null, NOW));
        assertFalse(review.matches(resource, NOW.minusSeconds(2)));
        assertFalse(review.matches(resource, NOW.plusSeconds(5)));
        var expired = new MessageReviewReader.Observation(b, UUID.randomUUID(), DIGEST, 11, NOW, NOW, NOW.plusSeconds(2));
        assertFalse(expired.matches(resource, NOW.plusSeconds(2)));
        assertFalse(review.matches(new MessageExecutionResourceReader.Resource(key, UUID.randomUUID(),
                versions, deps, DIGEST), NOW));
        assertFalse(review.matches(new MessageExecutionResourceReader.Resource(key, b.ownerId(),
                versions, deps, "e".repeat(64)), NOW));
        assertFalse(review.matches(new MessageExecutionResourceReader.Resource(
                new MessageExecutionResourceReader.Selector(b.tenantId(), b.chatId(), UUID.randomUUID(), b.scope()),
                b.ownerId(), versions, deps, DIGEST), NOW));
        for (int i = 0; i < 7; i++) {
            long[] v = {2,4,7,8,9,10,11};
            v[i]++;
            var drift = new MessageExecutionResourceReader.Versions(v[0],v[1],v[2],v[3],v[4],v[5],v[6]);
            assertFalse(review.matches(new MessageExecutionResourceReader.Resource(key,b.ownerId(),drift,deps,DIGEST), NOW));
        }
        assertFalse(review.toString().contains(DIGEST));
        assertFalse(review.toString().contains(b.ownerId().toString()));
    }

    @Test
    void rejectsUnboundOrStaleGrant() {
        var b = binding();
        UUID permit = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> new MessageReviewReader.Observation(
                b, permit, DIGEST, 1, NOW.plusSeconds(1), NOW, NOW.plusSeconds(30)));
        assertThrows(IllegalArgumentException.class, () -> new MessageReviewReader.Observation(
                b, new UUID(0,0), DIGEST,1,NOW,NOW,NOW.plusSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new MessageReviewReader.Observation(
                b, permit, DIGEST,1,NOW,NOW,NOW));
        assertThrows(IllegalArgumentException.class, () -> new MessageReviewReader.Observation(
                b, permit, DIGEST,1,NOW,NOW,NOW.plusSeconds(301)));
        assertThrows(IllegalArgumentException.class, () -> new MessageReviewReader.Observation(
                b, permit, "x".repeat(64),1,NOW,NOW,NOW.plusSeconds(1)));
    }
}
