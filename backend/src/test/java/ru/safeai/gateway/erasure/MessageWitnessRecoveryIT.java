package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Envelope;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

@Tag("integration")
class MessageWitnessRecoveryIT {
    private static final String IMAGE = "pgvector/pgvector:0.8.7-pg16-trixie@sha256:"
            + "9cf8b511f0e9a2c209b61430fc139f1ab9c75edbb31fb1751db6617b246a897a";
    private static final String DB = "safeai_message_witness";
    private static final String ROLE = "safeai_message_witness_publisher";
    private static final String READER = "safeai_message_witness_reader";
    private static final Heads NEXT = new Heads("ab".repeat(32), "bc".repeat(32));
    private static final String CHALLENGE = "77".repeat(32);
    @TempDir Path directory;

    private record Database(PostgreSQLContainer pg, DriverManagerDataSource owner, DriverManagerDataSource publisher,
                            DriverManagerDataSource reader) implements AutoCloseable {
        void seed(MessageWitnessHistory history) throws SQLException {
            try (var c = owner.getConnection(); var s = c.createStatement();
                 var init = c.prepareStatement("SELECT message_witness.initialize(?)")) {
                c.setAutoCommit(false);
                s.execute("SET LOCAL ROLE safeai_message_witness_owner");
                init.setBytes(1, history.genesisDigest());
                init.execute();
                c.commit();
            }
        }

        void admin(String sql) throws SQLException {
            try (var c = owner.getConnection(); var s = c.createStatement()) { s.execute(sql); }
        }

        @Override public void close() { pg.close(); }
    }

    private static Database start() throws Exception {
        var pg = new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName(DB).withUsername("witness_fixture_root").withPassword(UUID.randomUUID().toString())
                .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on");
        try {
            pg.start();
            var root = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            var password = UUID.randomUUID().toString();
            var observerPassword = UUID.randomUUID().toString();
            try (var c = root.getConnection(); var s = c.createStatement()) {
                c.setAutoCommit(false);
                s.execute(Files.readString(Path.of("../infra/message-authority/0002__message_witness.sql")));
                s.execute("ALTER ROLE " + ROLE + " LOGIN PASSWORD '" + password + "'");
                s.execute("ALTER ROLE " + READER + " LOGIN PASSWORD '" + observerPassword + "'");
                c.commit();
            }
            return new Database(pg, root, new DriverManagerDataSource(pg.getJdbcUrl(), ROLE, password),
                    new DriverManagerDataSource(pg.getJdbcUrl(), READER, observerPassword));
        } catch (Exception | Error failure) {
            pg.close();
            throw failure;
        }
    }

    private static MessageWitnessHistory reader(Database db, MessageAuthorityPolicyTest.Fixture f) throws Exception {
        return new MessageWitnessHistory(db.reader, f.policy, f.genesis.snapshot(), f.source.clock);
    }

    @Test
    void reconcilesExactReceiptAcrossRevocationOverMutualTls() throws Exception {
        try (var db = start()) {
            var f = new MessageAuthorityPolicyTest.Fixture(directory, Clock.systemUTC());
            var source = f.source;
            var history = reader(db, f);
            db.seed(history);
            try (var external = MessageAuthorityLedgerIT.start(source.initial);
                 var tls = new MessageWitnessTlsChecks(directory, f.policy, new MessageAuthorityWitness(history,
                         external.observer()::matches, () -> source.measured, f::sign, source.clock))) {
                var channel = tls.channel(true);
                tls.rejectNextClient();
                assertThrows(IOException.class, channel::read);
                assertThrows(IOException.class, () -> tls.channel(false).read());
                assertEquals(0, tls.count());
                assertEquals(source.snapshot, channel.read());
                var ledger = external.ledger();
                var binding = source.binding;
                var guard = new MessageTrustGuard(binding.deploymentId(), source.initial.pin().rootPublicKeyHex(),
                        f.policy.witness(), channel, channel, () -> source.measured, op -> source.receipt,
                        ledger, source.clock);
                var issued = source.clock.instant();
                var e = new Envelope(source.envelope.permitId(), binding, 1, source.initial.pin().snapshotDigest(),
                        issued, issued.plusSeconds(14));
                var proofs = source.signAll(e);
                assertTrue(guard.reserve(e, e.permitId(), binding, proofs));
                assertFalse(guard.reserve(e, e.permitId(), binding, proofs));
                assertFalse(guard.reconcile(e, proofs));
                source.measured = NEXT;
                assertFalse(guard.reconcile(e, proofs));
                history.publish(db.publisher, ledger, () -> source.measured, f.change(f.genesis, NEXT));
                var changed = reader(db, f).verified();
                var revoked = f.revoke(changed);
                history.publish(db.publisher, ledger, () -> source.measured, revoked);
                assertEquals(revoked.next(), reader(db, f).verified().head());
                assertFalse(guard.current(e, e.permitId(), binding, proofs));
                source.committed(); // Wrong commitment from a different envelope.
                assertFalse(guard.reconcile(e, proofs));
                source.receipt = new Receipt(binding.operationId(), e.permitId(), binding.tenantId(), binding.ownerId(),
                        binding.chatId(), binding.messageId(), binding.scope(), binding.requestId(),
                        MessageExecutionPermitVerifier.permitCommitment(e, proofs), "LOCAL_CONTENT_MASKED");
                assertTrue(guard.reconcile(e, proofs));
                assertTrue(guard.reconcile(e, proofs));
                assertFalse(guard.reserve(e, e.permitId(), binding, proofs));
                assertTrue(tls.count() >= 10);
                System.out.println("MESSAGE AUTHORITY JDBC MTLS RECOVERY PASS");
            }
        }
    }

