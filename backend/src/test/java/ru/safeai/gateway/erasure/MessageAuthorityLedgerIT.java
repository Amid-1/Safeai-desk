package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.ExternalPin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

@Tag("integration")
class MessageAuthorityLedgerIT {
    private static final String IMAGE = "pgvector/pgvector:0.8.7-pg16-trixie@sha256:"
            + "9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a";
    private static final String DB = "safeai_message_authority";
    private static final String ROLE = "safeai_message_authority_ledger";
    private static final String READER = "safeai_message_authority_reader";
    private static final String ROOT_KEY = "302a300506032b6570032100" + "39".repeat(32);
    private static final Heads JOURNALS = new Heads("01".repeat(32), "02".repeat(32));
    private final Head initial = new Head(1, new ExternalPin(UUID.randomUUID(), 1, "ab".repeat(32), ROOT_KEY), JOURNALS);

    record Fixture(PostgreSQLContainer pg, DriverManagerDataSource root, DriverManagerDataSource actor,
                   DriverManagerDataSource reader, Head floor)
            implements AutoCloseable {
        MessageAuthorityLedger ledger() {
            return new MessageAuthorityLedger(actor, floor);
        }

        MessageAuthorityLedger observer() {
            return new MessageAuthorityLedger(reader, floor);
        }

        void initialize() throws SQLException {
            try (var c = root.getConnection(); var s = c.createStatement();
                 var init = c.prepareStatement("SELECT message_authority.initialize(?,?,?,?,?,?,?)")) {
                c.setAutoCommit(false);
                s.execute("SET LOCAL ROLE safeai_message_authority_owner");
                init.setObject(1, floor.pin().deploymentId());
                init.setString(2, floor.pin().rootPublicKeyHex());
                init.setLong(3, floor.sequence());
                init.setLong(4, floor.pin().revision());
                init.setString(5, floor.pin().snapshotDigest());
                init.setString(6, floor.journals().backend());
                init.setString(7, floor.journals().issuer());
                init.execute();
                c.commit();
            }
        }

        @Override public void close() {
            pg.close();
        }
    }

    static Fixture start(Head floor) throws Exception {
        return database(floor, true);
    }

    record Unseeded(PostgreSQLContainer pg, DriverManagerDataSource root, DriverManagerDataSource actor,
                    DriverManagerDataSource reader) implements AutoCloseable {
        Fixture bind(Head floor) {
            return new Fixture(pg, root, actor, reader, floor);
        }

        @Override public void close() { pg.close(); }
    }

    private static Fixture database(Head floor, boolean initialize) throws Exception {
        var fixture = unseeded().bind(floor);
        try {
            if (initialize) fixture.initialize();
            return fixture;
        } catch (Exception | Error failure) {
            fixture.close();
            throw failure;
        }
    }

