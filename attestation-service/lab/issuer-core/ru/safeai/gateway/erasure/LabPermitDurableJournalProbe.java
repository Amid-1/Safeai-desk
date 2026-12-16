package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabIssuerCoreTransit;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Journal;
import ru.safeai.gateway.erasure.ChatExecutionPermitIssuer.Reservation;
import ru.safeai.gateway.erasure.LabPermitIssuerCoreProbe.Fixture;
import ru.safeai.gateway.erasure.LabSigningOutcomeJournal.Attempt;
import ru.safeai.gateway.erasure.LabSigningOutcomeJournal.Sink;
import ru.safeai.gateway.erasure.LabSigningOutcomeJournal.State;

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
        return attempt(key, journal, event, mode, transport, barrier, committed, null);
    }

    private static Outcome attempt(PublicKey key, Journal journal, UUID event, String mode,
                                   LabIssuerCoreTransit.Transport transport, CountDownLatch barrier,
                                   AtomicReference<Reservation> committed, Sink outcomes) throws Exception {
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
        var ownReservation = new AtomicReference<Reservation>();
        var begun = new AtomicReference<Attempt>();
        var exactRequest = new AtomicReference<ChatExecutionPermitIssuer.SigningRequest>();
        var returnedSignature = new AtomicReference<String>();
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
                ownReservation.set(reservation);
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
        var result = f.issue(req -> {
            if (outcomes != null) {
                var attempt = Attempt.from(java.util.Objects.requireNonNull(ownReservation.get()), req);
                try {
                    outcomes.begin(attempt);
                    if (mode.equals("begin-ambiguous"))
                        throw new SQLException("Injected loss of start acknowledgement", "08006");
                    require(begun.compareAndSet(null, attempt), "Repeated signing start");
                    exactRequest.set(req);
                } catch (SQLException failure) {
                    state[0] = failure.getSQLState();
                    throw new IllegalStateException("Signing start not acknowledged");
                }
                if (mode.equals("crash-start")) halt(ownReservation.get(), 75);
                Instant now = f.clock.instant();
                if (now.isBefore(req.issuedAt()) || !now.isBefore(ownReservation.get().deadline())
                    || !Instant.now().isBefore(ownReservation.get().deadline()))
                    throw new IllegalStateException("Signing start no longer fresh");
            }
            String signature = adapter.sign(req.bytes());
            returnedSignature.set(signature);
            if (mode.equals("crash-signed")) halt(ownReservation.get(), 76);
            if (mode.equals("denied")) f.changed = true;
            return signature;
        });
        require(result.isEmpty() || LabPermitIssuerCoreProbe.verified(f, result.orElseThrow()), "Invalid envelope");
        boolean verified = result.isPresent();
        if (outcomes != null && begun.get() != null) {
            State terminal = verified ? State.VERIFIED : returnedSignature.get() == null ? State.UNKNOWN : State.DENIED;
            // The verification step recomputes the digest from the actual proof and checks
            // the complete envelope and pinned external public key again, not a caller digest.
            try {
                var observation = verified ? LabSigningOutcomeJournal.verify(begun.get(), exactRequest.get(),
                    result.orElseThrow(), f, key) : null;
                outcomes.finish(begun.get(), terminal, observation);
                if (verified && (f.clock.instant().isBefore(result.orElseThrow().checkedAt())
                    || !f.clock.instant().isBefore(ownReservation.get().deadline())
                    || !Instant.now().isBefore(ownReservation.get().deadline()))) verified = false;
                if (mode.equals("finish-ambiguous"))
                    throw new SQLException("Injected loss of terminal acknowledgement", "08006");
            } catch (java.security.GeneralSecurityException failure) {
                verified = false;
                state[0] = "VERIFY_DENIED";
            } catch (SQLException failure) {
                state[0] = failure.getSQLState();
                verified = false;
                // No retry or candidate release. A missing terminal marker blocks live acceptance.
            }
        }
        return new Outcome(verified, counts[0], counts[1], f.signs.get(), state[0]);
    }

    private static void halt(Reservation reservation, int status) {
        printFingerprint(reservation);
        System.out.flush();
        Runtime.getRuntime().halt(status);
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
                            String password, String writerPassword, String verifierPassword, String[] tokens) throws Exception {
        // The existing reviewed adapter invokes the actual V3 SECURITY DEFINER function.
        var journal = new ChatExecutionPermitJournalLab(new DisposableSource(dbPort, password, "safeai_permit_reserver"));
        var outcomes = LabSigningOutcomeJournal.jdbc(new DisposableSource(dbPort, writerPassword, "safeai_permit_outcome_writer"),
            new DisposableSource(dbPort, verifierPassword, "safeai_permit_outcome_verifier"));
        var committed = new AtomicReference<Reservation>();
        if (mode.equals("race")) {
            require(tokens.length == 2, "Two independent scoped tokens required");
            var barrier = new CountDownLatch(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var a = pool.submit(() -> attempt(key, journal, event, "success",
                    LabIssuerCoreTransit.loopback(baoPort, tokens[0]), barrier, committed, outcomes));
                var b = pool.submit(() -> attempt(key, journal, event, "success",
                    LabIssuerCoreTransit.loopback(baoPort, tokens[1]), barrier, committed, outcomes));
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
        Outcome actual = attempt(key, journal, event, mode, LabIssuerCoreTransit.loopback(baoPort, tokens[0]), null, committed, outcomes);
        Outcome expected = switch (mode) {
            case "success" -> new Outcome(true, 1, 1, 1, "none");
            case "replay" -> new Outcome(false, 1, 0, 0, "23505");
            case "lost", "denied" -> new Outcome(false, 1, 1, 1, "none");
            case "begin-ambiguous", "finish-ambiguous" -> new Outcome(false, 1, 1, 1, "08006");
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

    private static void outcomeOffline() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var refs = new HashSet<UUID>();
        var calls = new AtomicInteger();
        var starts = new java.util.HashMap<UUID, Attempt>();
        var finals = new java.util.HashMap<UUID, State>();
        Journal reserve = r -> {
            if (r.references().stream().anyMatch(refs::contains)) throw new SQLException("duplicate", "23505");
            refs.addAll(r.references());
            return true;
        };
        Sink sink = new Sink() {
            @Override public void begin(Attempt a) {
                require(refs.contains(a.permit()) && refs.contains(a.nonce()), "Start must follow reservation");
                require(starts.putIfAbsent(a.permit(), a) == null, "Duplicate start");
            }
            @Override public void finish(Attempt a, State state, LabSigningOutcomeJournal.VerifiedObservation observation) {
                String digest = observation == null ? null : observation.digestFor(a);
                require(a.equals(starts.get(a.permit())), "Terminal must match start");
                require((state == State.VERIFIED) == (digest != null && digest.matches("[0-9a-f]{64}")), "Terminal digest");
                require(finals.putIfAbsent(a.permit(), state) == null, "Duplicate terminal");
            }
        };
        LabIssuerCoreTransit.Transport transport = bytes -> {
            calls.incrementAndGet();
            String hash = LabSigningOutcomeJournal.digest(bytes);
            require(starts.values().stream().anyMatch(a -> a.request().equals(hash) && !finals.containsKey(a.permit())),
                "Durable start before KMS and exact request binding");
            var signature = Signature.getInstance("Ed25519");
            signature.initSign(pair.getPrivate());
            signature.update(bytes);
            return ("{\"data\":{\"signature\":\"vault:v1:"
                + Base64.getEncoder().encodeToString(signature.sign()) + "\"}}").getBytes(StandardCharsets.US_ASCII);
        };
        int checks = 0;
        for (String mode : java.util.List.of("success", "lost", "denied", "begin-ambiguous", "finish-ambiguous")) {
            UUID event = UUID.randomUUID();
            var committed = new AtomicReference<Reservation>();
            int previous = calls.get();
            Outcome actual = attempt(pair.getPublic(), reserve, event, mode, transport, null, committed, sink);
            UUID id = committed.get().permitId();
            State expected = switch (mode) {
                case "success", "finish-ambiguous" -> State.VERIFIED;
                case "lost" -> State.UNKNOWN;
                case "denied" -> State.DENIED;
                default -> null;
            };
            require(starts.containsKey(id) && finals.get(id) == expected && actual.verified() == mode.equals("success")
                && calls.get() == previous + (mode.equals("begin-ambiguous") ? 0 : 1), "Wrong lifecycle outcome: " + mode);
            checks++;
            require(attempt(pair.getPublic(), reserve, event, "replay", transport, null, null, sink)
                .equals(new Outcome(false, 1, 0, 0, "23505")) && calls.get() == previous + (mode.equals("begin-ambiguous") ? 0 : 1),
                "Fresh attempt must be denied before start");
            checks++;
        }
        require(checks == 10 && starts.size() == 5 && finals.size() == 4 && calls.get() == 4, "Offline totals");
        System.out.println("SIGNING OUTCOME OFFLINE PASS: 10 checks; simulated journal; no released PERMIT");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("offline")) { offline(); return; }
        if (args.length == 1 && args[0].equals("outcome-offline")) { outcomeOffline(); return; }
        require(args.length == 5 && java.util.Set.of("success", "replay", "lost", "ambiguous", "crash", "race", "crash-start", "crash-signed", "denied", "begin-ambiguous", "finish-ambiguous")
            .contains(args[0]), "Only disposable modes allowed");
        byte[] raw = System.in.readNBytes(2300);
        require(raw.length < 2300, "Credential input limit");
        String[] lines = new String(raw, StandardCharsets.US_ASCII).split("\n", -1);
        require(lines.length == (args[0].equals("race") ? 5 : 4), "Invalid credential count");
        run(args[0], LabIssuerCoreTransit.pinnedKey(args[2]), Integer.parseInt(args[1]), Integer.parseInt(args[3]),
            UUID.fromString(args[4]), lines[0], lines[1], lines[2], java.util.Arrays.copyOfRange(lines, 3, lines.length));
    }

    /** Strict loopback-only JDBC, dedicated reserver login, no ambient production credentials. */
    private static final class DisposableSource implements DataSource {
        private final String url;
        private final Properties properties = new Properties();
        DisposableSource(int port, String password, String role) {
            if (!java.util.Set.of("safeai_permit_reserver", "safeai_permit_outcome_writer", "safeai_permit_outcome_verifier").contains(role)
                || port < 1 || port > 65535 || !password.matches("[A-Za-z0-9_-]{43}"))
                throw new IllegalArgumentException("Invalid disposable JDBC credentials");
            url = "jdbc:postgresql://127.0.0.1:" + port + "/safeai_attestation_lab";
            properties.setProperty("user", role);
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
