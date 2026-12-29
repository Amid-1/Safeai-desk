package ru.safeai.gateway.erasure;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;
import static ru.safeai.gateway.erasure.MessageWorkerProcessChecks.*;

/** V113 and four external databases. No deployed roles, real identity provider or production keys. */
@Tag("integration")
class MessageWorkerIsolatedIT {
    @TempDir Path directory;

    @Test
    void rejectsDriftAndRollsBackIncompleteSteps() throws Exception {
        MessageReviewReaderIT.scenario((pg, root, migrator, reader, resources, decision, resource) -> {
            var receipts = MessageReviewReaderIT.login(pg, root, "safeai_message_receipt_reader_lab");
            var writer = MessageReviewReaderIT.login(pg, root, ROLE);
            var jdbc = new MessageWorkerTransaction(writer, DB, STEP);
            var journal = new MessageTrustReceiptReader(receipts);
            var clock = Clock.tick(Clock.systemUTC(), Duration.ofNanos(1000));
            var issued = clock.instant();
            var f = new MessageTrustChecks.Fixture(directory, decision.binding(), decision.permitId(), issued, clock, null);
            var e = f.envelope;
            // No such capability on the migrated database.
            assertThrows(SQLException.class, () -> jdbc.open(e, f.proofs));
            MessageWorkerJdbcChecks.install(migrator, true);
            assertThrows(SQLException.class, () -> new MessageWorkerTransaction(writer, DB, "00".repeat(32))
                    .open(e, f.proofs));
            assertThrows(SQLException.class, () -> new MessageWorkerTransaction(receipts, DB, STEP).open(e, f.proofs));
            assertThrows(SQLException.class, () -> new MessageWorkerTransaction(writer, "wrong_database", STEP)
                    .open(e, f.proofs));
            try (var tx = jdbc.open(e, f.proofs)) {
                assertFalse(tx.lock());
                assertThrows(SQLException.class, tx::apply);
            }
            MessageWorkerJdbcChecks.admit(migrator, e, f.proofs);
            var altered = new ArrayList<>(f.proofs);
            var p = altered.get(3);
            altered.set(3, new Proof(p.purpose(), p.keyId(), p.nonce(), p.issuedAt(), p.expiresAt(), "00".repeat(64)));
            try (var tx = jdbc.open(e, altered)) {
                assertFalse(tx.lock());
                assertThrows(SQLException.class, tx::commit);
            }
            try (var tx = jdbc.open(e, f.proofs)) {
                assertThrows(SQLException.class, tx::apply);
                assertThrows(SQLException.class, tx::lock);
            }
            try (var tx = jdbc.open(e, f.proofs); var other = migrator.createStatement()) {
                assertTrue(tx.lock());
                migrator.setAutoCommit(false);
                try {
                    for (String table : new String[]{"chat_retention_holds_v86", "erasure_review_holds_v105",
                            "message_review_revocations_lab"}) {
                        assertEquals("55P03", assertThrows(SQLException.class, () -> other.execute(
                                "LOCK TABLE public." + table + " IN ROW EXCLUSIVE MODE NOWAIT")).getSQLState());
                        migrator.rollback();
                    }
                } finally {
                    migrator.rollback();
                    migrator.setAutoCommit(true);
                }
                assertTrue(tx.apply());
                assertNull(journal.read(e.binding().operationId()));
                assertThrows(SQLException.class, tx::apply);
                assertThrows(SQLException.class, tx::commit);
            }
            try (var tx = jdbc.open(e, f.proofs); var other = migrator.createStatement()) {
                other.execute("GRANT SELECT (operation_id) ON public.message_journal_r3b TO safeai_message_worker");
                assertThrows(SQLException.class, tx::lock);
                assertThrows(SQLException.class, () -> jdbc.open(e, f.proofs));
                other.execute("REVOKE SELECT (operation_id) ON public.message_journal_r3b FROM safeai_message_worker");
            }
            try (var tx = jdbc.open(e, f.proofs)) {
                assertTrue(tx.lock());
                assertTrue(tx.apply());
            }
            assertEquals(resource, resources.observe(resource.selector()).orElseThrow().resource());
            assertNull(journal.read(e.binding().operationId()));
        });
    }

