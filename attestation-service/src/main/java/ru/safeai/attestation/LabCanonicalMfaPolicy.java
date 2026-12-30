package ru.safeai.attestation;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Explicit independently approved MFA policy for the disposable V2 boundary.
 * The existing ACR=2 diagnosis does not confer this assurance. A reviewed IdP
 * mapping must emit the exact signed AMR values and require user-verified
 * WebAuthn plus password. No fallback to a generic ACR or unknown key.
 */
final class LabCanonicalMfaPolicy {
    private static final HexFormat HEX = HexFormat.of();
    private static final List<String> METHODS = List.of("mfa","pwd","webauthn");
    private static final UUID NIL = new UUID(0,0);

    record Policy(UUID deployment, long revision, String realmDigest, String oidcKeyId,
                  String oidcSpkiSha256, Instant validFrom, Instant validUntil) {
        Policy {
            if (deployment == null || NIL.equals(deployment) || revision <= 0
                || !hex(realmDigest,64) || !hex(oidcSpkiSha256,64) || oidcKeyId == null
                || !oidcKeyId.matches("[A-Za-z0-9_-]{1,128}") || validFrom == null || validUntil == null
                || !validFrom.isBefore(validUntil) || validUntil.isAfter(validFrom.plusSeconds(86400)))
                throw new IllegalArgumentException("Invalid independent MFA policy");
        }
    }

    record Signed(Policy policy, String signature) {
        Signed {
            Objects.requireNonNull(policy);
            if (!hex(signature,128)) throw new IllegalArgumentException("Invalid policy signature");
        }
    }

    record Pin(UUID deployment, long revision, String digest) {
        Pin {
            if (deployment == null || NIL.equals(deployment) || revision <= 0 || !hex(digest,64))
                throw new IllegalArgumentException("Invalid MFA policy pin");
        }
    }

    /** Independently measured currently effective realm configuration, never a supplied client digest. */
    record RealmObservation(String digest, Instant observedAt, Instant expiresAt) {
        RealmObservation {
            if (!hex(digest,64) || observedAt == null || expiresAt == null || !observedAt.isBefore(expiresAt)
                || expiresAt.isAfter(observedAt.plusSeconds(15))) throw new IllegalArgumentException("Invalid realm sample");
        }
    }

    @FunctionalInterface interface PolicySource { Signed read() throws Exception; }
    @FunctionalInterface interface PinSource { Pin read() throws Exception; }
    @FunctionalInterface interface RealmSource { RealmObservation observe() throws Exception; }

    /** Only this independently provisioned verifier can produce an observed policy. */
    static final class Observation {
        private final Policy policy;
        private final Pin pin;
        private final Instant observedAt;
        private final Instant deadline;
        private Observation(Policy policy, Pin pin, Instant observedAt, Instant deadline) {
            this.policy=policy; this.pin=pin; this.observedAt=observedAt; this.deadline=deadline;
        }
        Pin pin() { return pin; }
        Instant observedAt() { return observedAt; }
        Instant deadline() { return deadline; }
        boolean accepts(StepUpOidc.Verified token, Instant now) {
            return token != null && now != null && !now.isBefore(observedAt) && now.isBefore(deadline)
                && token.keyId().equals(policy.oidcKeyId()) && token.keySha256().equals(policy.oidcSpkiSha256())
                && token.authenticationMethods().equals(METHODS)
                && !token.authenticatedAt().isBefore(policy.validFrom())
                && !token.issuedAt().isAfter(now) && now.isBefore(token.expiresAt());
        }
    }

    private final UUID deployment;
    private final PublicKey reviewer;
    private final PolicySource policies;
    private final PinSource pins;
    private final RealmSource realms;
    private final Clock clock;

