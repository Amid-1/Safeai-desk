package ru.safeai.gateway.erasure;

import org.jspecify.annotations.NonNull;
import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Independent step-up receipt for one message. The attestation key belongs to a trusted
 * IdP verifier; it authenticates a pair of verified events, never signs a PERMIT.
 * The current realm/policy pin must be provisioned outside the request and event DB.
 * This reader is not a consumer. V2 consumption precedes signing; the worker's
 * separate durable operation/permit replay barrier is still mandatory.
 */
public final class MessageIdentityAuthority {
    private static final HexFormat HEX = HexFormat.of();
    private static final UUID NIL = new UUID(0,0);
    private static final String AMR = "mfa,pwd,webauthn";

    public record Policy(UUID deployment, String issuer, String audience, long revision,
                         String realmDigest, String oidcKeyDigest, String attestorSpki,
                         Instant validFrom, Instant validUntil) {
        public Policy {
            require(!NIL.equals(deployment) && deployment != null && text(issuer) && text(audience)
                    && revision > 0 && digest(realmDigest) && digest(oidcKeyDigest)
                    && attestorSpki.matches("302a300506032b6570032100[0-9a-f]{64}")
                    && validFrom.isBefore(validUntil) && !validUntil.isAfter(validFrom.plusSeconds(86400)));
        }
        @Override public @NonNull String toString() { return "Policy[private]"; }
    }

    /**
     * The independent verifier must refresh the effective realm, key and reviewed policy on
     * each call. Rotation, revocation, drift or unavailable pins must fail the equality check.
     */
    @FunctionalInterface public interface CurrentPolicy { Policy read() throws Exception; }

    public record Event(UUID event, UUID subject, UUID binding, String nonceDigest,
                        String tokenDigest, Instant authenticatedAt) {
        public Event {
            for (UUID id : List.of(event, subject, binding)) require(!NIL.equals(id));
            require(digest(nonceDigest) && digest(tokenDigest) && authenticatedAt.getNano() == 0);
        }
        @Override public @NonNull String toString() { return "Event[private]"; }
    }

    /** Committed V1 registry and V2 event/consumption values. No raw tokens. */
    public record Receipt(String context, UUID tenant, UUID owner, UUID approver, String issuer,
                          long registryEpoch, Event first, Event second, Instant consumedAt) {
        public Receipt {
            for (UUID id : List.of(tenant, owner, approver)) require(!NIL.equals(id));
            require(!owner.equals(approver) && digest(context) && registryEpoch > 0 && text(issuer)
                    && !first.event.equals(second.event) && !first.subject.equals(second.subject)
                    && !first.binding.equals(second.binding) && !first.nonceDigest.equals(second.nonceDigest)
                    && !first.tokenDigest.equals(second.tokenDigest)
                    && !second.authenticatedAt.isBefore(first.authenticatedAt)
                    && !consumedAt.isBefore(second.authenticatedAt));
        }
        @Override public @NonNull String toString() { return "Receipt[private]"; }
    }
    public record SignedPair(Policy policy, Receipt receipt, String methods, String signature) {
        public SignedPair {
            Objects.requireNonNull(policy);
            Objects.requireNonNull(receipt);
            require(AMR.equals(methods) && signature.matches("[0-9a-f]{128}"));
        }
        @Override public @NonNull String toString() { return "SignedPair[private]"; }
    }

    @FunctionalInterface interface Committed { Receipt read(UUID operation, String context, Instant expiresAt) throws Exception; }
    private final SignedPair signed;
    private final CurrentPolicy pins;
    private final Committed committed;
    private final Clock clock;

    public MessageIdentityAuthority(SignedPair signed, CurrentPolicy pins, DataSource reader, Clock clock) {
        this(signed, pins, readerFor(reader), clock);
    }

    MessageIdentityAuthority(SignedPair signed, CurrentPolicy pins, Committed committed, Clock clock) {
        this.signed = Objects.requireNonNull(signed);
        this.pins = Objects.requireNonNull(pins);
        this.committed = Objects.requireNonNull(committed);
        this.clock = Objects.requireNonNull(clock);
    }

