package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;
import ru.safeai.gateway.common.exception.BadRequestException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ErasureReviewControllerVersionTest {
    @Test
    void acceptsOnlyCanonicalQuotedVersions() {
        assertEquals(0L, ErasureReviewController.version("\"0\""));
        assertEquals(42L, ErasureReviewController.version("\"42\""));
        assertEquals(999999999999999999L, ErasureReviewController.version("\"999999999999999999\""));
    }

    @Test
    void rejectsMalformedEtags() {
        String[] invalid = {null, "", "0", "*", "W/\"1\"", "\"01\"", "\"-1\"", "\"+1\"", "\"1.0\"",
            "\"1000000000000000000\"", "\"1\", \"2\"", " \"1\"", "\"1\"\n", "\\\"1\\\""};
        for (String tag : invalid) {
            assertThrows(BadRequestException.class, () -> ErasureReviewController.version(tag));
        }
    }
}
