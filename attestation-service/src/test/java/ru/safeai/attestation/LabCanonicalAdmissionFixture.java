package ru.safeai.attestation;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.SignedSnapshot;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.Snapshot;

import static ru.safeai.attestation.LabPersistentIntentTest.START;
import static ru.safeai.attestation.LabPersistentIntentTest.OWNER;
import static ru.safeai.attestation.LabPersistentIntentTest.APPROVER;

/** Disposable fixtures only: artificial identity and independently simulated DB sources. */
public final class LabCanonicalAdmissionFixture implements AutoCloseable {
    private static final HexFormat HEX = HexFormat.of();
    public static final Instant NOW = START.plusSeconds(240);
    public final LabCanonicalAdmission admission;
    public final ChatExecutionTrustStore store;
    public final SignedSnapshot signed;
    public final ExternalPin pin;
    public final EnumMap<Purpose,KeyPair> keys;
    public final ChatExecutionAuthorityReader.Observation authority;
    public final JdbcInventorySource.Observation inventory;
    public final Instant ownerAuth = NOW.minusSeconds(30), approverAuth = NOW.minusSeconds(10);
    public final UUID ownerEvent = OWNER, approverEvent = APPROVER;
    public boolean drift;
    private final Path directory;
    final LabSourceEvidenceV3.Prepared prepared;
    final LabCryptographicEvidenceV3.Bundle bundle;
    final LabTrustedSemanticEvidence semantic;
    final IndependentTrustReader trust;
    final java.time.Clock clock;

    public LabCanonicalAdmissionFixture() throws Exception {
        var crypto = new LabCryptographicEvidenceV3Test.Fixture();
        keys = crypto.keys;
        authority = crypto.data.authority();
        inventory = crypto.data.observation;
        var entries = crypto.snapshot.keys().stream().map(k -> k.purpose() == Purpose.PERMIT
            ? new KeyEntry(k.purpose(),"lab-issuer-core",k.publicKeyHex(),k.validFrom(),k.validUntil(),false) : k).toList();
        var snap = new Snapshot(crypto.snapshot.deploymentId(),1,crypto.snapshot.validFrom(),crypto.snapshot.validUntil(),entries);
        pin = new ExternalPin(snap.deploymentId(),1,ChatExecutionTrustStore.snapshotDigest(snap));
        var raw = crypto.signed(snap);
        signed = new SignedSnapshot(snap,HEX.formatHex(Arrays.copyOfRange(raw,raw.length-64,raw.length)));
        var root = crypto.root.getPublic().getEncoded();
        store = new ChatExecutionTrustStore(pin.deploymentId(),HEX.formatHex(root),sha(root),crypto.clock);
        clock = crypto.clock;
        trust = crypto.reader(()->raw,()->(pin.deploymentId()+"\n"+pin.revision()+"\n"+pin.snapshotSha256()+"\n").getBytes(StandardCharsets.US_ASCII));
        var old = crypto.intent.state();
        var state = new LabCandidateHandoff.State(old.binding(),old.pair(),old.holdRevision(),old.grantId(),
            old.grantRevision(),old.grantExpiresAt(),pin.deploymentId(),pin.revision(),pin.snapshotSha256());
        var intent = new LabCandidateHandoff.Intent(crypto.intent.operation(),crypto.intent.permitId(),state,
            NOW.minusSeconds(60),NOW.plusSeconds(60));
        var jdbc = new LabPersistentIntentTest.Jdbc();
        jdbc.fill(intent);
        jdbc.receipt.put("owner_authenticated_at",ownerAuth.atOffset(ZoneOffset.UTC));
        jdbc.receipt.put("approver_authenticated_at",approverAuth.atOffset(ZoneOffset.UTC));
        prepared = LabSourceEvidenceV3.prepareTrusted(intent,OWNER,APPROVER,(o,a)->Optional.of(state.pair()),
            (r,o,a)->Optional.of(authority),trust,(r,o)->Optional.of(inventory),
            new JdbcPersistentIntentLab(new LabPersistentIntentTest.Jdbc().source(),jdbc.source()),crypto.clock).orElseThrow();
        bundle = crypto.collect(prepared,trust).orElseThrow();
        var observation = new JdbcCommittedReceiptReader.Observation(prepared.receipt(),state.pair(),
            intent.createdAt(),NOW,NOW,NOW,prepared.expiresAt());
        var sources = new LabIndependentAdmission.Sources() {
            @Override public Optional<JdbcCommittedReceiptReader.Observation> receipt(LabSourceEvidenceV3.Prepared input) {
                return !drift && input == prepared ? Optional.of(observation) : Optional.empty();
            }
            @Override public Optional<ChatExecutionAuthorityReader.Observation> authority(Binding b) {
                return Optional.of(authority);
            }
            @Override public Optional<JdbcInventorySource.Observation> inventory(Binding b) { return Optional.of(inventory); }
            @Override public Instant backendNow() { return NOW; }
        };
        semantic = new LabTrustedSemanticEvidence(new LabIndependentAdmission(sources,crypto.clock,()->0),
            trust,crypto.clock,()->0);
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var head = new LabExternalTrustWitness.Head(pin,1,LabCanonicalAdmission.signingScope(state.binding().manifestDigest(),
            "lab-issuer-core",HEX.formatHex(keys.get(Purpose.PERMIT).getPublic().getEncoded())),intent.digest());
        directory = Files.createTempDirectory("safeai-canonical-test-",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        Files.createFile(directory.resolve("lock"),mode);
        Files.write(Files.createFile(directory.resolve("floor"),mode),LabDurableTrustFloor.encode(head));
        var witness = new LabExternalTrustWitness(pin.deploymentId(),HEX.formatHex(key.getPublic().getEncoded()),
            sha(key.getPublic().getEncoded()),HEX.formatHex(root),challenge -> {
                byte[] body = LabExternalTrustWitness.canonical(new LabExternalTrustWitness.Reply(head,challenge.nonce(),NOW,NOW.plusSeconds(5)));
                byte[] wire = Arrays.copyOf(body,body.length+64);
                System.arraycopy(HEX.parseHex(sign(key,body)),0,wire,body.length,64);
                return wire;
            },crypto.clock,()->0,new LabDurableTrustFloor(directory,pin.deploymentId()));
        admission = new LabCanonicalAdmission(prepared,bundle,semantic,witness,1,crypto.clock);
    }
    private static String sha(byte[] b) throws Exception { return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }
    public static String sign(KeyPair key,byte[] b) {
        try {
            var signer=Signature.getInstance("Ed25519");
            signer.initSign(key.getPrivate()); signer.update(b);
            return HEX.formatHex(signer.sign());
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
    @Override public void close() throws java.io.IOException {
        try(var files=Files.list(directory)) { for(var file:files.toList()) Files.deleteIfExists(file); }
        Files.delete(directory);
    }
}