    @Test
    void reconcilesOnlyAfterCommittedJvmCrash() throws Exception {
        var peers = MessageWitnessTlsChecks.prepare(directory);
        var readers = new AtomicReference<MessageReviewReaderIT.Readers>();
        MessageReviewReaderIT.scenario((pg, root, migrator, reader, resources, decision, resource) -> {
            var receipts = MessageReviewReaderIT.login(pg, root, "safeai_message_receipt_reader_lab");
            var writer = MessageReviewReaderIT.login(pg, root, ROLE);
            MessageWorkerJdbcChecks.install(migrator, true);
            // Start every cluster before issuing short-lived evidence.
            try (var identity = MessageIdentitySourceIT.start();
                 var issuer = MessageIssuerSourceChecks.start();
                 var db = MessageWitnessRecoveryIT.start();
                 var pending = MessageAuthorityLedgerIT.unseeded()) {
                var attested = MessageWorkerJdbcChecks.attested(directory, identity, issuer, reader,
                        resources, decision, resource);
                var f = attested.issued().fixture();
                var e = f.envelope;
                var p = f.proofs.get(3);
                var plan = new PermitPlan(p.keyId(), p.nonce(), p.issuedAt(), p.expiresAt());
                var frame = digest(permitFrame(e, plan, f.proofs.subList(0, 3)));
                var commitment = permitCommitment(e, f.proofs);
                issuer.finish(e, frame, commitment);
                MessageWorkerJdbcChecks.admit(migrator, e, f.proofs);
                // Only the orchestrator can access the journal tables for measurement.
                Measurement measure = () -> {
                    synchronized (migrator) {
                        return new Heads(MessageWorkerJdbcChecks.measureBackend(migrator), issuer.measure());
                    }
                };
                f.head = new Head(1, f.initial.pin(), measure.read());
                var approvals = new MessageAuthorityPolicyTest.Fixture(f);
                var policy = approvals.policy;
                var history = new MessageWitnessHistory(db.reader(), policy, f.snapshot, f.clock);
                db.seed(history);
                var external = pending.bind(f.head);
                external.initialize();
                var witness = new MessageAuthorityWitness(history, external.observer()::matches, measure,
                        approvals::sign, f.clock);
                try (var tls = new MessageWitnessTlsChecks(peers, policy, witness)) {
                    var execution = new Execution(Login.of(writer), Login.of(readers.get().reviews()),
                            Login.of(readers.get().resources()), Login.of(identity.reader), Login.of(issuer.accounts().source()),
                            Login.of(issuer.accounts().journal()), attested.pair(), f.snapshot);
                    var request = new Request(f.head, policy.witness(), policy.proposer(), policy.approver(),
                            tls.peer(), Login.of(external.actor()), Login.of(receipts), e, f.proofs, execution);
                    assertEquals(LOST, fork(request, measure), "Child must halt immediately after commit");
                    assertTrue(tls.count() >= 10);
                    var actual = new MessageTrustReceiptReader(receipts).read(e.binding().operationId());
                    assertNotNull(actual);
                    assertEquals(commitment, actual.commitment());
                    assertTrue(resources.observe(resource.selector()).isEmpty());
                    var recovery = request.recovery();
                    assertNull(recovery.execution());
                    assertEquals(UNKNOWN, fork(recovery, measure), "Stale witness must block confirmation");
                    var ledger = external.ledger();
                    history.publish(db.publisher(), ledger, measure, approvals.change(approvals.genesis, measure.read()));
                    assertEquals(CONFIRMED, fork(recovery, measure));
                    history.publish(db.publisher(), ledger, measure, approvals.revoke(history.verified()));
                    assertEquals(CONFIRMED, fork(recovery, measure), "Revocation does not erase historical evidence");
                    verifyCounts(external, migrator);
                }
            }
        }, readers::set);
        System.out.println("MESSAGE WORKER JDBC FIVE DATABASES MTLS JVM RECOVERY PASS");
    }

    private static void verifyCounts(MessageAuthorityLedgerIT.Fixture external, java.sql.Connection migrator)
            throws SQLException {
        try (var c = external.root().getConnection(); var s = c.createStatement();
             var rows = s.executeQuery("""
                     SELECT (SELECT count(*) FROM message_authority.burns),
                            (SELECT count(*) FROM message_authority.used_refs),
                            (SELECT count(*) FROM message_authority.confirmations)
                     """)) {
            assertTrue(rows.next());
            assertEquals(1, rows.getLong(1));
            assertEquals(8, rows.getLong(2));
            assertEquals(1, rows.getLong(3));
        }
        try (var s = migrator.createStatement(); var rows = s.executeQuery("""
                SELECT count(*) FROM public.message_journal_r3b j JOIN public.chat_messages m
                ON m.id=j.message_id AND m.organization_id=j.tenant_id AND m.session_id=j.chat_id
                WHERE m.content='[СОДЕРЖИМОЕ УДАЛЕНО]' AND j.outcome='LOCAL_CONTENT_MASKED'
                """)) {
            assertTrue(rows.next());
            assertEquals(1, rows.getLong(1));
        }
    }
}
