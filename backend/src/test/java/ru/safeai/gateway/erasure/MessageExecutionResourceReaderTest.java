package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope.*;
import static ru.safeai.gateway.erasure.MessageExecutionResourceReader.*;

class MessageExecutionResourceReaderTest {
    private static Selector selector(MessageExecutionPermitVerifier.Scope scope) {
        return new Selector(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),scope);
    }

    @Test
    void rejectsMalformedOrUnboundResourceMetadata() {
        var question = selector(MESSAGE_CONTENT);
        var owner = UUID.randomUUID();
        var versions = new Versions(0,0,0,0,0,0,1);
        var none = new Dependencies(null,0,0,0,0,0,0,false);
        assertFalse(none.requiresDependencyReview());
        assertThrows(IllegalArgumentException.class, () -> new Selector(new UUID(0,0),
                question.chat(),question.message(),MESSAGE_CONTENT));
        assertThrows(IllegalArgumentException.class, () -> new Versions(0,0,0,0,0,0,0));
        assertThrows(IllegalArgumentException.class, () -> new Versions(0,-1,0,0,0,0,1));
        assertThrows(IllegalArgumentException.class, () -> new Dependencies(null,10001,0,0,0,0,0,false));
        assertThrows(IllegalArgumentException.class, () -> new Dependencies(null,0,0,0,1,0,0,false));
        assertThrows(IllegalArgumentException.class, () -> new Resource(question,owner,versions,none,"unknown"));
        assertThrows(IllegalArgumentException.class, () -> new Resource(selector(AI_RESPONSE_CONTENT),
                owner,versions,none,"0".repeat(64)));
        var answerLinks = new Dependencies(question.message(),0,1,0,0,0,0,true);
        assertTrue(answerLinks.requiresDependencyReview());
        assertThrows(IllegalArgumentException.class, () -> new Resource(question,owner,versions,answerLinks,"0".repeat(64)));
        var resource = new Resource(question,owner,versions,none,"0".repeat(64));
        assertFalse(resource.toString().contains(resource.privateDigest()));
        assertFalse(resource.toString().contains(owner.toString()));
    }
}
