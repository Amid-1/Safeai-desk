package ru.safeai.gateway.erasure;

import javax.sql.DataSource;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Test-only writer. Never returns a permission, signature, or replay authorization. */
final class LabSigningOutcomeJournal {
    enum State { VERIFIED, DENIED, UNKNOWN }

    record Attempt(UUID permit, String reservation, UUID nonce, String request) {
        Attempt {
            Objects.requireNonNull(permit);
            Objects.requireNonNull(nonce);
            if (permit.equals(nonce) || !validDigest(reservation) || !validDigest(request))
                throw new IllegalArgumentException("Invalid signing journal binding");
        }
        static Attempt from(ChatExecutionPermitIssuer.Reservation reservation,
                            ChatExecutionPermitIssuer.SigningRequest request) {
            if (!reservation.permitId().equals(request.envelope().permitId())
                || !reservation.references().contains(request.nonce())
                || !request.keyId().equals("lab-issuer-core"))
                throw new IllegalArgumentException("Signing request not bound to reservation");
            return new Attempt(reservation.permitId(), reservation.digest(), request.nonce(), digest(request.bytes()));
        }
    }

    /** Only constructed by checking the exact returned envelope and external-key signature.
     * This is a separate verification step, not an independently administered process. */
    static final class VerifiedObservation {
        private final Attempt attempt;
        private final String signatureDigest;
        private VerifiedObservation(Attempt attempt, String signatureDigest) {
            this.attempt = attempt;
            this.signatureDigest = signatureDigest;
        }
        String digestFor(Attempt expected) {
            if (!attempt.equals(expected)) throw new IllegalArgumentException("Verification binding mismatch");
            return signatureDigest;
        }
    }

    static VerifiedObservation verify(Attempt attempt, ChatExecutionPermitIssuer.SigningRequest request,
                                      ChatExecutionPermitIssuer.IssuedCandidate result,
                                      LabPermitIssuerCoreProbe.Fixture fixture, PublicKey externalKey)
        throws GeneralSecurityException {
        if (!LabPermitIssuerCoreProbe.verified(fixture, result))
            throw new GeneralSecurityException("Unverified signing outcome");
        return verify(attempt, request, result, fixture.view, fixture.store, externalKey);
    }

    /** Verifier used by the canonical path; no fixture or caller-provided digest. */
    static VerifiedObservation verify(Attempt attempt, ChatExecutionPermitIssuer.SigningRequest request,
                                      ChatExecutionPermitIssuer.IssuedCandidate result,
                                      ChatExecutionPermitIssuer.TrustView trust, ChatExecutionTrustStore store,
                                      PublicKey externalKey) throws GeneralSecurityException {
        if (!attempt.equals(Attempt.from(result.reservation(), request))
            || !result.envelope().equals(request.envelope()) || !result.pin().equals(trust.pin())
            || store.verify(trust.snapshot(), trust.pin(), result.envelope(), result.proofs(),
                request.envelope().binding(), request.profile()) != ChatExecutionPermitVerifier.Result.VERIFIED_ENVELOPE_ONLY)
            throw new GeneralSecurityException("Unverified signing outcome");
        var proof = result.proofs().getLast();
        if (proof.purpose() != ChatExecutionPermitVerifier.Purpose.PERMIT || !proof.keyId().equals(request.keyId())
            || !proof.nonce().equals(request.nonce()) || !proof.issuedAt().equals(request.issuedAt())
            || !proof.expiresAt().equals(request.expiresAt()))
            throw new GeneralSecurityException("Proof binding mismatch");
        byte[] raw = HexFormat.of().parseHex(proof.signature());
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(externalKey);
        verifier.update(request.bytes());
        if (raw.length != 64 || !verifier.verify(raw)) throw new GeneralSecurityException("Wrong external signature");
        return new VerifiedObservation(attempt, digest(raw));
    }

    interface Sink {
        void begin(Attempt attempt) throws SQLException;
        void finish(Attempt attempt, State state, VerifiedObservation observation) throws SQLException;
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Signing journal digest unavailable", failure);
        }
    }

    private static boolean validDigest(String value) { return value != null && value.matches("[0-9a-f]{64}"); }

    static Sink jdbc(DataSource writer, DataSource verifier) {
        Objects.requireNonNull(writer);
        Objects.requireNonNull(verifier);
        if (writer == verifier) throw new IllegalArgumentException("Separate journal data sources required");
        return new Sink() {
            @Override public void begin(Attempt a) throws SQLException {
                execute(writer, a, null, null, false);
                // execute() has closed the autocommit connection. The next connection must see the row.
                execute(writer, a, null, null, true);
                System.out.println("SIGNING START SHA256: " + digest((a.permit() + "\n" + a.reservation()
                    + "\n" + a.nonce() + "\n" + a.request()).getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
            }
            @Override public void finish(Attempt a, State state, VerifiedObservation observation) throws SQLException {
                String signatureDigest = observation == null ? null : observation.digestFor(a);
                Objects.requireNonNull(state);
                if (state == State.VERIFIED ? !validDigest(signatureDigest) : signatureDigest != null)
                    throw new IllegalArgumentException("Invalid terminal signature digest");
                DataSource source = state == State.VERIFIED ? verifier : writer;
                execute(source, a, state, signatureDigest, false);
                // A historical VERIFIED row is not a fresh authorization. Fail closed if its
                // committed state or the deadline cannot be confirmed on another connection.
                if (state == State.VERIFIED) execute(verifier, a, state, signatureDigest, true);
                System.out.println("SIGNING TERMINAL: " + state.name() + ":" + (signatureDigest == null ? "-" : signatureDigest));
            }
        };
    }

    private static void execute(DataSource source, Attempt a, State state, String signatureDigest, boolean confirm) throws SQLException {
        String sql = confirm
            ? state == null ? "SELECT permit_issuance_lab.confirm_signing_start(?,?,?,?)"
                : "SELECT permit_issuance_lab.confirm_verified_outcome(?,?,?,?,?)"
            : state == null ? "SELECT permit_issuance_lab.begin_signing(?,?,?,?)"
                : "SELECT permit_issuance_lab.finish_signing(?,?,?,?,?,?)";
        try (var connection = source.getConnection()) {
            if (!connection.getAutoCommit() || connection.isReadOnly()
                || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED)
                throw new SQLException("Signing journal READ COMMITTED autocommit required");
            try (var settings = connection.createStatement()) {
                settings.setQueryTimeout(5);
                settings.execute("SET synchronous_commit = on");
                try (var rows = settings.executeQuery("SHOW synchronous_commit")) {
                    if (!rows.next() || !"on".equals(rows.getString(1)) || rows.next())
                        throw new SQLException("Signing journal durable commit required");
                }
            }
            try (var statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(5);
                statement.setObject(1, a.permit());
                statement.setString(2, a.reservation());
                statement.setObject(3, a.nonce());
                statement.setString(4, a.request());
                if (state != null) {
                    if (confirm) statement.setString(5, signatureDigest);
                    else {
                        statement.setString(5, state.name());
                        statement.setString(6, signatureDigest);
                    }
                }
                try (var rows = statement.executeQuery()) {
                    if (!rows.next() || !rows.getBoolean(1) || rows.wasNull() || rows.next())
                        throw new SQLException("Signing journal did not acknowledge a single row");
                }
            }
        }
    }

    private LabSigningOutcomeJournal() { }
}
