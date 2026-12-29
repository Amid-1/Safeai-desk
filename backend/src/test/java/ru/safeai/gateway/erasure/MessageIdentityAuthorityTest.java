package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;

class MessageIdentityAuthorityTest {
    @Test
    void verifiesExactSignedPairAndFreshConsumption() throws Exception {
        MessageIdentityChecks.run();
    }
}