    static Unseeded unseeded() throws Exception {
        var pg = new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DB).withUsername("authority_fixture_root").withPassword(UUID.randomUUID().toString())
                .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on");
        try {
            pg.start();
            var root = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            var password = UUID.randomUUID().toString();
            var observerPassword = UUID.randomUUID().toString();
            try (var c = root.getConnection(); var s = c.createStatement()) {
                c.setAutoCommit(false);
                s.execute(Files.readString(Path.of("../infra/message-authority/0001__message_authority_ledger.sql")));
                s.execute("ALTER ROLE " + ROLE + " LOGIN PASSWORD '" + password + "'");
                s.execute("ALTER ROLE " + READER + " LOGIN PASSWORD '" + observerPassword + "'");
                c.commit();
            }
            return new Unseeded(pg, root, new DriverManagerDataSource(pg.getJdbcUrl(), ROLE, password),
                    new DriverManagerDataSource(pg.getJdbcUrl(), READER, observerPassword));
        } catch (Exception | Error failure) {
            pg.close();
            throw failure;
        }
    }

    private static Burn burn(String octet) {
        return new Burn(Stream.generate(UUID::randomUUID).limit(8).toList(), octet.repeat(32));
    }

    @Test
    void restartPreservesBurnAndConfirmation() throws Exception {
        try (var db = start(initial)) {
            var burn = burn("aa");
            assertFalse(db.ledger().markConfirmed(initial, burn));
            assertTrue(db.ledger().reserve(initial, burn));
            var restarted = db.ledger();
            assertTrue(restarted.reserved(burn));
            assertFalse(restarted.reserve(initial, burn));
            var reordered = new ArrayList<>(burn.refs());
            Collections.swap(reordered, 2, 5);
            assertFalse(restarted.reserved(new Burn(reordered, burn.commitment())));
            assertFalse(restarted.reserved(new Burn(burn.refs(), "cc".repeat(32))));
            var next = new Head(2, initial.pin(), new Heads("03".repeat(32), "04".repeat(32)));
            assertTrue(restarted.retain(next));
            assertFalse(restarted.markConfirmed(initial, burn));
            assertTrue(restarted.markConfirmed(next, burn));
            assertTrue(db.ledger().markConfirmed(next, burn));
            assertFalse(db.ledger().reserve(next, burn));
            try (var c = db.root.getConnection(); var s = c.createStatement();
                 var r = s.executeQuery("SELECT count(*) FROM message_authority.confirmations")) {
                assertTrue(r.next());
                assertEquals(1, r.getInt(1));
            }
        }
    }

    @Test
    void concurrentReservationsAndPartialCollision() throws Exception {
        try (var db = start(initial); var pool = Executors.newFixedThreadPool(2)) {
            var first = burn("aa");
            var second = burn("bb");
            var overlap = new ArrayList<>(second.refs());
            overlap.set(7, first.refs().getFirst());
            var conflicting = new Burn(overlap, second.commitment());
            var barrier = new CyclicBarrier(2);
            var results = List.of(first, conflicting).stream().map(attempt -> pool.submit(() -> {
                var client = db.ledger();
                barrier.await(10, TimeUnit.SECONDS);
                return client.reserve(initial, attempt);
            })).toList();
            boolean won = results.getFirst().get(15, TimeUnit.SECONDS);
            assertNotEquals(won, results.getLast().get(15, TimeUnit.SECONDS));
            assertEquals(won, db.ledger().reserved(first));
            assertEquals(!won, db.ledger().reserved(conflicting));
            var retryRefs = new ArrayList<>(won ? conflicting.refs() : first.refs());
            retryRefs.set(won ? 7 : 0, UUID.randomUUID());
            assertTrue(db.ledger().reserve(initial, new Burn(retryRefs, won ? conflicting.commitment() : first.commitment())));
        }
    }

    @Test
    void rejectsRollbackForkAndWrongDeployment() throws Exception {
        try (var db = start(initial)) {
            var ledger = db.ledger();
            var newer = new ExternalPin(initial.pin().deploymentId(), 2, "cd".repeat(32), ROOT_KEY);
            var next = new Head(2, newer, JOURNALS);
            assertTrue(ledger.matches(initial));
            assertFalse(ledger.matches(next));
            assertFalse(new MessageAuthorityLedger(db.actor, next).retain(next));
            assertFalse(ledger.retain(new Head(3, newer, JOURNALS)));
            var skipped = new ExternalPin(newer.deploymentId(), 3, newer.snapshotDigest(), ROOT_KEY);
            assertFalse(ledger.retain(new Head(2, skipped, JOURNALS)));
            assertTrue(ledger.retain(next));
            assertTrue(ledger.retain(next));
            assertFalse(ledger.matches(initial));
            assertFalse(ledger.retain(initial));
            assertFalse(ledger.reserve(initial, burn("aa")));
            assertFalse(ledger.retain(new Head(3, initial.pin(), JOURNALS)));
            assertFalse(ledger.retain(new Head(2, newer, new Heads("55".repeat(32), JOURNALS.issuer()))));
            var split = new ExternalPin(newer.deploymentId(), 2, "ef".repeat(32), ROOT_KEY);
            assertFalse(ledger.retain(new Head(3, split, JOURNALS)));
            var wrong = new Head(3, new ExternalPin(UUID.randomUUID(), 3, "ee".repeat(32), ROOT_KEY), JOURNALS);
            assertFalse(ledger.retain(wrong));
            assertFalse(new MessageAuthorityLedger(db.actor, wrong).matches(wrong));
            assertTrue(db.ledger().matches(next));
        }
    }

    @Test
    void requiresProvisioningAndNarrowPrivileges() throws Exception {
        try (var db = database(initial, false)) {
            var ledger = db.ledger();
            assertFalse(ledger.retain(initial));
            assertFalse(ledger.reserve(initial, burn("aa")));
            db.initialize();
            assertThrows(SQLException.class, db::initialize);
            assertTrue(ledger.matches(initial));
            assertTrue(db.observer().matches(initial));
            assertThrows(SQLException.class, () -> db.observer().retain(initial));
            try (var c = db.reader.getConnection(); var s = c.createStatement()) {
                assertEquals("42501", assertThrows(SQLException.class, () -> s.execute(
                        "SELECT message_authority.transition('retain',NULL,NULL,NULL,NULL,NULL,NULL)")).getSQLState());
            }
            try (var c = db.actor.getConnection(); var s = c.createStatement()) {
                for (String sql : List.of("SELECT * FROM message_authority.heads",
                        "TRUNCATE message_authority.used_refs",
                        "SELECT message_authority.initialize(NULL,NULL,1,1,NULL,NULL,NULL)")) {
                    assertEquals("42501", assertThrows(SQLException.class, () -> s.execute(sql)).getSQLState());
                }
            }
            try (var c = db.root.getConnection(); var s = c.createStatement()) {
                assertEquals("23514", assertThrows(SQLException.class,
                        () -> s.execute("DELETE FROM message_authority.heads")).getSQLState());
                s.execute("GRANT SELECT ON message_authority.heads TO " + ROLE);
                assertEquals("42501", assertThrows(SQLException.class, () -> ledger.retain(initial)).getSQLState());
                s.execute("REVOKE SELECT ON message_authority.heads FROM " + ROLE);
                s.execute("ALTER ROLE " + ROLE + " SET synchronous_commit=off");
                assertEquals("42501", assertThrows(SQLException.class, () -> ledger.reserve(initial, burn("cc"))).getSQLState());
            }
        }
    }
}
