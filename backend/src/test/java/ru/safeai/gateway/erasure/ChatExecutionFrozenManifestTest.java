// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/ChatExecutionFrozenManifestTest.java
package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import ru.safeai.gateway.chat.service.ChatErasureLimits;
import ru.safeai.gateway.erasure.ChatExecutionFrozenManifest.Scope;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ChatExecutionFrozenManifestTest {
    private static final String INTAKE = "ab".repeat(32);
    private static final Scope SCOPE = new Scope(id(1), id(2), id(3), id(4), id(5), 6, 7, INTAKE);

    @Test
    void canonicalGoldenVectorAndOrder() {
        var a = manifest(List.of(id(20), id(10)), List.of(id(30)));
        var b = manifest(List.of(id(10), id(20)), List.of(id(30)));
        assertEquals(a, b);
        assertArrayEquals(a.canonicalBytes(), b.canonicalBytes());
        assertEquals("00d0afeb3b460cc819d5c0e8c0ea307f0adc5732ca138030d614eb4c4518a8e6", a.digest());
        assertEquals(List.of(id(10), id(20)), a.messageIds());
    }

    @Test
    void uuidOrderingIsUnsignedTextOrder() {
        UUID high = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
        var m = manifest(List.of(high, id(10)), List.of());
        assertEquals(List.of(id(10), high), m.messageIds());
    }

    @Test
    void immutableListsAndFreshBytes() {
        var ids = new ArrayList<>(List.of(id(10)));
        var m = manifest(ids, List.of());
        String digest = m.digest();
        ids.clear();
        byte[] exposed = m.canonicalBytes();
        byte[] expected = exposed.clone();
        exposed[0] ^= 1;
        assertArrayEquals(expected, m.canonicalBytes());
        assertEquals(digest, m.digest());
        assertEquals(List.of(id(10)), m.messageIds());
        assertUnmodifiable(m.messageIds());
        assertUnmodifiable(m.retrievalRunIds());
        assertUnmodifiable(ChatExecutionFrozenManifest.preservationRules());
        assertUnmodifiable(ChatExecutionFrozenManifest.redactionRules());
        assertUnmodifiable(ChatExecutionFrozenManifest.externalObligations());
    }

    @Test
    void titleOnlyCandidateAndFixedRules() {
        var m = manifest(List.of(), List.of());
        assertTrue(m.matchesBinding(binding(SCOPE, m.digest())));
        assertEquals(3, ChatExecutionFrozenManifest.redactionRules().size());
        assertTrue(ChatExecutionFrozenManifest.redactionRules().getFirst().startsWith("CHAT_SESSIONS.TITLE"));
        assertTrue(ChatExecutionFrozenManifest.preservationRules().contains("AUDIT_AND_REQUIRED_HISTORY"));
        assertEquals(3, ChatExecutionFrozenManifest.externalObligations().size());
    }

    @Test
    void exactPerKindLimitAndOverflow() {
        int limit = ChatErasureLimits.MAX_ROWS_PER_KIND;
        List<UUID> ids = IntStream.rangeClosed(1, limit).mapToObj(ChatExecutionFrozenManifestTest::id).toList();
        var m = manifest(ids, ids);
        assertEquals(limit, m.messageIds().size());
        assertEquals(limit, m.retrievalRunIds().size());
        assertEquals(64, m.digest().length());
        var oversized = new ArrayList<>(ids);
        oversized.add(id(limit + 1));
        assertThrows(IllegalArgumentException.class, () -> manifest(oversized, List.of()));
        assertThrows(IllegalArgumentException.class, () -> manifest(List.of(), oversized));
    }

    @Test
    void duplicateNilAndMissingRowsRejected() {
        assertThrows(IllegalArgumentException.class, () -> manifest(List.of(id(10), id(10)), List.of()));
        assertThrows(IllegalArgumentException.class, () -> manifest(List.of(), List.of(id(10), id(10))));
        assertThrows(IllegalArgumentException.class, () -> manifest(List.of(id(0)), List.of()));
        assertThrows(NullPointerException.class, () -> manifest(Arrays.asList(id(10), null), List.of()));
        assertThrows(NullPointerException.class, () -> manifest(List.of(), null));
        assertThrows(NullPointerException.class,
            () -> new ChatExecutionFrozenManifest(null, List.of(), List.of()));
    }

    @Test
    void changedRowsAndKindsInvalidateDigest() {
        var m = manifest(List.of(id(10)), List.of(id(20)));
        var original = binding(SCOPE, m.digest());
        for (var changed : List.of(manifest(List.of(), List.of(id(20))),
            manifest(List.of(id(10), id(11)), List.of(id(20))),
            manifest(List.of(id(11)), List.of(id(20))),
            manifest(List.of(id(10)), List.of(id(21))),
            manifest(List.of(id(20)), List.of(id(10))))) {
            assertNotEquals(m.digest(), changed.digest());
            assertFalse(changed.matchesBinding(original));
        }
    }

    @Test
    void everyScopeFieldIsBound() {
        var m = manifest(List.of(id(10)), List.of());
        var original = binding(SCOPE, m.digest());
        for (Scope changed : List.of(
            new Scope(id(9), id(2), id(3), id(4), id(5), 6, 7, INTAKE),
            new Scope(id(1), id(9), id(3), id(4), id(5), 6, 7, INTAKE),
            new Scope(id(1), id(2), id(9), id(4), id(5), 6, 7, INTAKE),
            new Scope(id(1), id(2), id(3), id(9), id(5), 6, 7, INTAKE),
            new Scope(id(1), id(2), id(3), id(4), id(9), 6, 7, INTAKE),
            new Scope(id(1), id(2), id(3), id(4), id(5), 8, 7, INTAKE),
            new Scope(id(1), id(2), id(3), id(4), id(5), 6, 8, INTAKE),
            new Scope(id(1), id(2), id(3), id(4), id(5), 6, 7, "cd".repeat(32)))) {
            var other = new ChatExecutionFrozenManifest(changed, m.messageIds(), m.retrievalRunIds());
            assertNotEquals(m.digest(), other.digest());
            assertFalse(other.matchesBinding(original));
            assertFalse(m.matchesBinding(binding(changed, m.digest())));
        }
        assertTrue(m.matchesBinding(original));
        assertFalse(m.matchesBinding(binding(SCOPE, "00".repeat(32))));
        assertFalse(m.matchesBinding(null));
    }

    @Test
    void invalidScopeRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> new Scope(id(0), id(2), id(3), id(4), id(5), 6, 7, INTAKE));
        assertThrows(IllegalArgumentException.class,
            () -> new Scope(id(1), id(2), null, id(4), id(5), 6, 7, INTAKE));
        assertThrows(IllegalArgumentException.class,
            () -> new Scope(id(1), id(2), id(3), id(4), id(5), -1, 7, INTAKE));
        assertThrows(IllegalArgumentException.class,
            () -> new Scope(id(1), id(2), id(3), id(4), id(5), 6, -1, INTAKE));
        assertThrows(IllegalArgumentException.class,
            () -> new Scope(id(1), id(2), id(3), id(4), id(5), 6, 7, "AB".repeat(32)));
    }

    // Mutating the supplied list is the negative control, not a production operation.
    private static void assertUnmodifiable(List<?> values) {
        assertThrows(UnsupportedOperationException.class, values::clear);
    }

    private static UUID id(long value) {
        return new UUID(0, value);
    }

    private static ChatExecutionFrozenManifest manifest(List<UUID> messages, List<UUID> retrievals) {
        return new ChatExecutionFrozenManifest(SCOPE, messages, retrievals);
    }

    private static Binding binding(Scope scope, String digest) {
        return new Binding(scope.requestId(), scope.organizationId(), scope.ownerId(), scope.chatId(),
            id(100), id(101), scope.caseVersion(), scope.resourceVersion(), 9, 10, 11, 12, 13, 14, 15, 16,
            scope.intakeDigest(), digest, id(102), scope.manifestRef(), id(103));
    }
}