    LabCanonicalMfaPolicy(UUID deployment, String reviewerSpki, String reviewerFingerprint,
                          PolicySource policies, PinSource pins, RealmSource realms, Clock clock) throws Exception {
        this.deployment=Objects.requireNonNull(deployment);
        if (NIL.equals(deployment) || !hex(reviewerSpki,88) || !reviewerSpki.startsWith("302a300506032b6570032100")
            || !hex(reviewerFingerprint,64)) throw new IllegalArgumentException("Invalid MFA reviewer");
        byte[] key=HEX.parseHex(reviewerSpki);
        if (!sha(key).equals(reviewerFingerprint)) throw new IllegalArgumentException("Wrong MFA reviewer fingerprint");
        reviewer=KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(key));
        this.policies=Objects.requireNonNull(policies);
        this.pins=Objects.requireNonNull(pins);
        this.realms=Objects.requireNonNull(realms);
        this.clock=Objects.requireNonNull(clock);
    }

    /** Fresh pin/policy/effective realm/pin; authentication key is separate from the reviewer key. */
    Optional<Observation> read() {
        try {
            long startedTick=System.nanoTime();
            Instant start=clock.instant();
            Pin first=pins.read();
            Signed signed=policies.read();
            if (first == null || signed == null || !deployment.equals(first.deployment())
                || !deployment.equals(signed.policy().deployment()) || first.revision()!=signed.policy().revision()
                || !first.digest().equals(sha(bytes(signed.policy())))) return Optional.empty();
            var verify=Signature.getInstance("Ed25519");
            verify.initVerify(reviewer); verify.update(bytes(signed.policy()));
            if (!verify.verify(HEX.parseHex(signed.signature()))) return Optional.empty();
            Instant beforeRealm=clock.instant();
            if (beforeRealm.isBefore(start)) return Optional.empty();
            var realm=realms.observe();
            Pin second=pins.read();
            Instant end=clock.instant();
            if (realm==null || !first.equals(second) || !realm.digest().equals(signed.policy().realmDigest())
                || realm.observedAt().isBefore(beforeRealm) || end.isBefore(realm.observedAt())
                || start.isBefore(signed.policy().validFrom()) || Thread.currentThread().isInterrupted()) return Optional.empty();
            Instant deadline=earliest(start.plusSeconds(15),earliest(signed.policy().validUntil(),realm.expiresAt()));
            long elapsed=System.nanoTime()-startedTick;
            return end.isBefore(deadline) && elapsed>=0 && start.plusNanos(elapsed).isBefore(deadline)
                ? Optional.of(new Observation(signed.policy(), first,end,deadline)) : Optional.empty();
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    static Pin pin(Policy policy) throws Exception { return new Pin(policy.deployment(),policy.revision(),sha(bytes(policy))); }

    static byte[] bytes(Policy p) throws Exception {
        try (var buffer=new ByteArrayOutputStream(); var out=new DataOutputStream(buffer)) {
            out.writeUTF("SAFEAI_CANONICAL_LAB_MFA_POLICY_V2");
            out.writeUTF(p.deployment().toString()); out.writeLong(p.revision());
            out.writeUTF(StepUpOidc.ISSUER); out.writeUTF(StepUpOidc.CLIENT);
            out.writeUTF("2"); out.writeUTF("PASSWORD_AND_USER_VERIFIED_WEBAUTHN");
            out.writeInt(METHODS.size()); for(String method:METHODS) out.writeUTF(method);
            out.writeUTF(p.realmDigest()); out.writeUTF(p.oidcKeyId()); out.writeUTF(p.oidcSpkiSha256());
            for(Instant t:List.of(p.validFrom(),p.validUntil())) { out.writeLong(t.getEpochSecond()); out.writeInt(t.getNano()); }
            return buffer.toByteArray();
        }
    }

    private static String sha(byte[] data) throws Exception { return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
    private static boolean hex(String value,int size) { return value!=null && value.length()==size && value.matches("[0-9a-f]+"); }
    static Instant earliest(Instant a,Instant b) { return a.isBefore(b)?a:b; }
}
