package ru.safeai.gateway.erasure;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** No database or KMS here: exact adapter transaction ordering and real Ed25519 verification. */
public final class LabSigningJournalHardeningTest {
    private LabSigningJournalHardeningTest() { }

    private static void require(boolean value) {
        if (!value) throw new AssertionError("Signing journal hardening check failed");
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static ResultSet result(boolean value, String setting) {
        int[] index = {0};
        return proxy(ResultSet.class, (self, method, args) -> switch (method.getName()) {
            case "next" -> index[0]++ == 0;
            case "getBoolean" -> value;
            case "getString" -> setting;
            case "wasNull" -> false;
            case "close" -> null;
            default -> throw new AssertionError(method.getName());
        });
    }

    private static final class Mock {
        final List<String> calls = new ArrayList<>();
        boolean autocommit = true, readOnly, durable = true, confirmation = true, closeFailure;
        int isolation = Connection.TRANSACTION_READ_COMMITTED;
        int connections;
        DataSource source() {
            return proxy(DataSource.class, (self, method, args) -> {
                require(method.getName().equals("getConnection"));
                int number = ++connections;
                calls.add("open" + number);
                return proxy(Connection.class, (c, m, a) -> switch (m.getName()) {
                    case "getAutoCommit" -> autocommit;
                    case "isReadOnly" -> readOnly;
                    case "getTransactionIsolation" -> isolation;
                    case "createStatement" -> proxy(Statement.class, (st, sm, sa) -> switch (sm.getName()) {
                        case "setQueryTimeout", "close" -> null;
                        case "execute" -> { require(sa[0].equals("SET synchronous_commit = on")); calls.add("sync" + number); yield false; }
                        case "executeQuery" -> { require(sa[0].equals("SHOW synchronous_commit")); yield result(true, durable ? "on" : "off"); }
                        default -> throw new AssertionError(sm.getName());
                    });
                    case "prepareStatement" -> {
                        String sql = (String) a[0];
                        String name = sql.substring(sql.indexOf('.') + 1, sql.indexOf('('));
                        calls.add(name + number);
                        yield proxy(PreparedStatement.class, (st, sm, sa) -> switch (sm.getName()) {
                            case "setQueryTimeout", "setObject", "setString", "close" -> null;
                            case "executeQuery" -> result(!name.startsWith("confirm_") || confirmation, null);
                            default -> throw new AssertionError(sm.getName());
                        });
                    }
                    case "close" -> {
                        calls.add("close" + number);
                        if (closeFailure) throw new SQLException("Injected connection close failure", "08006");
                        yield null;
                    }
                    default -> throw new AssertionError(m.getName());
                });
            });
        }
    }

    @FunctionalInterface private interface Check { void run() throws Exception; }
    private static void denied(Check check) throws Exception {
        try { check.run(); } catch (SQLException | IllegalArgumentException | java.security.GeneralSecurityException expected) { return; }
        throw new AssertionError("Unsafe operation accepted");
    }

    public static void main(String[] args) throws Exception {
        int checks = 0;
        var a = new LabSigningOutcomeJournal.Attempt(UUID.randomUUID(), "a".repeat(64), UUID.randomUUID(), "b".repeat(64));
        var verifier = new Mock();
        var success = new Mock();
        LabSigningOutcomeJournal.jdbc(success.source(), verifier.source()).begin(a);
        require(success.calls.equals(List.of("open1", "sync1", "begin_signing1", "close1", "open2", "sync2", "confirm_signing_start2", "close2")));
        checks++;
        var tx = new Mock(); tx.autocommit = false;
        denied(() -> LabSigningOutcomeJournal.jdbc(tx.source(), verifier.source()).begin(a));
        require(tx.calls.equals(List.of("open1", "close1"))); checks++;
        var readOnly = new Mock(); readOnly.readOnly = true;
        denied(() -> LabSigningOutcomeJournal.jdbc(readOnly.source(), verifier.source()).begin(a));
        require(readOnly.calls.equals(List.of("open1", "close1"))); checks++;
        var isolation = new Mock(); isolation.isolation = Connection.TRANSACTION_REPEATABLE_READ;
        denied(() -> LabSigningOutcomeJournal.jdbc(isolation.source(), verifier.source()).begin(a));
        require(isolation.calls.equals(List.of("open1", "close1"))); checks++;
        var sync = new Mock(); sync.durable = false;
        denied(() -> LabSigningOutcomeJournal.jdbc(sync.source(), verifier.source()).begin(a));
        require(sync.calls.equals(List.of("open1", "sync1", "close1"))); checks++;
        var missing = new Mock(); missing.confirmation = false;
        denied(() -> LabSigningOutcomeJournal.jdbc(missing.source(), verifier.source()).begin(a));
        require(missing.connections == 2 && missing.calls.contains("confirm_signing_start2")); checks++;
        var lost = new Mock(); lost.closeFailure = true;
        denied(() -> LabSigningOutcomeJournal.jdbc(lost.source(), verifier.source()).begin(a));
        require(lost.connections == 1 && lost.calls.contains("begin_signing1")); checks++;
        denied(() -> LabSigningOutcomeJournal.jdbc(success.source(), verifier.source()).finish(a, LabSigningOutcomeJournal.State.VERIFIED, null));
        require(verifier.connections == 0); checks++;
        require(checks == 8);
        System.out.println("SIGNING JOURNAL HARDENING OFFLINE PASS: 8 checks; mocked JDBC boundaries; no PERMIT");

        // The real core produces a test envelope. Verify its exact proof independently,
        // reject a different request/nonce or external key, and exercise post-commit confirmation.
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var fixture = new LabPermitIssuerCoreProbe.Fixture(pair.getPublic());
        var request = new AtomicReference<ChatExecutionPermitIssuer.SigningRequest>();
        var issued = fixture.issue(req -> {
            request.set(req);
            try {
                var signer = Signature.getInstance("Ed25519");
                signer.initSign(pair.getPrivate());
                signer.update(req.bytes());
                return HexFormat.of().formatHex(signer.sign());
            } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
        }).orElseThrow();
        var binding = LabSigningOutcomeJournal.Attempt.from(issued.reservation(), request.get());
        var observation = LabSigningOutcomeJournal.verify(binding, request.get(), issued, fixture, pair.getPublic());
        var w = new Mock(); var v = new Mock();
        LabSigningOutcomeJournal.jdbc(w.source(), v.source()).finish(binding, LabSigningOutcomeJournal.State.VERIFIED, observation);
        require(w.connections == 0 && v.calls.equals(List.of("open1", "sync1", "finish_signing1", "close1", "open2", "sync2", "confirm_verified_outcome2", "close2")));
        denied(() -> LabSigningOutcomeJournal.verify(a, request.get(), issued, fixture, pair.getPublic()));
        var wrong = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        denied(() -> LabSigningOutcomeJournal.verify(binding, request.get(), issued, fixture, wrong.getPublic()));
        var stale = new Mock(); stale.confirmation = false;
        denied(() -> LabSigningOutcomeJournal.jdbc(w.source(), stale.source()).finish(binding, LabSigningOutcomeJournal.State.VERIFIED, observation));
        require(stale.connections == 2 && w.connections == 0);
        System.out.println("SIGNING JOURNAL VERIFICATION OFFLINE PASS: 4 checks; real Ed25519; post-commit confirmation; no PERMIT");
    }
}
