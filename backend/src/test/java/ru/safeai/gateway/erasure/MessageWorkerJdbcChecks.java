package ru.safeai.gateway.erasure;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageExecutionWorker.Outcome.*;

/** Three independent disposable databases. All test admissions, keys and observations stay local. */
final class MessageWorkerJdbcChecks {
    private static final String DB = "safeai_message_source_disposable";
    private static final String VALUES = "(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    static void run(PostgreSQLContainer pg, Connection root, Connection migrator, MessageReviewReader reader,
                    MessageExecutionResourceReader resources, MessageReviewReader.Observation decision,
                    MessageExecutionResourceReader.Resource resource) throws Exception {
        trial(pg, root, migrator, reader, resources, decision, resource, MessageWorkerJdbcChecks::synthetic);
        System.out.println("MESSAGE UNIFIED JDBC PASS");
    }

    record Issued(MessageIdentityAuthority identity, MessageTrustChecks.Fixture fixture) { }

    @FunctionalInterface
    interface Factory {
        Issued issue(Path directory, MessageIdentitySourceIT.Service service, MessageIssuerSourceChecks issuer,
                     MessageReviewReader reader, MessageExecutionResourceReader resources,
                     MessageReviewReader.Observation decision, MessageExecutionResourceReader.Resource resource)
                throws Exception;
    }

    private static Issued synthetic(Path directory, MessageIdentitySourceIT.Service service,
                                    MessageIssuerSourceChecks issuer, MessageReviewReader reader,
                                    MessageExecutionResourceReader resources, MessageReviewReader.Observation decision,
                                    MessageExecutionResourceReader.Resource resource) throws Exception {
        return attested(directory, service, issuer, reader, resources, decision, resource).issued();
    }

    record Attested(Issued issued, MessageIdentityAuthority.SignedPair pair) { }

    static Attested attested(Path directory, MessageIdentitySourceIT.Service service,
                             MessageIssuerSourceChecks issuer, MessageReviewReader reader,
                             MessageExecutionResourceReader resources, MessageReviewReader.Observation decision,
                             MessageExecutionResourceReader.Resource resource) throws Exception {
        var b = decision.binding();
        var permit = decision.permitId();
        var pair = service.prepare(b,permit);
        var clock = Clock.tick(Clock.systemUTC(), java.time.Duration.ofNanos(1000));
        var signed = MessageIdentityChecks.sign(b, pair, pair.consumedAt(), pair.consumedAt().plusSeconds(14));
        var identity = new MessageIdentityAuthority(signed, signed::policy, service.reader, Clock.systemUTC());
        var f = new MessageTrustChecks.Fixture(directory,b,permit,pair.consumedAt(),
                clock, (candidate,evidence,plan,snapshot,pin) -> {
            var fresh = reader.observe(b.operationId()).orElseThrow();
            var actual = resources.observe(resource.selector()).orElseThrow().resource();
            assertEquals(resource,actual);
            assertEquals(b,fresh.binding());
            assertEquals(permit,fresh.permitId());
            assertTrue(fresh.matches(actual,clock.instant()));
            assertTrue(identity.current(b,permit,candidate.issuedAt(),candidate.expiresAt(),clock.instant()));
            assertTrue(new MessageExecutionPermitVerifier(clock).verifyBeforeSigning(
                    candidate,permit,b,snapshot,pin,evidence,plan));
            var source = observationCommitment(permit,b,snapshot,pin,candidate.expiresAt());
            var frame = digest(permitFrame(candidate,plan,evidence));
            issuer.publish(candidate,source);
            issuer.reserve(candidate,evidence,plan,source,frame);
            assertFalse(issuer.current(candidate,source,frame,"00".repeat(32)));
        });
        return new Attested(new Issued(identity, f), signed);
    }

    static void trial(PostgreSQLContainer pg, Connection root, Connection migrator, MessageReviewReader reader,
                      MessageExecutionResourceReader resources, MessageReviewReader.Observation decision,
                      MessageExecutionResourceReader.Resource resource, Factory factory) throws Exception {
        assertEquals(DB, pg.getDatabaseName());
        assertEquals(DB, migrator.getCatalog());
        var receipts = MessageReviewReaderIT.login(pg,root,"safeai_message_receipt_reader_lab");
        var writer = new DriverManagerDataSource(pg.getJdbcUrl(),"safeai_chat_erasure_worker",
                "test-only-worker-password");
        install(migrator, false);
        var b = decision.binding();
        var permit = decision.permitId();
        var receiptReader = new MessageTrustReceiptReader(receipts);
        assertNull(receiptReader.read(b.operationId()));
        Path directory = Files.createTempDirectory("safeai-unified-");
        try (var service = MessageIdentitySourceIT.start(); var issuer = MessageIssuerSourceChecks.start()) {
            var result = factory.issue(directory, service, issuer, reader, resources, decision, resource);
            var identity = result.identity();
            var f = result.fixture();
            var clock = f.clock;
            assertEquals(b, f.binding);
            assertEquals(permit, f.envelope.permitId());
            var e = f.envelope;
            var p = f.proofs.get(3);
            var plan = new PermitPlan(p.keyId(),p.nonce(),p.issuedAt(),p.expiresAt());
            var frame = digest(permitFrame(e,plan,f.proofs.subList(0,3)));
            var source = observationCommitment(permit,b,f.snapshot,f.head.pin(),e.expiresAt());
            var commitment = permitCommitment(e,f.proofs);
            MessageTrustGuard.Measurement measure = () -> new MessageTrustGuard.Heads(
                    measureBackend(migrator),issuer.measure());
            f.publishMeasurement(measure.read());
            var trust = f.guard(receiptReader,measure);
            assertTrue(trust.current(e, permit, b, f.proofs));
            assertTrue(identity.current(b,permit,e.issuedAt(),e.expiresAt(),clock.instant()));
            assertTrue(reader.observe(b.operationId()).orElseThrow().matches(resource, clock.instant()));
            assertEquals(resource,resources.observe(resource.selector()).orElseThrow().resource());
            if (!f.externalPermit()) {
                issuer.finish(e,frame,commitment);
                assertFalse(trust.current(e,permit,b,f.proofs)); // signed head predates terminal outcome
                f.publishMeasurement(measure.read());
            }
            // An external issuer already persisted and independently confirmed the exact outcome.
            assertTrue(issuer.current(e,source,frame,commitment));
            assertFalse(issuer.current(e,source,frame,"00".repeat(32)));
            assertTrue(trust.current(e,permit,b,f.proofs));
            admit(migrator, e, f.proofs);
            f.publishMeasurement(measure.read());
            var changed = new java.util.ArrayList<>(f.proofs);
            changed.set(3,new Proof(p.purpose(),p.keyId(),p.nonce(),p.issuedAt(),p.expiresAt(),"00".repeat(64)));
            try (var wrong = new Tx(writer,e,changed)) {
                assertFalse(wrong.lock(), "Admission row must match every signed value");
            }
            // Exercise the real mask and journal, then roll back before the worker trial.
            try (var tx = new Tx(writer,e,f.proofs)) {
                assertTrue(tx.lock());
                // A concurrent hold writer cannot slip past the negative check while the mask is pending.
                migrator.setAutoCommit(false);
                try (var other = migrator.createStatement()) {
                    assertEquals("55P03",assertThrows(SQLException.class,() -> other.execute(
                            "LOCK TABLE public.chat_retention_holds_v86 IN ROW EXCLUSIVE MODE NOWAIT")).getSQLState());
                } finally {
                    migrator.rollback();
                    migrator.setAutoCommit(true);
                }
                assertTrue(tx.apply());
                assertNull(receiptReader.read(b.operationId()));
            }
            assertEquals(resource, resources.observe(resource.selector()).orElseThrow().resource());
            assertNull(receiptReader.read(b.operationId()));
            var worker = new MessageExecutionWorker(b.deploymentId(),Clock.systemUTC(),trust,identity,
                    (candidate,digest,hash) -> issuer.current(candidate,source,digest,hash),
                    reader::observe,resources::observe, (envelope, proofs) -> new Tx(writer,envelope,proofs));
            // The server commits, but the write adapter loses its acknowledgement.
            assertEquals(UNKNOWN,worker.execute(e,f.proofs));
            assertEquals(DENIED,worker.execute(e,f.proofs));
            assertEquals(UNKNOWN,worker.reconcile(e,f.proofs)); // old witness cannot confirm new journal
            f.publishMeasurement(measure.read());
            assertEquals(LOCAL_CONTENT_MASKED,worker.reconcile(e,f.proofs));
            issuer.revoke(e);
            assertFalse(issuer.current(e,source,frame,commitment));
            assertEquals(UNKNOWN,worker.reconcile(e,f.proofs));
            f.publishMeasurement(measure.read());
            assertEquals(LOCAL_CONTENT_MASKED,worker.reconcile(e,f.proofs)); // historical receipt only
            assertTrue(resources.observe(resource.selector()).isEmpty());
            assertNotNull(receiptReader.read(b.operationId()));
            try (var s = migrator.createStatement()) {
                try (var rs = s.executeQuery("""
                        SELECT count(*) FROM public.message_journal_r3b j JOIN public.chat_messages m
                        ON m.id=j.message_id AND m.organization_id=j.tenant_id AND m.session_id=j.chat_id
                        WHERE m.content='[СОДЕРЖИМОЕ УДАЛЕНО]' AND j.outcome='LOCAL_CONTENT_MASKED'
                        """)) {
                    assertTrue(rs.next());
                    assertEquals(1,rs.getLong(1));
                }
                s.execute("GRANT SELECT(recorded_at) ON public.message_journal_r3b TO safeai_message_receipt_reader_lab");
                assertNull(receiptReader.read(b.operationId()));
                s.execute("REVOKE SELECT(recorded_at) ON public.message_journal_r3b FROM safeai_message_receipt_reader_lab");
                assertNotNull(receiptReader.read(b.operationId()));
            }
        } finally {
            try (var files = Files.list(directory)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(directory);
        }
    }

    // Test observer hashes the two disposable tables in one snapshot, outside the write transaction.
    static String measureBackend(Connection c) throws SQLException {
        try (var s = c.prepareStatement("""
                SELECT encode(sha256(convert_to(jsonb_build_array('MESSAGE_BACKEND_LAB_V1',
                    (SELECT jsonb_agg(a ORDER BY operation_id) FROM public.message_admission_r3b a),
                    (SELECT jsonb_agg(j ORDER BY operation_id) FROM public.message_journal_r3b j))::text,'UTF8')),'hex')
                """)) {
            s.setQueryTimeout(4);
            try (var result = s.executeQuery()) {
                assertTrue(result.next());
                return result.getString(1);
            }
        }
    }

    static void install(Connection c, boolean isolated) throws Exception {
        var base = Path.of("src/test/resources/erasure-pending");
        byte[] bytes = Files.readAllBytes(base.resolve("message-worker.sql"));
        assertEquals("4cb71a73e1bb60462164e1294a7fa762c1c2a3ed0ffae1594f8966b082d6886b",digest(bytes));
        // Reuse the exact disposable V106 worker in a second, explicitly named disposable DB.
        String original = new String(bytes,StandardCharsets.UTF_8);
        assertEquals(5,original.split("safeai_v106_disposable",-1).length);
        String step = Files.readString(base.resolve("message-unified-worker.sql"));
        assertTrue(c.getAutoCommit());
        assertEquals(DB, c.getCatalog());
        if (isolated) {
            original = original.replace("safeai_chat_erasure_worker", "safeai_message_worker");
            step = step.replace("safeai_chat_erasure_worker", "safeai_message_worker")
                    .replace("message_candidate_lab", "message_worker_step_r3b");
        }
        c.setAutoCommit(false);
        try (var stmt = c.createStatement()) {
            stmt.execute(original.replace("safeai_v106_disposable",DB));
            stmt.execute(step);
            c.commit();
        } finally {
            c.rollback();
            c.setAutoCommit(true);
        }
    }

    static void admit(Connection migrator, Envelope e, List<Proof> proofs) throws Exception {
        assertEquals(DB, migrator.getCatalog());
        try (var stmt = migrator.prepareStatement("INSERT INTO public.message_admission_r3b VALUES " + VALUES)) {
            bind(stmt, 1, e, proofs);
            assertEquals(1, stmt.executeUpdate());
        }
    }

    private static void bind(PreparedStatement s, int i, Envelope e, List<Proof> proofs) throws Exception {
        var b = e.binding();
        var v = b.versions();
        var hex = HexFormat.of();
        var permit = proofs.stream().filter(p -> p.purpose()==Purpose.PERMIT).findFirst().orElseThrow();
        for (Object value : List.of(b.operationId(),e.permitId(),b.tenantId(),b.ownerId(),b.chatId(),b.messageId(),
                b.scope().name(),v.chatVersion(),v.ownerTokenVersion(),v.authVersion(),v.policyVersion(),v.authorityEpoch(),
                v.holdsEpoch(),e.issuedAt().atOffset(ZoneOffset.UTC),e.expiresAt().atOffset(ZoneOffset.UTC),false,
                b.deploymentId(),b.requestId(),b.caseId(),b.reviewerId(),b.approverId(),v.caseVersion(),v.reviewVersion(),
                v.reviewerTokenVersion(),v.approverTokenVersion(),hex.parseHex(b.intakeDigest()),hex.parseHex(b.manifestDigest()),
                hex.parseHex(b.evidenceDigest()),e.trustRevision(),hex.parseHex(e.trustDigest()),permit.keyId())) {
            s.setObject(i++,value);
        }
        for (var purpose : Purpose.values()) {
            s.setObject(i++,proofs.stream().filter(p -> p.purpose()==purpose).findFirst().orElseThrow().nonce());
        }
        s.setBytes(i++,hex.parseHex(permit.signature()));
        s.setBytes(i,hex.parseHex(permitCommitment(e,proofs)));
    }

    private static final class Tx implements MessageExecutionWorker.Transaction {
        private final Connection c;
        private final Envelope e;
        private final List<Proof> proofs;
        private boolean committed;

        Tx(DataSource writer, Envelope e, List<Proof> proofs) throws SQLException {
            this.e = e;
            this.proofs = proofs;
            c = writer.getConnection();
            try {
                if (!c.getAutoCommit() || c.isReadOnly() || !DB.equals(c.getCatalog())
                        || c.getTransactionIsolation()!=Connection.TRANSACTION_READ_COMMITTED) throw new SQLException();
                c.setNetworkTimeout(Runnable::run,5000);
                c.setAutoCommit(false);
                try (var stmt = c.createStatement()) {
                    stmt.execute("SET LOCAL synchronous_commit=on");
                    stmt.execute("SET LOCAL idle_in_transaction_session_timeout='8s'");
                    stmt.execute("SET LOCAL statement_timeout='5s'");
                }
            } catch (SQLException failure) {
                c.close();
                throw failure;
            }
        }

        private boolean call(boolean apply) throws Exception {
            try (var stmt = c.prepareStatement("SELECT public.message_candidate_lab(?,ROW" + VALUES
                    + "::public.message_admission_r3b)")) {
                stmt.setQueryTimeout(5);
                stmt.setBoolean(1,apply);
                bind(stmt,2,e,proofs);
                try (var rows = stmt.executeQuery()) {
                    return rows.next() && rows.getBoolean(1) && !rows.next();
                }
            }
        }
        @Override public boolean lock() throws Exception { return call(false); }
        @Override public boolean apply() throws Exception { return call(true); }
        @Override public void commit() throws SQLException {
            c.commit();
            committed = true;
            throw new SQLException("Injected lost commit acknowledgement");
        }
        @Override public void close() throws SQLException {
            try (c) {
                if (!committed) c.rollback();
            }
        }
    }
}
