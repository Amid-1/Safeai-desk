package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope.*;
import static ru.safeai.gateway.erasure.MessageExecutionResourceReader.*;

class MessageExecutionResourceReaderTest {
    private static Selector selector(MessageExecutionPermitVerifier.Scope scope) {
        return new Selector(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),scope);
    }

    @Test
    void refusesDirtyConnectionsBeforeChangingTransactionState() throws SQLException {
        var pending = mock(Connection.class);
        when(pending.getAutoCommit()).thenReturn(false);
        var readOnly = mock(Connection.class);
        when(readOnly.getAutoCommit()).thenReturn(true);
        when(readOnly.isReadOnly()).thenReturn(true);
        var stale = mock(Connection.class);
        when(stale.getAutoCommit()).thenReturn(true);
        when(stale.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_REPEATABLE_READ);
        for (var c : List.of(pending, readOnly, stale)) {
            assertThrows(SQLException.class, () -> MessageReadTransaction.begin(c));
            verify(c, never()).setNetworkTimeout(any(Executor.class), anyInt());
            verify(c, never()).setReadOnly(anyBoolean());
            verify(c, never()).setAutoCommit(anyBoolean());
        }
    }

    @Test
    void closesWithoutQueryWhenDriverIgnoresReadSettings() throws SQLException {
        record DriverState(boolean readOnly, boolean autoCommit, int isolation) {}
        for (var state : List.of(
                new DriverState(false, false, Connection.TRANSACTION_READ_COMMITTED),
                new DriverState(true, true, Connection.TRANSACTION_READ_COMMITTED),
                new DriverState(true, false, Connection.TRANSACTION_REPEATABLE_READ))) {
            var c = mock(Connection.class);
            var source = mock(DataSource.class);
            when(source.getConnection()).thenReturn(c);
            when(c.isReadOnly()).thenReturn(false, state.readOnly());
            when(c.getAutoCommit()).thenReturn(true, state.autoCommit());
            when(c.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED, state.isolation());
            var reader = new MessageExecutionResourceReader(source, Clock.systemUTC());
            assertTrue(reader.observe(selector(MESSAGE_CONTENT)).isEmpty(), state::toString);
            verify(c).setNetworkTimeout(any(Executor.class), eq(5000));
            verify(c).setReadOnly(true);
            verify(c).setAutoCommit(false);
            verify(c, never()).prepareStatement(anyString());
            verify(c, never()).commit();
            verify(c).close();
        }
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
