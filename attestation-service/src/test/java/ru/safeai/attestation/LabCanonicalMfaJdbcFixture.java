// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/LabCanonicalMfaJdbcFixture.java
package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.Snapshot;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Disposable PostgreSQL V1-V8 acceptance fixture: real registry, challenges,
 * recorded RSA JWT digests, consumption and independent V6/V8 reads.
 * IdP, backend authority/inventory and keys are explicitly test-only.
 */
public final class LabCanonicalMfaJdbcFixture {
    private static final HexFormat HEX = HexFormat.of();
    private static final Clock CLOCK = Clock.systemUTC();
    private static final String REALM = "a".repeat(64), INTAKE = "b".repeat(64);
    private final String url;
    private final LabCanonicalMfaPolicy policy;
    private final LabCanonicalMfaSession.Pair pair;
    private final LabSourceEvidenceV3.Prepared prepared;
    private final LabCryptographicEvidenceV3.Bundle bundle;
    private final LabTrustedSemanticEvidence semantic;
    private final EnumMap<Purpose, KeyPair> keys = new EnumMap<>(Purpose.class);
    public final ChatExecutionTrustStore store;
    public final SignedSnapshot signed;
    public final ExternalPin pin;
    public final Envelope envelope;
    public final long holdRevision;
    public final UUID ownerEvent, approverEvent;

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing disposable test input");
        return value;
    }

    private LocalDataSource source(String role, String variable) {
        return new LocalDataSource(url, role, env(variable).toCharArray());
    }

    private static void require(boolean good, String stage) {
        if (!good) throw new AssertionError("MFA JDBC DIAGNOSTIC: " + stage);
    }

    public LabCanonicalMfaJdbcFixture() throws Exception {
        url = env("SAFEAI_CANONICAL_MFA_URL");
        require(LocalDataSource.database(url).equals("safeai_attestation_lab"), "DATABASE");
        var registry = new JdbcIdentityRegistry(source("safeai_idbind_reader", "SAFEAI_CANONICAL_MFA_REGISTRY"));
        var actors = registry.readPair(new UUID(0, 1), new UUID(0, 2)).orElseThrow();
        var author = source("safeai_intent_lab", "SAFEAI_CANONICAL_MFA_AUTHOR");
        var writer = source("safeai_stepup_lab", "SAFEAI_CANONICAL_MFA_WRITER");
        var jdbc = new JdbcPersistentIntentLab(author, writer);
        var receipt = JdbcCommittedReceiptReader.local(url, env("SAFEAI_CANONICAL_MFA_RECEIPT").toCharArray(), CLOCK);
        var ed = KeyPairGenerator.getInstance("Ed25519");
        var root = ed.generateKeyPair();
        var reviewer = ed.generateKeyPair();
        var rsaGenerator = KeyPairGenerator.getInstance("RSA");
        rsaGenerator.initialize(2048);
        var rsa = rsaGenerator.generateKeyPair();
        var rsaPublic = (RSAPublicKey) rsa.getPublic();
        var jwks = ("{\"keys\":[{\"kid\":\"lab-mfa\",\"kty\":\"RSA\",\"alg\":\"RS256\",\"use\":\"sig\",\"n\":\""
            + unsigned(rsaPublic.getModulus().toByteArray()) + "\",\"e\":\""
            + unsigned(rsaPublic.getPublicExponent().toByteArray()) + "\"}]}").getBytes(StandardCharsets.UTF_8);

        // Key generation happens before the 120s challenge and 15s receipt window.
        Instant created = CLOCK.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant from = created.minusSeconds(30), until = created.plusSeconds(600);
        UUID deployment = UUID.randomUUID();
        var entries = new ArrayList<KeyEntry>();
        for (var purpose : Purpose.values()) {
            var key = ed.generateKeyPair();
            keys.put(purpose, key);
            entries.add(new KeyEntry(purpose, purpose.name() + "-v1",
                HEX.formatHex(key.getPublic().getEncoded()), from, until, false));
        }
        var snapshot = new Snapshot(deployment, 1, from, until, entries);
        byte[] canonical = ChatExecutionTrustStore.canonicalBytes(snapshot);
        byte[] sig = sign(root, canonical, "Ed25519");
        byte[] wire = Arrays.copyOf(canonical, canonical.length + sig.length);
        System.arraycopy(sig, 0, wire, canonical.length, sig.length);
        signed = new SignedSnapshot(snapshot, HEX.formatHex(sig));
        pin = new ExternalPin(deployment, 1, ChatExecutionTrustStore.snapshotDigest(snapshot));
        byte[] rootPublic = root.getPublic().getEncoded();
        store = new ChatExecutionTrustStore(deployment, HEX.formatHex(rootPublic), sha(rootPublic), CLOCK);
        byte[] pinBytes = (deployment + "\n1\n" + pin.snapshotSha256() + "\n").getBytes(StandardCharsets.US_ASCII);
        var trust = new IndependentTrustReader(deployment, HEX.formatHex(rootPublic), sha(rootPublic),
            () -> wire, () -> pinBytes, CLOCK);

        var approved = new LabCanonicalMfaPolicy.Policy(deployment, 1, REALM, "lab-mfa",
            sha(rsaPublic.getEncoded()), from, until);
        var approvedPin = LabCanonicalMfaPolicy.pin(approved);
        var approvedSignature = new LabCanonicalMfaPolicy.Signed(approved,
            HEX.formatHex(sign(reviewer, LabCanonicalMfaPolicy.bytes(approved), "Ed25519")));
        byte[] reviewerPublic = reviewer.getPublic().getEncoded();
        policy = new LabCanonicalMfaPolicy(deployment, HEX.formatHex(reviewerPublic), sha(reviewerPublic),
            () -> approvedSignature, () -> approvedPin, () -> {
                Instant now = CLOCK.instant();
                return new LabCanonicalMfaPolicy.RealmObservation(REALM, now, now.plusSeconds(15));
            }, CLOCK);

        UUID org = actors.owner().organizationId(), owner = actors.owner().userId(), approver = actors.approver().userId();
        UUID request = UUID.randomUUID(), chat = UUID.randomUUID(), review = UUID.randomUUID();
        UUID identityRef = UUID.randomUUID(), manifestRef = UUID.randomUUID(), decisionRef = UUID.randomUUID();
        List<UUID> messages = List.of(UUID.randomUUID(), UUID.randomUUID());
        List<UUID> runs = List.of(UUID.randomUUID());
        // Intentionally simulated backend V110/V111 source observations; real DB reads below are Attestation only.
        java.util.function.Supplier<JdbcInventorySource.Observation> inventory = () ->
            new JdbcInventorySource.Observation(request, org, owner, chat, 1, 2, INTAKE, CLOCK.instant(), messages, runs);
        var binding = new Binding(request, org, owner, chat, review, approver, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10,
            INTAKE, inventory.get().manifest(manifestRef).digest(), identityRef, manifestRef, decisionRef);
        holdRevision = 1;
        var state = new LabCandidateHandoff.State(binding, actors, holdRevision, UUID.randomUUID(), 1, until,
            deployment, pin.revision(), pin.snapshotSha256());
        var intent = new LabCandidateHandoff.Intent(UUID.randomUUID(), UUID.randomUUID(), state,
            created, created.plusSeconds(120));
        envelope = new Envelope(intent.permitId(), binding, intent.createdAt(), intent.expiresAt());
        IdentityBindingService.Authority authority = (r, o, a) -> Optional.of(
            new ChatExecutionAuthorityReader.Observation(request, org, approver, state.grantId(), state.grantRevision(),
                until, CLOCK.instant(), owner, review, chat, 1, 2, 3, holdRevision, 4, 5, 6, 7, 8, 9, 10, INTAKE));
        require(jdbc.register(intent), "REGISTER");
        var session = LabCanonicalMfaSession.jdbc(intent, policy, new JdbcStepUpLab(writer),
            (subject, nonce, started, clock) -> token(rsa, jwks, subject, nonce, started, clock), CLOCK);
        pair = session.authenticate().orElseThrow(() -> new AssertionError("MFA JDBC DIAGNOSTIC: STEP_UP"));
        require(session.authenticate().isEmpty(), "REPLAY_SESSION");
        ownerEvent = pair.owner().event();
        approverEvent = pair.approver().event();
        prepared = LabSourceEvidenceV3.prepareTrusted(intent, ownerEvent, approverEvent, registry, authority, trust,
            (r, o) -> Optional.of(inventory.get()), jdbc, CLOCK)
            .orElseThrow(() -> new AssertionError("MFA JDBC DIAGNOSTIC: CONSUME"));
        bundle = LabCryptographicEvidenceV3.collect(prepared, trust, CLOCK,
            s -> signIdentity(s.bytes()),
            s -> HEX.formatHex(sign(keys.get(Purpose.MANIFEST), s.bytes(), "Ed25519")),
            s -> HEX.formatHex(sign(keys.get(Purpose.INDEPENDENT_DECISION), s.bytes(), "Ed25519")))
            .orElseThrow(() -> new AssertionError("MFA JDBC DIAGNOSTIC: BUNDLE"));
        var sources = new LabIndependentAdmission.Sources() {
            @Override public Optional<JdbcCommittedReceiptReader.Observation> receipt(LabSourceEvidenceV3.Prepared input) {
                return receipt.observe(input);
            }
            @Override public Optional<ChatExecutionAuthorityReader.Observation> authority(Binding b) throws Exception {
                return authority.observe(b.requestId(), b.organizationId(), b.executionApproverId());
            }
            @Override public Optional<JdbcInventorySource.Observation> inventory(Binding b) {
                return Optional.of(inventory.get());
            }
            @Override public Instant backendNow() { return CLOCK.instant(); }
        };
        semantic = new LabTrustedSemanticEvidence(new LabIndependentAdmission(sources, CLOCK, System::nanoTime),
            trust, CLOCK, System::nanoTime);
    }

    public Clock clock() { return CLOCK; }
    public Instant deadline() { return prepared.expiresAt(); }

    public LabCanonicalMfaAdmission admission() {
        return LabCanonicalMfaAdmission.local(prepared, bundle, pair, semantic, policy, url,
            env("SAFEAI_CANONICAL_MFA_READER").toCharArray(), CLOCK);
    }

    // Same URL, but independently assigned writer secret cannot authenticate as V8 reader.
    public LabCanonicalMfaAdmission deniedReader() {
        return LabCanonicalMfaAdmission.local(prepared, bundle, pair, semantic, policy, url,
            env("SAFEAI_CANONICAL_MFA_WRITER").toCharArray(), CLOCK);
    }

    public String signIdentity(byte[] bytes) throws Exception {
        return HEX.formatHex(sign(keys.get(Purpose.IDENTITY), bytes, "Ed25519"));
    }

    private static StepUpOidc.Verified token(KeyPair rsa, byte[] jwks, UUID subject, String nonce,
                                              Instant started, Clock clock) throws Exception {
        long auth = started.getEpochSecond();
        String claims = "{\"iss\":\"" + StepUpOidc.ISSUER + "\",\"aud\":\"" + StepUpOidc.CLIENT
            + "\",\"sub\":\"" + subject + "\",\"nonce\":\"" + nonce + "\",\"acr\":\"2\",\"auth_time\":" + auth
            + ",\"iat\":" + auth + ",\"exp\":" + (auth + 120) + ",\"amr\":[\"webauthn\",\"pwd\",\"mfa\"]}";
        String payload = StepUpOidc.urlEncode("{\"alg\":\"RS256\",\"kid\":\"lab-mfa\",\"typ\":\"JWT\"}"
            .getBytes(StandardCharsets.UTF_8)) + "." + StepUpOidc.urlEncode(claims.getBytes(StandardCharsets.UTF_8));
        String jwt = payload + "." + StepUpOidc.urlEncode(sign(rsa, payload.getBytes(StandardCharsets.US_ASCII), "SHA256withRSA"));
        return StepUpOidc.validate(jwt, jwks, subject, nonce, started, clock.instant());
    }

    private static byte[] sign(KeyPair key, byte[] bytes, String algorithm) throws Exception {
        var signer = Signature.getInstance(algorithm);
        signer.initSign(key.getPrivate());
        signer.update(bytes);
        return signer.sign();
    }
    private static String unsigned(byte[] bytes) {
        return StepUpOidc.urlEncode(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }
    private static String sha(byte[] bytes) throws Exception {
        return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
