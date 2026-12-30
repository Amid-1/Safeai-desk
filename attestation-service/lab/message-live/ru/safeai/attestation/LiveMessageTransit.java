package ru.safeai.attestation;

import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.PermitPlan;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Proof;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope;
import ru.safeai.gateway.erasure.MessageIdentityAuthority;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Policy;
import ru.safeai.gateway.erasure.MessageIdentityAuthority.Receipt;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * One message, two separately scoped OpenBao credentials. The caller verifies the
 * browser events and the issuer must reserve all references before the final POST.
 * No signing service or arbitrary payload interface is exposed.
 */
public final class LiveMessageTransit {
    private static final HexFormat HEX = HexFormat.of();
    private static final int LIMIT = 8192;
    private final PublicKey mfaPin;
    private final String mfaToken;
    private final URI endpoint;
    private final LabMessagePermitTransit permit;
    private boolean attempted;
    private boolean permitAttempted;
    private Receipt attested;
    private Policy policy;
    private Instant deadline;
    private Instant started;
    private long tick;

    public LiveMessageTransit(int port, String mfaSpkiHex, String mfaToken, String permitSpkiHex,
                              String permitToken) throws Exception {
        require(mfaToken != null && mfaToken.matches("[a-zA-Z0-9._-]{8,1024}")
                && !mfaToken.equals(permitToken) && !mfaSpkiHex.equals(permitSpkiHex));
        this.mfaPin = pin(mfaSpkiHex);
        this.mfaToken = mfaToken;
        this.permit = new LabMessagePermitTransit(port, permitToken, pin(permitSpkiHex));
        this.endpoint = URI.create("http://127.0.0.1:" + port + "/v1/transit/sign/lab-message-mfa");
    }

    private static PublicKey pin(String hex) throws Exception {
        require(hex != null && hex.matches("302a300506032b6570032100[0-9a-f]{64}"));
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(HEX.parseHex(hex)));
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Message Transit denied");
    }

    private void checkTime() throws IOException {
        Instant now = Instant.now();
        long elapsed = System.nanoTime() - tick;
        require(elapsed >= 0 && !now.isBefore(started) && now.isBefore(deadline)
                && started.plusNanos(elapsed).isBefore(deadline) && !Thread.currentThread().isInterrupted());
    }

    public synchronized String attest(Policy current, Receipt pair, Instant issued, Instant expires) throws Exception {
        require(!attempted && !permitAttempted);
        attempted = true;
        tick = System.nanoTime();
        started = Instant.now();
        deadline = expires;
        require(StepUpOidc.ISSUER.equals(current.issuer()) && StepUpOidc.CLIENT.equals(current.audience())
                && current.attestorSpki().equals(HEX.formatHex(mfaPin.getEncoded()))
                && !pair.first().authenticatedAt().isBefore(current.validFrom())
                && pair.consumedAt().equals(issued) && !started.isBefore(issued)
                && expires.equals(issued.plusSeconds(14)) && !expires.isAfter(current.validUntil())
                && !expires.isAfter(pair.first().authenticatedAt().plusSeconds(120)));
        checkTime();
        byte[] frame = MessageIdentityAuthority.frame(current, pair, issued, expires);
        String result = request(frame);
        require(LabEd25519.verify(mfaPin, frame, result));
        checkTime();
        policy = current;
        attested = pair;
        return HEX.formatHex(Base64.getDecoder().decode(result.substring("vault:v1:".length())));
    }

    LabMessagePermitIssuer.Signer permitSigner() {
        return this::signPermit;
    }

    private synchronized String signPermit(Envelope envelope, PermitPlan plan, List<Proof> evidence) throws Exception {
        require(!permitAttempted);
        permitAttempted = true;
        var binding = envelope.binding();
        require(attested != null && binding.scope() == Scope.MESSAGE_CONTENT
                && policy.deployment().equals(binding.deploymentId())
                && attested.owner().equals(binding.ownerId()) && attested.approver().equals(binding.approverId())
                && attested.tenant().equals(binding.tenantId())
                && attested.context().equals(MessageIdentityAuthority.context(binding, envelope.permitId()))
                && attested.consumedAt().equals(envelope.issuedAt()) && deadline.equals(envelope.expiresAt())
                && plan.issuedAt().equals(envelope.issuedAt()) && plan.expiresAt().equals(deadline));
        checkTime();
        String signature = permit.sign(envelope, plan, List.copyOf(evidence));
        checkTime();
        return signature;
    }

    private String request(byte[] frame) throws Exception {
        require(frame.length <= LIMIT && java.net.CookieHandler.getDefault() == null
                && java.net.Authenticator.getDefault() == null);
        var c = (HttpURLConnection) endpoint.toURL().openConnection(Proxy.NO_PROXY);
        try {
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setRequestMethod("POST");
            c.setRequestProperty("X-Vault-Token", mfaToken);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Content-Type", "application/json");
            byte[] body = ("{\"input\":\"" + Base64.getEncoder().encodeToString(frame)
                    + "\",\"key_version\":\"1\"}").getBytes(StandardCharsets.US_ASCII);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (var stream = c.getOutputStream()) { stream.write(body); }
            require(c.getResponseCode() == 200);
            try (var input = c.getInputStream()) {
                byte[] raw = input.readNBytes(LIMIT + 1);
                require(raw.length <= LIMIT);
                if (StrictJson.object(raw).get("data") instanceof Map<?, ?> data
                        && data.get("signature") instanceof String value) return value;
                throw new IOException("Message MFA response denied");
            }
        } finally { c.disconnect(); }
    }
}
