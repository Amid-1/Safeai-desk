package ru.safeai.gateway.erasure;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.digest;

/** Disposable TLS identities with an explicit one-peer trust store in each direction. */
final class MessageWitnessTlsChecks implements AutoCloseable {
    private static final String PASS = "TEMP_WITNESS_PASSPHRASE";
    private static final String LOOPBACK = "127.0.0.1";
    private final SSLServerSocket listener;
    private final SSLContext client;
    private final MessageAuthorityPolicy policy;
    private final String serverPin;
    private final Thread worker;
    private int completed;
    private boolean rejectClient;

    MessageWitnessTlsChecks(Path dir, MessageAuthorityPolicy policy, MessageAuthorityWitness witness) throws Exception {
        this.policy = policy;
        Files.createDirectories(dir);
        var serverIdentity = identity(dir);
        var clientIdentity = identity(dir);
        client = clientIdentity.context(serverIdentity.certificate());
        var server = serverIdentity.context(clientIdentity.certificate());
        serverPin = digest(serverIdentity.certificate().getPublicKey().getEncoded());
        var clientPin = digest(clientIdentity.certificate().getPublicKey().getEncoded());
        listener = (SSLServerSocket) server.getServerSocketFactory()
                .createServerSocket(0, 8, InetAddress.getByName(LOOPBACK));
        listener.setEnabledProtocols(new String[]{"TLSv1.3"});
        listener.setNeedClientAuth(true);
        worker = Thread.startVirtualThread(() -> serve(clientPin, witness));
    }

    private record Identity(KeyManagerFactory keys, Certificate certificate) {
        SSLContext context(Certificate peer) throws Exception {
            var trusted = KeyStore.getInstance("PKCS12");
            trusted.load(null, null);
            trusted.setCertificateEntry("peer", peer);
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(trusted);
            var context = SSLContext.getInstance("TLSv1.3");
            context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
            return context;
        }
    }

    private static Identity identity(Path dir) throws Exception {
        String password = UUID.randomUUID().toString();
        Path file = dir.resolve(UUID.randomUUID() + ".p12");
        String tool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var builder = new ProcessBuilder(tool, "-genkeypair", "-alias", "tls", "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=localhost", "-ext", "SAN=ip:" + LOOPBACK,
                "-validity", "1", "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass:env", PASS)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put(PASS, password);
        var process = builder.start();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Cannot create ephemeral TLS identity");
            }
            var store = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(file)) {
                store.load(input, password.toCharArray());
            }
            var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password.toCharArray());
            return new Identity(keys, store.getCertificate("tls"));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(file);
        }
    }

    private void serve(String clientPin, MessageAuthorityWitness witness) {
        while (!listener.isClosed()) {
            try {
                var socket = (SSLSocket) listener.accept();
                synchronized (this) {
                    String expected = rejectClient ? serverPin : clientPin;
                    rejectClient = false;
                    MessageWitnessChannel.respond(socket, expected, witness);
                    completed++;
                }
            } catch (Exception rejected) {
                // A failed exchange closes its own socket. The next connection is independent.
            }
        }
    }

    MessageWitnessChannel channel(boolean correct) {
        var address = new InetSocketAddress(LOOPBACK, listener.getLocalPort());
        String wrong = (serverPin.startsWith("0") ? "1" : "0") + serverPin.substring(1);
        return new MessageWitnessChannel(client, address, policy, correct ? serverPin : wrong);
    }

    synchronized void rejectNextClient() {
        rejectClient = true;
    }

    synchronized int count() {
        return completed;
    }

    @Override public void close() throws IOException {
        listener.close();
        try {
            worker.join(6500);
            if (worker.isAlive()) throw new IOException("TLS fixture did not stop");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while closing TLS fixture", interrupted);
        }
    }
}
