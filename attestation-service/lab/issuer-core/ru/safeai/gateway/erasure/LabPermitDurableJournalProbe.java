package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabIssuerCoreTransit;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Journal;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Reservation;
import ru.safeai.gateway.erasure.LabPermitIssuerCoreProbe.Fixture;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Base64;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Instant;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/** Test-only durable reservation acceptance. Only status markers leave the JVM. */
public final class LabPermitDurableJournalProbe {
    private LabPermitDurableJournalProbe() { }

    private static void require(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }

    private record Outcome(boolean verified, int reserves, int commits, int signs, String state) { }

    private static Outcome attempt(PublicKey key, Journal journal, UUID event, String mode,
                                   LabIssuerCoreTransit.Transport transport, CountDownLatch barrier,
                                   AtomicReference<Reservation> committed) throws Exception {
        // Unlike the fixed-clock offline fixture, PostgreSQL validates the actual deadline.
        Instant started = Instant.now();
        var f = new Fixture(key, started);
        f.clock.tickStart = System.nanoTime();
        f.clock.now = Instant.now();
        f.candidate = f.prepare();
        f.ownerEvent = event;
        require(!f.keys.containsKey(ChatExecutionPermitVerifier.Purpose.PERMIT), "No local PERMIT key");
        int[] counts = new int[2];
        String[] state = {"none"};
        f.reserve = reservation -> {
            counts[0]++;
            require(reservation.references().size() == 11 && reservation.references().contains(event),
                "All eleven references including shared event");
            if (barrier != null) {
                barrier.countDown();
                try {
                    if (!barrier.await(4, TimeUnit.SECONDS)) throw new SQLException("Reservation barrier timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Reservation barrier interrupted", interrupted);
                }
            }
            try {
                if (!journal.reserve(reservation)) return false;
                counts[1]++;
                if (committed != null) require(committed.compareAndSet(null, reservation), "Multiple successful reservations");
                if (mode.equals("crash")) {
                    printFingerprint(reservation);
                    System.out.flush();
                    Runtime.getRuntime().halt(74);
                }
                if (mode.equals("ambiguous")) throw new SQLException("Injected loss of commit acknowledgement", "08006");
                return true;
            } catch (SQLException failure) {
                state[0] = failure.getSQLState();
                throw failure;
            }
        };
        var adapter = new LabIssuerCoreTransit(key, bytes -> {
            byte[] result = transport.sign(bytes);
            if (mode.equals("lost")) throw new IOException("Injected loss of successful KMS response");
            return result;
        });
        var result = f.issue(req -> adapter.sign(req.bytes()));
        require(result.isEmpty() || LabPermitIssuerCoreProbe.verified(f, result.orElseThrow()), "Invalid envelope");
        return new Outcome(result.isPresent(), counts[0], counts[1], f.signs.get(), state[0]);
    }

