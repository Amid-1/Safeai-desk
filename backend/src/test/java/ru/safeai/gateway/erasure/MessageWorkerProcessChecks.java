package ru.safeai.gateway.erasure;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;

/**
 * Disposable JVM crash harness. Only the test controls both ends of this private pipe.
 * No signing key, admin login, issuer writer or grant publisher in the child.
 */
final class MessageWorkerProcessChecks {
    static final String DB = "safeai_message_source_disposable";
    static final String ROLE = "safeai_message_worker";
    static final String STEP = "8bca74f3c774157ee6dbafde05481cca15a730ddfec5f51f733c9bbd359c931f";
    static final int LOST = 73;
    static final int UNKNOWN = 74;
    static final int CONFIRMED = 75;
    private static final int MEASURE = 49;
    private static final int MAX_BYTES = 65536;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    record Login(String url, String name, String password) {
        static Login of(DataSource source) {
            var ds = (DriverManagerDataSource) source;
            return new Login(Objects.requireNonNull(ds.getUrl()), Objects.requireNonNull(ds.getUsername()),
                    Objects.requireNonNull(ds.getPassword()));
        }

        DataSource connect(String role, String db) throws SQLException {
            // PostgreSQLContainer adds this one parameter when it configures the fixture.
            String suffix = "?loggerLevel=OFF";
            String base = url.endsWith(suffix) ? url.substring(0, url.length() - suffix.length()) : url;
            if (!role.equals(name) || !base.matches("jdbc:postgresql://(localhost|127[.]0[.]0[.]1):[0-9]{1,5}/" + db)) {
                throw new SQLException("Unexpected disposable endpoint");
            }
            return new DriverManagerDataSource(base + "?connectTimeout=2&socketTimeout=5", name, password);
        }

        @Override public String toString() { return "Login[private]"; }
    }

    record Execution(Login writer, Login review, Login resource, Login identity, Login source, Login journal,
                     MessageIdentityAuthority.SignedPair pair, Snapshot snapshot) { }

    record Request(Head genesis, String witness, String proposer, String approver, MessageWitnessTlsChecks.Peer tls,
                   Login ledger, Login receipts, Envelope envelope, List<Proof> proofs, Execution execution) {
        Request recovery() {
            return new Request(genesis, witness, proposer, approver, tls, ledger, receipts, envelope, proofs, null);
        }

        @Override public String toString() { return "Request[private]"; }
    }

    static int fork(Request request, Measurement observer) throws Exception {
        byte[] bytes = JSON.writeValueAsBytes(request);
        if (bytes.length > MAX_BYTES) throw new IOException("Oversized worker request");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        if (classpath.endsWith(":")) classpath = classpath.substring(0, classpath.length() - 1);
        for (String part : classpath.split(":", -1)) {
            if (!Path.of(part).isAbsolute()) throw new IOException("Invalid test classpath");
        }
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var builder = new ProcessBuilder(java, "-XX:-UsePerfData", "-Dfile.encoding=UTF-8", "-cp", classpath,
                MessageWorkerProcessChecks.class.getName()).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().clear();
        var child = builder.start();
        Thread timeout = Thread.startVirtualThread(() -> {
            try {
                if (!child.waitFor(25, TimeUnit.SECONDS)) child.destroyForcibly();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        try (var out = new DataOutputStream(child.getOutputStream()); var in = child.getInputStream()) {
            out.writeInt(bytes.length);
            out.write(bytes);
            out.flush();
            int reads = 0;
            for (int command; (command = in.read()) != -1;) {
                if (command != MEASURE || ++reads > 12) throw new IOException("Unexpected observation request");
                Heads heads = observer.read();
                out.writeUTF(heads.backend());
                out.writeUTF(heads.issuer());
                out.flush();
            }
            if (!child.waitFor(2, TimeUnit.SECONDS)) throw new IOException("Missing child exit");
            return child.exitValue();
        } finally {
            timeout.interrupt();
            if (child.isAlive()) child.destroyForcibly();
            if (!child.waitFor(5, TimeUnit.SECONDS)) throw new IOException("Child did not stop");
        }
    }

    public static void main(String[] args) {
        try {
            var in = new DataInputStream(System.in);
            int length = in.readInt();
            if (args.length != 0 || length < 1 || length > MAX_BYTES) throw new IOException();
            byte[] data = new byte[length];
            in.readFully(data);
            Request request = JSON.readValue(data, Request.class);
            var outcome = run(request, () -> {
                System.out.write(MEASURE);
                System.out.flush();
                return new Heads(in.readUTF(), in.readUTF());
            });
            System.exit(switch (outcome) {
                case UNKNOWN -> UNKNOWN;
                case LOCAL_CONTENT_MASKED -> CONFIRMED;
                case DENIED -> 76;
            });
        } catch (Exception failure) {
            // Fixed exit code only. Never print the bootstrap frame or exception.
            System.exit(77);
        }
    }

    private static MessageExecutionWorker.Outcome run(Request r, Measurement measurement) throws Exception {
        Clock clock = Clock.systemUTC();
        var policy = new MessageAuthorityPolicy(r.genesis, r.witness, r.proposer, r.approver);
        var channel = r.tls.connect(policy);
        var ledger = new MessageAuthorityLedger(r.ledger.connect("safeai_message_authority_ledger",
                "safeai_message_authority"), r.genesis);
        var receipts = new MessageTrustReceiptReader(r.receipts.connect("safeai_message_receipt_reader_lab", DB));
        var pin = r.genesis.pin();
        var trust = new MessageTrustGuard(pin.deploymentId(), pin.rootPublicKeyHex(), r.witness, channel, channel,
                measurement, receipts, ledger, clock);
        var execute = r.execution;
        if (execute == null) return MessageWorkerJob.reconcile(trust, r.envelope, r.proofs).run();

        var review = new MessageReviewReader(execute.review.connect("safeai_message_review_reader_lab", DB), clock);
        var resource = new MessageExecutionResourceReader(
                execute.resource.connect("safeai_message_resource_reader_lab", DB), clock);
        var identity = new MessageIdentityAuthority(execute.pair, execute.pair::policy,
                execute.identity.connect("safeai_message_mfa_reader_lab", "safeai_attestation_lab"), clock);
        var source = execute.source.connect("safeai_message_source_reader", "safeai_message_permit_lab");
        var journal = execute.journal.connect("safeai_message_journal_reader", "safeai_message_permit_lab");
        var jdbc = new MessageWorkerTransaction(execute.writer.connect(ROLE, DB), DB, STEP);
        MessageExecutionWorker.Issuance issuance = (e, frame, commitment) -> {
            var hash = observationCommitment(e.permitId(), e.binding(), execute.snapshot, pin, e.expiresAt());
            return MessageIssuerSourceChecks.current(source, journal, e, hash, frame, commitment);
        };
        var worker = new MessageExecutionWorker(pin.deploymentId(), clock, trust, identity, issuance,
                review::observe, resource::observe, (e, proofs) -> new CrashAfterCommit(jdbc.open(e, proofs)));
        return MessageWorkerJob.execute(worker, r.envelope, r.proofs).run();
    }

    private record CrashAfterCommit(MessageExecutionWorker.Transaction tx)
            implements MessageExecutionWorker.Transaction {
        @Override public boolean lock() throws Exception { return tx.lock(); }
        @Override public boolean apply() throws Exception { return tx.apply(); }
        @Override public void commit() throws Exception {
            tx.commit();
            // The database committed. Kill only this disposable JVM before reporting an outcome.
            Runtime.getRuntime().halt(LOST);
        }
        @Override public void close() throws SQLException { tx.close(); }
    }
}
