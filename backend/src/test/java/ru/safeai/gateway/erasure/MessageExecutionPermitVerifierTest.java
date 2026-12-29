package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MessageExecutionPermitVerifierTest {
    @Test
    void dedicatedMessageWireContractRejectsTamperedEvidence() throws Exception {
        assertTrue(MessageExecutionPermitChecks.runAll() >= 70);
    }
}
