package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChatExecutionPermitJournalLabTest {
    private static final String SQL = "SELECT permit_issuance_lab.reserve(?,?,?,?)";

    @Test
    void bindsExactReservationAndClosesResourcesBeforeSuccess() throws SQLException {
        var f = new Fixture();
        when(f.rows.next()).thenReturn(true, false);
        when(f.rows.getBoolean(1)).thenReturn(true);
        assertTrue(f.journal.reserve(f.reservation));
        verify(f.connection).createArrayOf(eq("uuid"), aryEq(f.reservation.references().toArray()));
        verify(f.statement).setQueryTimeout(5);
        verify(f.statement).setObject(1, f.reservation.permitId());
        verify(f.statement).setString(2, f.reservation.digest());
        verify(f.statement).setArray(3, f.refs);
        verify(f.statement).setObject(4, OffsetDateTime.ofInstant(f.reservation.deadline(), ZoneOffset.UTC));
        var ordered = inOrder(f.rows, f.statement, f.refs, f.connection);
        ordered.verify(f.rows).close();
        ordered.verify(f.statement).close();
        ordered.verify(f.refs).free();
        ordered.verify(f.connection).close();
    }

    @Test
    void refusesNonAutocommitConnection() throws SQLException {
        var f = new Fixture();
        when(f.connection.getAutoCommit()).thenReturn(false);
        assertThrows(SQLException.class, () -> f.journal.reserve(f.reservation));
        verifyNoInteractions(f.statement, f.refs, f.rows);
        verify(f.connection).close();
    }

    @Test
    void emptyResultCannotAuthorize() throws SQLException {
        var f = new Fixture();
        assertFalse(f.journal.reserve(f.reservation));
        f.verifyClosed();
    }

    @Test
    void negativeResultCannotAuthorize() throws SQLException {
        var f = new Fixture();
        when(f.rows.next()).thenReturn(true);
        assertFalse(f.journal.reserve(f.reservation));
        f.verifyClosed();
    }

    @Test
    void nullResultCannotAuthorize() throws SQLException {
        var f = new Fixture();
        when(f.rows.next()).thenReturn(true);
        when(f.rows.wasNull()).thenReturn(true);
        assertFalse(f.journal.reserve(f.reservation));
        f.verifyClosed();
    }

    @Test
    void multipleRowsCannotAuthorize() throws SQLException {
        var f = new Fixture();
        when(f.rows.next()).thenReturn(true, true);
        when(f.rows.getBoolean(1)).thenReturn(true);
        assertFalse(f.journal.reserve(f.reservation));
        f.verifyClosed();
    }

    @Test
    void queryFailurePropagatesAndReleasesResources() throws SQLException {
        var f = new Fixture();
        when(f.statement.executeQuery()).thenThrow(new SQLException("lab query failed"));
        assertThrows(SQLException.class, () -> f.journal.reserve(f.reservation));
        verify(f.statement).close();
        verify(f.refs).free();
        verify(f.connection).close();
    }

    private static final class Fixture {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final Array refs = mock(Array.class);
        final ChatExecutionPermitJournalLab journal = new ChatExecutionPermitJournalLab(source);
        final ChatExecutionPermitIssuer.Reservation reservation;

        Fixture() throws SQLException {
            List<UUID> ids = IntStream.rangeClosed(1, 11).mapToObj(i -> new UUID(0, i)).toList();
            reservation = new ChatExecutionPermitIssuer.Reservation(ids.getFirst(), "a".repeat(64), ids,
                Instant.parse("2026-11-29T10:00:00Z"));
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.createArrayOf(eq("uuid"), any(Object[].class))).thenReturn(refs);
            when(connection.prepareStatement(SQL)).thenReturn(statement);
            when(statement.executeQuery()).thenReturn(rows);
        }

        void verifyClosed() throws SQLException {
            verify(rows).close();
            verify(statement).close();
            verify(refs).free();
            verify(connection).close();
        }
    }
}
