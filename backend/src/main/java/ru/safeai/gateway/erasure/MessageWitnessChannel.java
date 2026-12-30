package ru.safeai.gateway.erasure;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

import static ru.safeai.gateway.erasure.MessageAuthorityWitness.Evidence;
import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;
import static ru.safeai.gateway.erasure.MessageTrustGuard.*;
import static ru.safeai.gateway.erasure.MessageWitnessCodec.*;

/**
 * Read-only single-exchange mTLS protocol. Both peers need a separately provisioned
 * trust store and a pin for the peer leaf SPKI. No plaintext fallback, redirects or retry.
 * No listener is started by this class. Only MessageTrustGuard can decide freshness.
 */
public final class MessageWitnessChannel implements Witness, Snapshots {
    private static final int MAGIC = 0x4d575431; // MWT1
    private static final HexFormat HEX = HexFormat.of();
    private final SSLContext tls;
    private final InetSocketAddress endpoint;
    private final MessageAuthorityPolicy policy;
    private final String peer;
    private final SecureRandom rng = new SecureRandom();

    public MessageWitnessChannel(SSLContext tls, InetSocketAddress endpoint, MessageAuthorityPolicy policy,
                                 String serverSpkiSha256) {
        this.tls = Objects.requireNonNull(tls);
        this.endpoint = Objects.requireNonNull(endpoint);
        this.policy = Objects.requireNonNull(policy);
        if (endpoint.isUnresolved() || endpoint.getPort() == 0 || !serverSpkiSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid witness endpoint");
        }
        peer = serverSpkiSha256;
    }

    private static void check(boolean valid) throws IOException {
        if (!valid) throw new IOException("Invalid witness exchange");
    }

    private static void authenticate(SSLSocket socket, boolean client, String pin) throws Exception {
        socket.setSoTimeout(3500);
        socket.setUseClientMode(client);
        socket.setEnabledProtocols(new String[]{"TLSv1.3"});
        if (client) {
            var params = socket.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(params);
        } else {
            socket.setNeedClientAuth(true);
        }
        socket.startHandshake();
        byte[] key = socket.getSession().getPeerCertificates()[0].getPublicKey().getEncoded();
        check(digest(key).equals(pin));
    }

    // SO_TIMEOUT limits individual reads. The absolute deadline also covers trickled bytes and writes.
    private static Thread deadline(SSLSocket socket) {
        return Thread.startVirtualThread(() -> {
            try {
                Thread.sleep(4900);
                socket.close();
            } catch (InterruptedException done) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // Transport is already being discarded.
            }
        });
    }

    private static byte[] encode(Evidence evidence) throws IOException {
        var reply = evidence.reply();
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            writeHead(out, reply.head());
            out.write(HEX.parseHex(reply.challenge()));
            time(out, reply.issuedAt());
            time(out, reply.expiresAt());
            out.write(HEX.parseHex(reply.signature()));
            writeSnapshot(out, evidence.snapshot());
        }
        return buffer.toByteArray();
    }

    /** Takes ownership of a fresh socket accepted by an independently configured TLS server. */
    public static void respond(SSLSocket connection, String clientSpkiSha256, MessageAuthorityWitness source)
            throws Exception {
        try (connection) {
            Thread timeout = deadline(connection);
            try {
                authenticate(connection, false, clientSpkiSha256);
                var input = new DataInputStream(connection.getInputStream());
                check(input.readInt() == MAGIC);
                UUID deployment = new UUID(input.readLong(), input.readLong());
                byte[] response = encode(source.attest(deployment, hex(input, 32)));
                check(response.length <= LIMIT);
                var output = new DataOutputStream(connection.getOutputStream());
                output.writeInt(MAGIC);
                output.writeInt(response.length);
                output.write(response);
                output.flush();
            } finally { timeout.interrupt(); }
        }
    }

    private Evidence query(UUID deployment, String challenge) throws Exception {
        check(policy.genesis().pin().deploymentId().equals(deployment) && challenge.matches("[0-9a-f]{64}"));
        try (Socket tcp = new Socket()) {
            tcp.connect(endpoint, 1000);
            try (var socket = (SSLSocket) tls.getSocketFactory().createSocket(tcp, endpoint.getHostString(),
                    endpoint.getPort(), true)) {
                Thread timeout = deadline(socket);
                try {
                    authenticate(socket, true, peer);
                    var output = new DataOutputStream(socket.getOutputStream());
                    output.writeInt(MAGIC);
                    output.writeLong(deployment.getMostSignificantBits());
                    output.writeLong(deployment.getLeastSignificantBits());
                    output.write(HEX.parseHex(challenge));
                    output.flush();
                    var input = new DataInputStream(socket.getInputStream());
                    check(input.readInt() == MAGIC);
                    int length = input.readInt();
                    check(length > 0 && length <= LIMIT);
                    byte[] data = new byte[length];
                    input.readFully(data);
                    return decode(data, challenge);
                } finally { timeout.interrupt(); }
            }
        }
    }

    private Evidence decode(byte[] data, String challenge) throws Exception {
        var in = new DataInputStream(new ByteArrayInputStream(data));
        var reply = new Reply(readHead(in), hex(in, 32), time(in), time(in), hex(in, 64));
        check(reply.challenge().equals(challenge) && reply.head().succeeds(policy.genesis())
                && verifySignature(policy.witness(), reply.frame(), reply.signature()));
        var snapshot = readSnapshot(in);
        authenticatedKeys(snapshot, reply.head().pin());
        var evidence = new Evidence(reply, snapshot);
        check(java.util.Arrays.equals(data, encode(evidence)));
        return evidence;
    }

    @Override public Reply read(UUID deployment, String challenge) throws Exception {
        return query(deployment, challenge).reply();
    }

    @Override public Snapshot read() throws Exception {
        byte[] nonce = new byte[32];
        rng.nextBytes(nonce);
        return query(policy.genesis().pin().deploymentId(), HEX.formatHex(nonce)).snapshot();
    }
}
