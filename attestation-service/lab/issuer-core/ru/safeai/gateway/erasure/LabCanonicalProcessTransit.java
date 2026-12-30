package ru.safeai.gateway.erasure;

import ru.safeai.attestation.LabIssuerCoreTransit;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Disposable LAB only. Supervisor supplies a dedicated process with private pipes,
 * a one-use Transit credential and OpenBao in the worker's own loopback namespace.
 * No token, endpoint, path or executable is supplied by the issuer.
 */
final class LabCanonicalProcessTransit implements LabIssuerCoreTransit.Transport, AutoCloseable {
    private static final int LIMIT = 8192;
    private final Process worker;
    private Instant ceiling;

    synchronized void bind(Instant reservationDeadline) {
        if (ceiling != null || used.get()) throw new IllegalStateException("Reservation already bound");
        ceiling = java.util.Objects.requireNonNull(reservationDeadline);
    }
    private final AtomicBoolean used = new AtomicBoolean();

    LabCanonicalProcessTransit(Process worker) {
        this.worker = java.util.Objects.requireNonNull(worker);
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Canonical exchange denied");
    }

    private static byte[] read(InputStream stream) throws IOException {
        byte[] bytes = stream.readNBytes(LIMIT + 1);
        require(bytes.length > 0 && bytes.length <= LIMIT);
        return bytes;
    }

    // Only inspect time after strict parsing and canonical re-encoding by the shared codec.
    static Instant deadline(byte[] frame, Instant now) throws IOException {
        require(LabCanonicalSigningFrame.validChallengeBound(frame));
        try (var in = new DataInputStream(new ByteArrayInputStream(frame))) {
            for (int i = 0; i < 6; i++) in.readUTF();
            in.skipNBytes(16);
            Instant issued = Instant.ofEpochSecond(in.readLong(), in.readInt());
            Instant end = Instant.ofEpochSecond(in.readLong(), in.readInt());
            require(!now.isBefore(issued) && now.isBefore(end) && !Thread.currentThread().isInterrupted());
            return end;
        }
    }

    private static void fresh(Instant start, long tick, Instant end) throws IOException {
        long elapsed = System.nanoTime() - tick;
        Instant now = Instant.now();
        require(elapsed >= 0 && !now.isBefore(start) && now.isBefore(end)
            && start.plusNanos(elapsed).isBefore(end) && !Thread.currentThread().isInterrupted());
    }

    @Override public byte[] sign(byte[] input) throws IOException {
        require(used.compareAndSet(false, true));
        try {
            long tick = System.nanoTime();
            Instant start = Instant.now();
            require(input != null && input.length <= LIMIT && worker.isAlive());
            byte[] frame = input.clone();
            Instant expiry = deadline(frame, start);
            Instant end;
            synchronized (this) { end = ceiling; }
            require(end != null && !end.isAfter(expiry) && start.isBefore(end) && !end.isAfter(start.plusSeconds(15)));
            var exchange = new FutureTask<byte[]>(() -> {
                try (var out = worker.getOutputStream()) {
                    fresh(start, tick, end);
                    var request = new java.io.DataOutputStream(out);
                    request.writeLong(end.getEpochSecond());
                    request.writeInt(end.getNano());
                    request.write(frame);
                    request.flush();
                }
                try (var in = worker.getInputStream()) {
                    byte[] response = read(in);
                    require(worker.waitFor() == 0);
                    return response;
                }
            });
            Thread.ofVirtual().start(exchange);
            try {
                long remaining = java.time.Duration.between(start, end).toNanos() - (System.nanoTime() - tick);
                byte[] result = exchange.get(Math.min(remaining, TimeUnit.SECONDS.toNanos(8)), TimeUnit.NANOSECONDS);
                fresh(start, tick, end);
                return result;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Canonical exchange interrupted");
            } catch (TimeoutException | ExecutionException failed) {
                throw new IOException("Canonical exchange uncertain");
            } finally {
                exchange.cancel(true);
            }
        } finally {
            close();
        }
    }

    @Override public void close() {
        used.set(true);
        if (worker.isAlive()) worker.destroyForcibly();
    }

    // Never start from a request handler. After provisioning, read one frame terminated by EOF.
    public static void main(String[] args) {
        try {
            require(args.length == 0);
            var input = new DataInputStream(System.in);
            // Provisioned once by the lab supervisor before the process is handed to the issuer.
            int port = input.readUnsignedShort();
            int size = input.readUnsignedShort();
            require(port > 0 && size >= 8 && size <= 1024);
            String token = new String(input.readNBytes(size), StandardCharsets.US_ASCII);
            require(token.length() == size && token.matches("[A-Za-z0-9._-]{8,1024}"));
            long seconds = input.readLong();
            int nanos = input.readInt();
            require(nanos >= 0 && nanos < 1_000_000_000);
            Instant end = Instant.ofEpochSecond(seconds, nanos);
            byte[] frame = read(input);
            long tick = System.nanoTime();
            Instant start = Instant.now();
            require(!end.isAfter(deadline(frame, start)) && start.isBefore(end) && !end.isAfter(start.plusSeconds(15)));
            var transport = LabIssuerCoreTransit.loopback(port, token);
            fresh(start, tick, end);
            byte[] response = LabIssuerCoreTransit.signatureOnly(transport.sign(frame));
            fresh(start, tick, end);
            require(response.length > 0 && response.length <= LIMIT);
            System.out.write(response);
            System.out.flush();
            require(!System.out.checkError());
        } catch (Exception denied) {
            System.exit(1);
        }
    }
}