    public boolean current(Binding binding, UUID permitId, Instant issuedAt, Instant expiresAt, Instant now) {
        try {
            Instant start = clock.instant();
            long tick = System.nanoTime();
            Policy policy = signed.policy;
            Receipt receipt = signed.receipt;
            String expected = context(binding, permitId);
            if (Thread.currentThread().isInterrupted() || start.isBefore(now) || now.isBefore(issuedAt)
                    || !start.isBefore(expiresAt) || expiresAt.isAfter(issuedAt.plusSeconds(300))
                    || !policy.deployment.equals(binding.deploymentId()) || !policy.issuer.equals(receipt.issuer)
                    || !expected.equals(receipt.context) || !binding.tenantId().equals(receipt.tenant)
                    || !binding.ownerId().equals(receipt.owner) || !binding.approverId().equals(receipt.approver)
                    || receipt.first.authenticatedAt.isBefore(policy.validFrom)
                    || expiresAt.isAfter(receipt.consumedAt.plusSeconds(15))
                    || expiresAt.isAfter(receipt.first.authenticatedAt.plusSeconds(120))
                    || issuedAt.isBefore(receipt.consumedAt) || expiresAt.isAfter(policy.validUntil)
                    || !active(receipt, start) || !policy.equals(pins.read())) return false;
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(
                    new X509EncodedKeySpec(HEX.parseHex(policy.attestorSpki))));
            verifier.update(frame(policy, receipt, issuedAt, expiresAt));
            if (!verifier.verify(HEX.parseHex(signed.signature))
                    || !receipt.equals(committed.read(binding.operationId(), expected, expiresAt))
                    || !policy.equals(pins.read())) return false;
            Instant end = clock.instant();
            long elapsed = System.nanoTime() - tick;
            Instant projected = start.plusNanos(elapsed);
            return elapsed >= 0 && elapsed < 5_000_000_000L && !end.isBefore(start)
                    && end.isBefore(start.plusSeconds(5)) && end.isBefore(expiresAt)
                    && projected.isBefore(expiresAt) && active(receipt,end) && active(receipt,projected)
                    && !Thread.currentThread().isInterrupted();
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean active(Receipt receipt, Instant t) {
        return t.isBefore(receipt.first.authenticatedAt.plusSeconds(120))
                && t.isBefore(receipt.consumedAt.plusSeconds(15));
    }

    /** Both V2 challenges commit to this digest before authentication. */
    public static String context(Binding b, UUID permit) throws GeneralSecurityException {
        require(!NIL.equals(permit));
        byte[] bytes = encode(out -> {
            out.writeUTF("SAFEAI_MESSAGE_STEP_UP_V1");
            for (UUID id : List.of(permit, b.deploymentId(), b.operationId(), b.requestId(), b.caseId(),
                    b.tenantId(), b.ownerId(), b.chatId(), b.messageId(), b.reviewerId(), b.approverId()))
                out.writeUTF(id.toString());
            out.writeUTF(b.scope().name());
            var v = b.versions();
            for (long value : new long[]{v.caseVersion(), v.chatVersion(), v.reviewVersion(), v.ownerTokenVersion(),
                    v.reviewerTokenVersion(), v.approverTokenVersion(), v.authVersion(), v.policyVersion(),
                    v.authorityEpoch(), v.holdsEpoch()}) out.writeLong(value);
            out.writeUTF(b.intakeDigest());
            out.writeUTF(b.manifestDigest());
            out.writeUTF(b.evidenceDigest());
        });
        return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /** Signing asserts the per-event assurance profile of the independent MFA verifier. */
    public static byte[] frame(Policy p, Receipt r, Instant issued, Instant expires) {
        require(p.issuer.equals(r.issuer));
        return encode(out -> {
            out.writeUTF("SAFEAI_MESSAGE_MFA_ATTESTATION_V1");
            out.writeUTF(p.deployment.toString());
            out.writeUTF(p.issuer);
            out.writeUTF(p.audience);
            out.writeLong(p.revision);
            out.writeUTF(p.realmDigest);
            out.writeUTF(p.oidcKeyDigest);
            out.writeUTF(p.attestorSpki);
            out.writeUTF(p.validFrom.toString());
            out.writeUTF(p.validUntil.toString());
            out.writeUTF(r.context);
            out.writeUTF(r.tenant.toString());
            out.writeLong(r.registryEpoch);
            for (Event e : List.of(r.first, r.second)) {
                boolean owner = e == r.first;
                out.writeUTF(owner ? "OWNER" : "APPROVER");
                out.writeUTF((owner ? r.owner : r.approver).toString());
                out.writeUTF(e.binding.toString());
                out.writeUTF(e.subject.toString());
                out.writeUTF(e.event.toString());
                out.writeUTF(e.nonceDigest);
                out.writeUTF(e.tokenDigest);
                out.writeUTF(e.authenticatedAt.toString());
                out.writeUTF("2");
                out.writeUTF("PASSWORD_AND_USER_VERIFIED_WEBAUTHN");
                out.writeUTF(AMR);
            }
            out.writeUTF(r.consumedAt.toString());
            out.writeUTF(issued.toString());
            out.writeUTF(expires.toString());
        });
    }

    @FunctionalInterface private interface Encoder { void write(DataOutputStream out) throws IOException; }
    private static byte[] encode(Encoder writer) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            writer.write(out);
        } catch (IOException e) {
            throw new IllegalStateException("MFA encoding failure", e);
        }
        return bytes.toByteArray();
    }
    private static boolean text(String s) { return s != null && !s.isBlank() && s.length() <= 512; }
    private static boolean digest(String s) { return s != null && s.matches("[0-9a-f]{64}"); }
    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid message identity evidence");
    }
    private static Event event(ResultSet row, String prefix) throws SQLException {
        return new Event(row.getObject(prefix + "_event",UUID.class), row.getObject(prefix + "_subject",UUID.class),
                row.getObject(prefix + "_binding",UUID.class), row.getString(prefix + "_nonce"),
                row.getString(prefix + "_token"), row.getObject(prefix + "_auth", OffsetDateTime.class).toInstant());
    }

    private static Committed readerFor(DataSource source) {
        Objects.requireNonNull(source);
        return (operation, context, expiresAt) -> {
            try (Connection c = source.getConnection()) {
                MessageReadTransaction.begin(c);
                Receipt receipt;
                try (var s = c.prepareStatement("SELECT * FROM step_up_lab.read_message_pair(?,?) WHERE valid_until>=?")) {
                    s.setObject(1, operation);
                    s.setString(2, context);
                    s.setObject(3, expiresAt.atOffset(java.time.ZoneOffset.UTC));
                    s.setQueryTimeout(5);
                    s.setMaxRows(2);
                    try (var rows = s.executeQuery()) {
                        if (!rows.next() || !operation.equals(rows.getObject("operation_id", UUID.class))) return null;
                        receipt = new Receipt(rows.getString("context_digest"), rows.getObject("tenant",UUID.class),
                                rows.getObject("owner_id",UUID.class), rows.getObject("approver_id",UUID.class),
                                rows.getString("issuer"), rows.getLong("registry_epoch"), event(rows,"owner"),
                                event(rows,"approver"), rows.getObject("consumed_at",OffsetDateTime.class).toInstant());
                        if (rows.next()) return null;
                    }
                }
                c.commit();
                return receipt;
            }
        };
    }
}