    private static void printFingerprint(Reservation reservation) {
        try {
            String content = reservation.permitId() + "\n" + reservation.digest() + "\n"
                + String.join("\n", reservation.references().stream().map(UUID::toString).sorted().toList());
            String digest = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(StandardCharsets.US_ASCII)));
            System.out.println("DURABLE RESERVATION SHA256: " + digest);
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException("Reservation fingerprint unavailable", failure);
        }
    }

    private static void run(String mode, PublicKey key, int baoPort, int dbPort, UUID event,
                            String password, String[] tokens) throws Exception {
        // The existing reviewed adapter invokes the actual V3 SECURITY DEFINER function.
        var journal = new ChatExecutionPermitJournalLab(new DisposableSource(dbPort, password));
        var committed = new AtomicReference<Reservation>();
        if (mode.equals("race")) {
            require(tokens.length == 2, "Two independent scoped tokens required");
            var barrier = new CountDownLatch(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var a = pool.submit(() -> attempt(key, journal, event, "success",
                    LabIssuerCoreTransit.loopback(baoPort, tokens[0]), barrier, committed));
                var b = pool.submit(() -> attempt(key, journal, event, "success",
                    LabIssuerCoreTransit.loopback(baoPort, tokens[1]), barrier, committed));
                Outcome x = a.get(18, TimeUnit.SECONDS);
                Outcome y = b.get(18, TimeUnit.SECONDS);
                require(x.equals(new Outcome(true, 1, 1, 1, "none"))
                    && y.equals(new Outcome(false, 1, 0, 0, "23505"))
                    || y.equals(new Outcome(true, 1, 1, 1, "none"))
                    && x.equals(new Outcome(false, 1, 0, 0, "23505")), "Expected one durable winner and one SQL duplicate");
                printFingerprint(java.util.Objects.requireNonNull(committed.get()));
                System.out.println("DURABLE ISSUER JVM RACE: one winner; one SQLSTATE 23505; one KMS call");
            }
            return;
        }
        require(tokens.length == 1, "One scoped token required");
        Outcome actual = attempt(key, journal, event, mode, LabIssuerCoreTransit.loopback(baoPort, tokens[0]), null, committed);
        Outcome expected = switch (mode) {
            case "success" -> new Outcome(true, 1, 1, 1, "none");
            case "replay" -> new Outcome(false, 1, 0, 0, "23505");
            case "lost" -> new Outcome(false, 1, 1, 1, "none");
            case "ambiguous" -> new Outcome(false, 1, 1, 0, "08006");
            default -> throw new AssertionError("Crash must halt before signing");
        };
        require(actual.equals(expected), "Unexpected durable scenario outcome: " + actual);
        if (actual.commits() == 1) printFingerprint(java.util.Objects.requireNonNull(committed.get()));
        else require(committed.get() == null, "Unexpected committed reservation");
        System.out.println("DURABLE ISSUER JVM PASS: " + mode);
    }

    /** New harness checks with simulated journal and genuine Ed25519; not PostgreSQL acceptance. */
    private static void offline() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ids = new HashSet<UUID>();
        var calls = new AtomicInteger();
        Journal journal = reservation -> {
            synchronized (ids) {
                if (reservation.references().stream().anyMatch(ids::contains))
                    throw new SQLException("Duplicate", "23505");
                ids.addAll(reservation.references());
                return true;
            }
        };
        LabIssuerCoreTransit.Transport transport = bytes -> {
            calls.incrementAndGet();
            var signature = Signature.getInstance("Ed25519");
            signature.initSign(pair.getPrivate());
            signature.update(bytes);
            return ("{\"data\":{\"signature\":\"vault:v1:"
                + Base64.getEncoder().encodeToString(signature.sign()) + "\"}}").getBytes(StandardCharsets.US_ASCII);
        };
        UUID event = UUID.randomUUID();
        require(attempt(pair.getPublic(), journal, event, "success", transport, null, null)
            .equals(new Outcome(true, 1, 1, 1, "none")), "Offline success");
        require(attempt(pair.getPublic(), journal, event, "replay", transport, null, null)
            .equals(new Outcome(false, 1, 0, 0, "23505")) && calls.get() == 1, "Offline replay");
        UUID lost = UUID.randomUUID();
        require(attempt(pair.getPublic(), journal, lost, "lost", transport, null, null)
            .equals(new Outcome(false, 1, 1, 1, "none")) && calls.get() == 2, "Offline lost response");
        require(attempt(pair.getPublic(), journal, lost, "replay", transport, null, null)
            .equals(new Outcome(false, 1, 0, 0, "23505")) && calls.get() == 2, "Offline lost response replay");
        UUID ambiguous = UUID.randomUUID();
        require(attempt(pair.getPublic(), journal, ambiguous, "ambiguous", transport, null, null)
            .equals(new Outcome(false, 1, 1, 0, "08006")), "Offline ambiguous acknowledgement");
        require(attempt(pair.getPublic(), journal, ambiguous, "replay", transport, null, null)
            .equals(new Outcome(false, 1, 0, 0, "23505")) && calls.get() == 2, "Offline ambiguous replay");
        UUID race = UUID.randomUUID();
        var barrier = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> attempt(pair.getPublic(), journal, race, "success", transport, barrier, null));
            var b = pool.submit(() -> attempt(pair.getPublic(), journal, race, "success", transport, barrier, null));
            var outcomes = java.util.List.of(a.get(18, TimeUnit.SECONDS), b.get(18, TimeUnit.SECONDS));
            require(outcomes.contains(new Outcome(true, 1, 1, 1, "none"))
                && outcomes.contains(new Outcome(false, 1, 0, 0, "23505")) && calls.get() == 3 && ids.size() == 44,
                "Offline concurrent complete reservation");
        }
        System.out.println("DURABLE ISSUER OFFLINE PASS: 7 checks; simulated journal; no released PERMIT");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("offline")) { offline(); return; }
        require(args.length == 5 && java.util.Set.of("success", "replay", "lost", "ambiguous", "crash", "race")
            .contains(args[0]), "Only disposable modes allowed");
        byte[] raw = System.in.readNBytes(2200);
        require(raw.length < 2200, "Credential input limit");
        String[] lines = new String(raw, StandardCharsets.US_ASCII).split("\n", -1);
        require(lines.length == (args[0].equals("race") ? 3 : 2), "Invalid credential count");
        run(args[0], LabIssuerCoreTransit.pinnedKey(args[2]), Integer.parseInt(args[1]), Integer.parseInt(args[3]),
            UUID.fromString(args[4]), lines[0], java.util.Arrays.copyOfRange(lines, 1, lines.length));
    }

    /** Strict loopback-only JDBC, dedicated reserver login, no ambient production credentials. */
    private static final class DisposableSource implements DataSource {
        private final String url;
        private final Properties properties = new Properties();
        DisposableSource(int port, String password) {
            if (port < 1 || port > 65535 || !password.matches("[A-Za-z0-9_-]{43}"))
                throw new IllegalArgumentException("Invalid disposable JDBC credentials");
            url = "jdbc:postgresql://127.0.0.1:" + port + "/safeai_attestation_lab";
            properties.setProperty("user", "safeai_permit_reserver");
            properties.setProperty("password", password);
            properties.setProperty("sslmode", "disable");
            properties.setProperty("gssEncMode", "disable");
            properties.setProperty("connectTimeout", "3");
            properties.setProperty("socketTimeout", "6");
            properties.setProperty("ApplicationName", "safeai-durable-permit-lab");
        }
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, properties); }
        @Override public Connection getConnection(String user, String password) throws SQLException { throw unsupported(); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter writer) throws SQLException { throw unsupported(); }
        @Override public void setLoginTimeout(int seconds) throws SQLException { throw unsupported(); }
        @Override public int getLoginTimeout() { return 3; }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw unsupported(); }
        @Override public <T> T unwrap(Class<T> type) throws SQLException { throw unsupported(); }
        @Override public boolean isWrapperFor(Class<?> type) { return false; }
        private static SQLFeatureNotSupportedException unsupported() { return new SQLFeatureNotSupportedException(); }
    }
}
