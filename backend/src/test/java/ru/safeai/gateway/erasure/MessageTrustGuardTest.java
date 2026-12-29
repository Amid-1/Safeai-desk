package ru.safeai.gateway.erasure;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MessageTrustGuardTest {
    @Test
    void enforcesSignedHeadsRotationReplayAndRecovery(@TempDir Path directory) throws Exception {
        MessageTrustChecks.run(directory);
    }
}