    @Test
    void partialPublishBlocksUntilExactReadbackAndRejectsRestoredWitness() throws Exception {
        try (var db = start()) {
            var f = new MessageAuthorityPolicyTest.Fixture(directory, Clock.systemUTC());
            var history = reader(db, f);
            db.seed(history);
            try (var external = MessageAuthorityLedgerIT.start(f.source.initial)) {
                var ledger = external.ledger();
                var entry = f.change(f.genesis, NEXT);
                var id = f.source.binding.deploymentId();
                var witness = new MessageAuthorityWitness(history, external.observer()::matches, () -> f.source.measured,
                        f::sign, f.source.clock);
                var calls = new AtomicInteger();
                f.source.measured = NEXT;
                assertThrows(IOException.class, () -> history.publish(db.publisher, ledger, () -> {
                    if (calls.incrementAndGet() == 2) throw new IOException("Acknowledgement lost");
                    return NEXT;
                }, entry));
                assertEquals(entry.next(), history.verified().head());
                assertTrue(ledger.matches(f.source.initial));
                assertThrows(GeneralSecurityException.class, () -> witness.attest(id, CHALLENGE));
                var wrong = f.change(f.genesis, new Heads(NEXT.issuer(), NEXT.backend()));
                assertThrows(SQLException.class, () -> history.reconcile(ledger, () -> NEXT, wrong));
                assertThrows(SQLException.class, () -> history.reconcile(ledger, () -> f.source.initial.journals(), entry));
                reader(db, f).reconcile(ledger, () -> NEXT, entry);
                assertEquals(entry.next(), witness.attest(id, CHALLENGE).reply().head());
                assertThrows(IllegalArgumentException.class, () -> history.publish(db.publisher, ledger, () -> NEXT, entry));
                assertThrows(SQLException.class, () -> db.admin("DELETE FROM message_witness.history"));
                db.admin("ALTER TABLE message_witness.history DISABLE TRIGGER immutable;"
                        + "DELETE FROM message_witness.history WHERE sequence=2;"
                        + "ALTER TABLE message_witness.history ENABLE ALWAYS TRIGGER immutable");
                f.source.measured = f.source.initial.journals();
                assertThrows(GeneralSecurityException.class, () -> witness.attest(id, CHALLENGE));
                assertTrue(ledger.matches(entry.next()));
            }
        }
    }

    @Test
    void rejectsUnseededCorruptOrOverprivilegedHistoryAndUnstableSigning() throws Exception {
        try (var db = start()) {
            var f = new MessageAuthorityPolicyTest.Fixture(directory, Clock.systemUTC());
            var history = reader(db, f);
            assertThrows(SQLException.class, history::verified);
            db.seed(history);
            assertThrows(SQLException.class, () -> db.seed(history));
            assertEquals(f.genesis.head(), history.verified().head());
            var id = f.source.binding.deploymentId();
            var witness = new MessageAuthorityWitness(history, f.genesis.head()::equals, () -> f.source.measured,
                    frame -> {
                        f.source.measured = NEXT;
                        return f.sign(frame);
                    }, f.source.clock);
            assertThrows(GeneralSecurityException.class, () -> witness.attest(UUID.randomUUID(), CHALLENGE));
            assertThrows(GeneralSecurityException.class, () -> witness.attest(id, "bad"));
            assertThrows(GeneralSecurityException.class, () -> witness.attest(id, CHALLENGE));
            assertEquals(NEXT, f.source.measured);
            db.admin("GRANT UPDATE ON message_witness.history TO safeai_message_witness_reader");
            assertThrows(SQLException.class, history::verified);
            db.admin("REVOKE UPDATE ON message_witness.history FROM safeai_message_witness_reader");
            assertEquals(f.genesis.head(), history.verified().head());
            db.admin("ALTER TABLE message_witness.history DISABLE TRIGGER immutable;"
                    + "UPDATE message_witness.history SET payload=sha256(payload);"
                    + "ALTER TABLE message_witness.history ENABLE ALWAYS TRIGGER immutable");
            assertThrows(SQLException.class, history::verified);
        }
    }
}
