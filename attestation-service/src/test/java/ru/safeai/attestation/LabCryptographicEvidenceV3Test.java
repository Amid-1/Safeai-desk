package ru.safeai.attestation;

import ru.safeai.attestation.LabCryptographicEvidenceV3.Bundle;
import ru.safeai.attestation.LabCryptographicEvidenceV3.Proof;
import ru.safeai.attestation.LabCryptographicEvidenceV3.Signer;
import ru.safeai.attestation.LabCryptographicEvidenceV3.Statement;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.ExternalPin;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.KeyEntry;
import ru.safeai.gateway.erasure.ChatExecutionTrustStore.Snapshot;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.attestation.LabPersistentIntentTest.APPROVER;
import static ru.safeai.attestation.LabPersistentIntentTest.OWNER;
import static ru.safeai.attestation.LabPersistentIntentTest.START;

/** Real Ed25519 keys; only simulated JDBC and synthetic step-up. No private key leaves the fixture. */
final class LabCryptographicEvidenceV3Test {
    private static final Instant NOW = START.plusSeconds(240);
    private static final HexFormat HEX = HexFormat.of();
    private static final List<Purpose> ROLES = List.of(Purpose.IDENTITY, Purpose.MANIFEST, Purpose.INDEPENDENT_DECISION);
    private static int checks;
    private LabCryptographicEvidenceV3Test() { }

    private static void check(String label, boolean value) {
        if (!value) throw new AssertionError(label);
        checks++;
        System.out.println("PASS CRYPTO EVIDENCE " + label);
    }

    @FunctionalInterface interface Action { void run() throws Exception; }
    private static void rejects(String label, Action action) throws Exception {
        boolean denied = false;
        try { action.run(); } catch (IllegalArgumentException | NullPointerException expected) { denied = true; }
        check(label, denied);
    }

    static final class MutableClock extends Clock {
        Instant now = NOW;
        long tickStart;
        @Override public Instant instant() { return tickStart == 0 ? now : now.plusNanos(System.nanoTime() - tickStart); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }

    static final class Fixture {
        final LabIndependentInventoryTest.Fixture data = new LabIndependentInventoryTest.Fixture();
        final MutableClock clock = new MutableClock();
        final KeyPair root;
        final KeyPair foreign;
        final EnumMap<Purpose, KeyPair> keys = new EnumMap<>(Purpose.class);
        final Snapshot snapshot;
        final ExternalPin pin;
        final byte[] signed;
        final LabCandidateHandoff.Intent intent;
        final IndependentTrustReader trust;
        final AtomicInteger signs = new AtomicInteger(), reads = new AtomicInteger(), pinReads = new AtomicInteger();
        Fixture() throws Exception { this(NOW.plusSeconds(600)); }
        Fixture(Instant until) throws Exception { this(until, null); }
        Fixture(Instant until, PublicKey externalPermitKey) throws Exception {
            var generator = KeyPairGenerator.getInstance("Ed25519");
            root = generator.generateKeyPair();
            foreign = generator.generateKeyPair();
            var entries = new ArrayList<KeyEntry>();
            for (var purpose : Purpose.values()) {
                PublicKey publicKey;
                if (purpose == Purpose.PERMIT && externalPermitKey != null) {
                    publicKey = externalPermitKey;
                } else {
                    var key = generator.generateKeyPair();
                    keys.put(purpose, key);
                    publicKey = key.getPublic();
                }
                entries.add(new KeyEntry(purpose, purpose.name()+"-v1", HEX.formatHex(publicKey.getEncoded()),
                    NOW.minusSeconds(60), until, false));
            }
            snapshot = new Snapshot(UUID.randomUUID(), 1, NOW.minusSeconds(60), until, entries);
            pin = pin(snapshot);
            signed = signed(snapshot);
            var old = data.state;
            var state = new LabCandidateHandoff.State(old.binding(), old.pair(), old.holdRevision(), old.grantId(),
                old.grantRevision(), old.grantExpiresAt(), pin.deploymentId(), pin.revision(), pin.snapshotSha256());
            intent = new LabCandidateHandoff.Intent(data.intent.operation(), data.intent.permitId(), state,
                data.intent.createdAt(), data.intent.expiresAt());
            trust = reader(() -> signed, () -> pinBytes(pin));
        }
        IndependentTrustReader reader(IndependentTrustReader.Source snap, IndependentTrustReader.Source witness) throws Exception {
            return new IndependentTrustReader(pin.deploymentId(), HEX.formatHex(root.getPublic().getEncoded()),
                sha(root.getPublic().getEncoded()), () -> { reads.incrementAndGet(); return snap.read(); },
                () -> { pinReads.incrementAndGet(); return witness.read(); }, clock);
        }
        LabSourceEvidenceV3.Prepared prepared() throws Exception {
            return prepared(intent, OWNER, APPROVER);
        }
        LabSourceEvidenceV3.Prepared prepared(LabCandidateHandoff.Intent i, UUID owner, UUID approver) throws Exception {
            var receipt = new LabPersistentIntentTest.Jdbc();
            receipt.fill(i);
            receipt.receipt.put("owner_event", owner);
            receipt.receipt.put("approver_event", approver);
            var p = LabSourceEvidenceV3.prepareTrusted(i, owner, approver, (o,a)->Optional.of(i.state().pair()),
                (r,o,a)->Optional.of(data.authority()), trust, (r,o)->Optional.of(data.observation),
                new JdbcPersistentIntentLab(new LabPersistentIntentTest.Jdbc().source(), receipt.source()), clock).orElseThrow();
            if (receipt.opened != 1) throw new AssertionError("Expected one consumption");
            return p;
        }
        Signer signer(Purpose purpose) {
            return statement -> {
                if (statement.purpose() != purpose) throw new AssertionError("Cross-purpose request");
                signs.incrementAndGet();
                return sign(keys.get(purpose), statement.bytes());
            };
        }
        Optional<Bundle> collect(LabSourceEvidenceV3.Prepared p, IndependentTrustReader reader) {
            return LabCryptographicEvidenceV3.collect(p, reader, clock, signer(ROLES.get(0)), signer(ROLES.get(1)), signer(ROLES.get(2)));
        }
        boolean verify(LabSourceEvidenceV3.Prepared p, Bundle bundle) {
            return LabCryptographicEvidenceV3.verify(p, bundle, trust, clock);
        }
        byte[] signed(Snapshot snap) throws Exception {
            byte[] canonical = ChatExecutionTrustStore.canonicalBytes(snap);
            byte[] sig = HEX.parseHex(sign(root, canonical));
            byte[] result = Arrays.copyOf(canonical, canonical.length+sig.length);
            System.arraycopy(sig, 0, result, canonical.length, sig.length);
            return result;
        }
        Snapshot changed(Purpose purpose, boolean revoke) {
            var entries = snapshot.keys().stream().map(k -> k.purpose() != purpose ? k : new KeyEntry(k.purpose(),
                revoke ? k.keyId() : k.keyId()+"-next", revoke ? k.publicKeyHex() : HEX.formatHex(foreign.getPublic().getEncoded()),
                k.validFrom(), k.validUntil(), revoke)).toList();
            return new Snapshot(snapshot.deploymentId(), snapshot.revision()+1, snapshot.validFrom(), snapshot.validUntil(), entries);
        }
    }

    private static ExternalPin pin(Snapshot s) {
        return new ExternalPin(s.deploymentId(), s.revision(), ChatExecutionTrustStore.snapshotDigest(s));
    }
    private static byte[] pinBytes(ExternalPin p) {
        return (p.deploymentId()+"\n"+p.revision()+"\n"+p.snapshotSha256()+"\n").getBytes(StandardCharsets.US_ASCII);
    }
    private static String sign(KeyPair key, byte[] bytes) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(key.getPrivate());
        signature.update(bytes);
        return HEX.formatHex(signature.sign());
    }
    private static String sha(byte[] bytes) throws Exception {
        return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static Bundle replace(Bundle bundle, int at, Proof proof) {
        var list = new ArrayList<>(bundle.proofs());
        list.set(at, proof);
        return new Bundle(list);
    }
    private static String flip(String value) { return (value.startsWith("0") ? "1" : "0")+value.substring(1); }

    /** Modify exactly one field, then re-sign with the correct private key. */
    private static Statement mutate(Statement s, int mode) {
        return new Statement(mode==0 ? (s.purpose()==Purpose.IDENTITY ? Purpose.MANIFEST : Purpose.IDENTITY) : s.purpose(),
            mode==1 ? s.keyId()+"-wrong" : s.keyId(), mode==2 ? UUID.randomUUID() : s.operation(),
            mode==3 ? UUID.randomUUID() : s.reference(), switch (mode) {
                case 4 -> new ExternalPin(UUID.randomUUID(), s.pin().revision(), s.pin().snapshotSha256());
                case 5 -> new ExternalPin(s.pin().deploymentId(), s.pin().revision()+1, s.pin().snapshotSha256());
                case 6 -> new ExternalPin(s.pin().deploymentId(), s.pin().revision(), flip(s.pin().snapshotSha256()));
                default -> s.pin();
            }, mode==7 ? flip(s.candidateDigest()) : s.candidateDigest(), mode==8 ? flip(s.priorDigest()) : s.priorDigest(),
            mode==9 ? s.issuedAt().minusNanos(1) : s.issuedAt(), mode==10 ? s.expiresAt().plusNanos(1) : s.expiresAt());
    }

    private static void transportDenies(String label, byte[] bytes) throws Exception {
        boolean denied=false;
        try { Statement.decode(bytes); } catch (IOException | IllegalArgumentException expected) { denied=true; }
        check(label,denied);
    }

    /** Owns disposable processes and files; cleanup failures are suppressed on an earlier test failure. */
    private static final class SignerRun implements AutoCloseable {
        final Path directory = Files.createTempDirectory("safeai-crypto-fixture-");
        final List<Process> processes = new ArrayList<>();

        SignerRun() throws IOException { }

        @Override public void close() throws IOException {
            IOException failure = null;
            boolean interrupted = Thread.interrupted();
            try {
                for (var process : processes) {
                    if (process.isAlive()) process.destroyForcibly();
                    try {
                        if (!process.waitFor(5,TimeUnit.SECONDS)) {
                            throw new IOException("Signer cleanup timed out");
                        }
                    } catch (InterruptedException e) {
                        interrupted = true;
                        if (failure == null) failure = new IOException("Signer cleanup interrupted",e);
                        else failure.addSuppressed(e);
                    } catch (IOException e) {
                        if (failure == null) failure = e;
                        else failure.addSuppressed(e);
                    }
                }
                try (var files=Files.walk(directory)) {
                    for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                } catch (IOException e) {
                    if (failure == null) failure = e;
                    else failure.addSuppressed(e);
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            if (failure != null) throw failure;
        }
    }

    /** Same one-shot transport as V111 IT, with simulated JDBC and no database credentials. */
    private static void externalRoundtrip() throws Exception {
        try (var run = new SignerRun()) {
            Path directory=run.directory;
            var processes=run.processes;
            String executable=Path.of(System.getProperty("java.home"),"bin","java").toString();
            // Surefire may use a manifest-only classpath. Use actual class source paths.
            String classes=Path.of(LabEvidenceSignerFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
            String main=Path.of(LabCryptographicEvidenceV3.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
            String contract=Path.of(Purpose.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
            String classpath=String.join(java.io.File.pathSeparator,classes,main,contract);
            for (var role : ROLES) {
                var builder=new ProcessBuilder(executable,"-cp",classpath,LabEvidenceSignerFixture.class.getName(),directory.toString(),role.name());
                builder.environment().keySet().removeIf(k->!List.of("PATH","HOME","LANG","LC_ALL","TMPDIR","SYSTEMROOT").contains(k));
                builder.redirectErrorStream(true);
                processes.add(builder.start());
            }
            var publicKeys=new EnumMap<Purpose,String>(Purpose.class);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            for (var role : ROLES) {
                Path file=LabEvidenceSignerFixture.roleDirectory(directory,role).resolve("public.hex");
                while (!Files.exists(file)) {
                    if (System.nanoTime()>=deadline || processes.stream().anyMatch(x->!x.isAlive())) throw new AssertionError("Signer did not publish key");
                    TimeUnit.MILLISECONDS.sleep(10);
                }
                publicKeys.put(role,LabEvidenceSignerFixture.publicKey(directory,role));
            }
            // Exercise the same external-key publisher used by the real JDBC runner.
            var material=LabTrustFixture.create(NOW,NOW.plusSeconds(600),publicKeys);
            var clock=new MutableClock();
            var trust=new IndependentTrustReader(material.pin().deploymentId(),material.root(),material.fingerprint(),
                material::snapshot,material::pinBytes,clock);
            var data=new LabIndependentInventoryTest.Fixture();
            var old=data.state;
            var state=new LabCandidateHandoff.State(old.binding(),old.pair(),old.holdRevision(),old.grantId(),old.grantRevision(),
                old.grantExpiresAt(),material.pin().deploymentId(),material.pin().revision(),material.pin().snapshotSha256());
            var intent=new LabCandidateHandoff.Intent(data.intent.operation(),data.intent.permitId(),state,data.intent.createdAt(),data.intent.expiresAt());
            data.receipt.fill(intent);
            var p=LabSourceEvidenceV3.prepareTrusted(intent,OWNER,APPROVER,(o,a)->Optional.of(state.pair()),
                (r,o,a)->Optional.of(data.authority()),trust,(r,o)->Optional.of(data.observation),
                new JdbcPersistentIntentLab(new LabPersistentIntentTest.Jdbc().source(),data.receipt.source()),clock).orElseThrow();
            var bundle=LabCryptographicEvidenceV3.collect(p,trust,clock,
                LabEvidenceSignerFixture.remote(directory,Purpose.IDENTITY),LabEvidenceSignerFixture.remote(directory,Purpose.MANIFEST),
                LabEvidenceSignerFixture.remote(directory,Purpose.INDEPENDENT_DECISION)).orElseThrow();
            check("separate signer JVMs produce valid bundle",LabCryptographicEvidenceV3.verify(p,bundle,trust,clock) && data.receipt.opened==1);
            for (var process : processes) {
                if (!process.waitFor(5,TimeUnit.SECONDS)) throw new AssertionError("Signer failed to terminate");
                check("one-shot signer exits cleanly",process.exitValue()==0 && process.getInputStream().readAllBytes().length==0);
            }
            for (var role : ROLES) {
                Path channel=LabEvidenceSignerFixture.roleDirectory(directory,role);
                try (var files=Files.list(channel)) {
                    check("only public signer files "+role,files.map(x->x.getFileName().toString()).sorted().toList().equals(List.of("public.hex","request.bin","signature.hex")));
                }
            }
            check("separate key material",publicKeys.values().stream().distinct().count()==3);
            check("one shot transport refuses reuse",LabCryptographicEvidenceV3.collect(p,trust,clock,
                LabEvidenceSignerFixture.remote(directory,Purpose.IDENTITY),LabEvidenceSignerFixture.remote(directory,Purpose.MANIFEST),
                LabEvidenceSignerFixture.remote(directory,Purpose.INDEPENDENT_DECISION)).isEmpty());
            rejects("PERMIT channel forbidden",()->LabEvidenceSignerFixture.roleDirectory(directory,Purpose.PERMIT));
        }
    }

    /** Independent test-only encoder of the existing Backend envelope contract. */
    private static byte[] backendBytes(ChatExecutionPermitVerifier.Envelope e, Purpose purpose,
                                       String keyId, UUID nonce) throws IOException {
        var b = e.binding();
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            for (String value : List.of("SAFEAI_CHAT_EXECUTION_PERMIT_CANDIDATE_V1", "CHAT",
                "REDACT_CONTENT", "FULL_CHAT_CONTENT", purpose.name(), keyId)) out.writeUTF(value);
            out.writeLong(nonce.getMostSignificantBits()); out.writeLong(nonce.getLeastSignificantBits());
            for (Instant time : List.of(e.issuedAt(), e.expiresAt())) {
                out.writeLong(time.getEpochSecond()); out.writeInt(time.getNano());
            }
            out.writeLong(e.permitId().getMostSignificantBits()); out.writeLong(e.permitId().getLeastSignificantBits());
            for (Instant time : List.of(e.issuedAt(), e.expiresAt())) {
                out.writeLong(time.getEpochSecond()); out.writeInt(time.getNano());
            }
            for (UUID id : List.of(b.requestId(), b.organizationId(), b.ownerId(), b.chatId(),
                b.reviewerId(), b.executionApproverId(), b.identityProofRef(), b.manifestRef(), b.decisionRef())) {
                out.writeLong(id.getMostSignificantBits()); out.writeLong(id.getLeastSignificantBits());
            }
            for (long version : new long[]{b.caseVersion(), b.resourceVersion(), b.reviewVersion(),
                b.ownerTokenVersion(), b.reviewerTokenVersion(), b.approverTokenVersion(),
                b.organizationAuthVersion(), b.policyVersion(), b.authorityEpoch(), b.allHoldsEpoch()}) {
                out.writeLong(version);
            }
            out.writeUTF(b.intakeDigest()); out.writeUTF(b.manifestDigest());
        }
        return buffer.toByteArray();
    }

    /** Test the real Backend verifier, with positive control and unchanged keys/windows. */
    private static void backendDomainBoundary(Fixture f, LabSourceEvidenceV3.Prepared p, Bundle bundle) throws Exception {
        var envelope = new ChatExecutionPermitVerifier.Envelope(p.intent().permitId(), p.intent().state().binding(),
            bundle.proofs().getFirst().statement().issuedAt(), bundle.proofs().getFirst().statement().expiresAt());
        var keys = f.snapshot.keys().stream().map(k -> new ChatExecutionPermitVerifier.TrustedKey(k.purpose(),
            k.keyId(), f.keys.get(k.purpose()).getPublic(), k.validFrom(), k.validUntil(), k.revoked())).toList();
        var verifier = new ChatExecutionPermitVerifier(keys, f.clock);
        var genuine = new ArrayList<ChatExecutionPermitVerifier.Proof>();
        for (var purpose : Purpose.values()) {
            String keyId = f.snapshot.keys().stream().filter(k -> k.purpose() == purpose).findFirst().orElseThrow().keyId();
            UUID nonce = UUID.randomUUID();
            genuine.add(new ChatExecutionPermitVerifier.Proof(purpose, keyId, nonce, envelope.issuedAt(),
                envelope.expiresAt(), sign(f.keys.get(purpose), backendBytes(envelope, purpose, keyId, nonce))));
        }
        check("Backend domain positive control (envelope only)", verifier.verify(envelope, genuine, envelope.binding())
            == ChatExecutionPermitVerifier.Result.VERIFIED_ENVELOPE_ONLY);
        var all = new ArrayList<>(genuine);
        for (int i = 0; i < ROLES.size(); i++) {
            var original = genuine.get(i);
            var transplant = new ChatExecutionPermitVerifier.Proof(original.purpose(), original.keyId(), original.nonce(),
                original.issuedAt(), original.expiresAt(), bundle.proofs().get(i).signatureHex());
            var one = new ArrayList<>(genuine);
            one.set(i, transplant);
            all.set(i, transplant);
            check("Backend rejects transplanted lab signature " + original.purpose(),
                verifier.verify(envelope, one, envelope.binding()) == ChatExecutionPermitVerifier.Result.DENIED);
            check("lab rejects transplanted Backend signature " + original.purpose(),
                !f.verify(p, replace(bundle, i, new Proof(bundle.proofs().get(i).statement(), original.signature()))));
        }
        check("Backend rejects all lab signatures even with genuine test PERMIT signature",
            verifier.verify(envelope, all, envelope.binding()) == ChatExecutionPermitVerifier.Result.DENIED);
        check("Backend rejects missing PERMIT", verifier.verify(envelope, genuine.subList(0, 3), envelope.binding())
            == ChatExecutionPermitVerifier.Result.DENIED);
    }

    static int runChecks() throws Exception {
        checks = 0;
        var f = new Fixture();
        var p = f.prepared();
        int beforeReads = f.reads.get(), beforePins = f.pinReads.get();
        var bundle = f.collect(p, f.trust).orElseThrow();
        check("strict candidate produces three proofs", bundle.proofs().size()==3 && f.signs.get()==3);
        check("three independent trust reads around signing", f.reads.get()-beforeReads==3 && f.pinReads.get()-beforePins==6);
        check("purpose order excludes permit", bundle.proofs().stream().map(x->x.statement().purpose()).toList().equals(ROLES));
        check("all statements commit exact candidate bytes", bundle.proofs().stream().allMatch(x->x.statement().candidateDigest().equals(bundle.proofs().getFirst().statement().candidateDigest()))
            && sha(p.bytes()).equals(bundle.proofs().getFirst().statement().candidateDigest()));
        check("proof lifetime not extended", bundle.proofs().stream().allMatch(x->x.statement().expiresAt().equals(p.expiresAt())));
        check("distinct proof references", bundle.proofs().stream().map(x->x.statement().reference()).distinct().count()==3);
        check("distinct proof keys", bundle.proofs().stream().map(x->x.statement().keyId()).distinct().count()==3);
        int signCount=f.signs.get();
        check("public only verification", f.verify(p,bundle) && f.signs.get()==signCount);
        check("repeat verification is non-executable", f.verify(p,bundle) && f.signs.get()==signCount);
        var first=bundle.proofs().getFirst();
        var statement=first.statement();
        try (var in=new DataInputStream(new ByteArrayInputStream(statement.bytes()))) {
            check("lab-only canonical signature domain", in.readUTF().equals("SAFEAI_LAB_SOURCE_EVIDENCE_V3_SIGNED_COMMITMENT_V1"));
        }
        check("canonical decode roundtrip",Statement.decode(statement.bytes()).equals(statement));
        var vector=new Statement(Purpose.IDENTITY,"identity-vector",new UUID(0,1),new UUID(0,2),
            new ExternalPin(new UUID(0,3),4,"a".repeat(64)),"b".repeat(64),"0".repeat(64),
            Instant.ofEpochSecond(100,123),Instant.ofEpochSecond(101,456));
        check("cross-language canonical statement golden vector",sha(vector.bytes()).equals("c7e0c97e168930168ae5b05b0374bf2876bfc243a35861726c70162f4430ae3f"));
        transportDenies("null transport",null);
        transportDenies("empty transport",new byte[0]);
        transportDenies("oversize transport",new byte[LabCryptographicEvidenceV3.MAX_STATEMENT_BYTES+1]);
        transportDenies("truncated transport",Arrays.copyOf(statement.bytes(),statement.bytes().length-1));
        transportDenies("trailing transport data",Arrays.copyOf(statement.bytes(),statement.bytes().length+1));
        byte[] wrongDomain=statement.bytes(); wrongDomain[2]^=1;
        transportDenies("wrong transport domain",wrongDomain);
        byte[] invalidNanos=statement.bytes(); Arrays.fill(invalidNanos,invalidNanos.length-4,invalidNanos.length,(byte)0xff);
        transportDenies("noncanonical nanos",invalidNanos);
        byte[] changed=statement.bytes(); changed[0]^=1;
        check("statement bytes defensive and deterministic", Arrays.equals(statement.bytes(),first.statement().bytes()) && !Arrays.equals(changed,statement.bytes()));
        var mutable=new ArrayList<>(bundle.proofs()); var frozen=new Bundle(mutable); mutable.clear();
        check("bundle copies inputs", frozen.proofs().size()==3);
        boolean immutable=false; try { frozen.proofs().clear(); } catch (UnsupportedOperationException expected) { immutable=true; }
        check("bundle list immutable", immutable);
        for (int i=0;i<3;i++) {
            var proof=bundle.proofs().get(i);
            var s=proof.statement();
            check("bad signature "+i, !f.verify(p,replace(bundle,i,new Proof(s,flip(proof.signatureHex())))));
            check("foreign key "+i, !f.verify(p,replace(bundle,i,new Proof(s,sign(f.foreign,s.bytes())))));
            check("permit key cannot sign "+i, !f.verify(p,replace(bundle,i,new Proof(s,sign(f.keys.get(Purpose.PERMIT),s.bytes())))));
            check("wrong domain signature "+i, !f.verify(p,replace(bundle,i,new Proof(s,sign(f.keys.get(s.purpose()),p.bytes())))));
            for (int field=0;field<11;field++) {
                var altered=mutate(s,field);
                check("resigned field mutation "+i+"/"+field, !f.verify(p,replace(bundle,i,new Proof(altered,sign(f.keys.get(s.purpose()),altered.bytes())))));
            }
        }
        check("missing proof", !f.verify(p,new Bundle(bundle.proofs().subList(0,2))));
        check("empty proof set", !f.verify(p,new Bundle(List.of())));
        check("duplicate identity proof", !f.verify(p,replace(bundle,1,first)));
        check("swapped proof order", !f.verify(p,new Bundle(List.of(bundle.proofs().get(1),first,bundle.proofs().get(2)))));
        rejects("no fourth proof", ()->new Bundle(List.of(first,first,first,first)));
        rejects("null proof list", ()->new Bundle(null));
        rejects("null signature", ()->new Proof(statement,null));
        rejects("noncanonical signature", ()->new Proof(statement,"A".repeat(128)));
        rejects("truncated signature", ()->new Proof(statement,"00"));
        rejects("no permit statement", ()->new Statement(Purpose.PERMIT,statement.keyId(),statement.operation(),statement.reference(),statement.pin(),statement.candidateDigest(),statement.priorDigest(),statement.issuedAt(),statement.expiresAt()));
        rejects("invalid key ID", ()->new Statement(statement.purpose(),"a b",statement.operation(),statement.reference(),statement.pin(),statement.candidateDigest(),statement.priorDigest(),statement.issuedAt(),statement.expiresAt()));
        rejects("nil operation", ()->new Statement(statement.purpose(),statement.keyId(),new UUID(0,0),statement.reference(),statement.pin(),statement.candidateDigest(),statement.priorDigest(),statement.issuedAt(),statement.expiresAt()));
        rejects("nil reference", ()->new Statement(statement.purpose(),statement.keyId(),statement.operation(),new UUID(0,0),statement.pin(),statement.candidateDigest(),statement.priorDigest(),statement.issuedAt(),statement.expiresAt()));
        rejects("invalid candidate digest", ()->new Statement(statement.purpose(),statement.keyId(),statement.operation(),statement.reference(),statement.pin(),"bad",statement.priorDigest(),statement.issuedAt(),statement.expiresAt()));
        rejects("invalid link digest", ()->new Statement(statement.purpose(),statement.keyId(),statement.operation(),statement.reference(),statement.pin(),statement.candidateDigest(),"bad",statement.issuedAt(),statement.expiresAt()));
        rejects("empty window", ()->new Statement(statement.purpose(),statement.keyId(),statement.operation(),statement.reference(),statement.pin(),statement.candidateDigest(),statement.priorDigest(),statement.issuedAt(),statement.issuedAt()));
        check("null prepared denied", !f.verify(null,bundle) && f.collect(null,f.trust).isEmpty());
        check("null bundle denied", !f.verify(p,null));
        var legacy=f.data.prepare((r,o)->Optional.of(f.data.observation)).orElseThrow();
        check("legacy synthetic path cannot be signed", f.collect(legacy,f.trust).isEmpty() && !f.verify(legacy,bundle));
        var changedIntent = new LabCandidateHandoff.Intent(UUID.randomUUID(),f.intent.permitId(),f.intent.state(),f.intent.createdAt(),f.intent.expiresAt());
        var other=f.prepared(changedIntent,OWNER,APPROVER);
        check("different intent cannot reuse evidence", !f.verify(other,bundle));
        var otherReceipt=f.prepared(f.intent,UUID.randomUUID(),UUID.randomUUID());
        check("different receipt events cannot reuse evidence", !f.verify(otherReceipt,bundle));
        var later=f.prepared(); // same deterministic fixture is not a real replay check
        check("same exact immutable candidate re-verifies", Arrays.equals(later.bytes(),p.bytes()) && f.verify(later,bundle));
        for (Purpose role : Purpose.values()) {
            var revoked=f.changed(role,true);
            var reader=f.reader(()->f.signed(revoked),()->pinBytes(pin(revoked)));
            check("revoked trust purpose "+role, !LabCryptographicEvidenceV3.verify(p,bundle,reader,f.clock) && f.collect(p,reader).isEmpty());
        }
        var rotated=f.changed(Purpose.IDENTITY,false);
        var rotation=f.reader(()->f.signed(rotated),()->pinBytes(pin(rotated)));
        check("valid rotated snapshot invalidates previous commitment", rotation.read().isPresent() && !LabCryptographicEvidenceV3.verify(p,bundle,rotation,f.clock));
        var stale=f.reader(()->f.signed,()->pinBytes(pin(rotated)));
        check("stale signed trust denied", f.collect(p,stale).isEmpty() && !LabCryptographicEvidenceV3.verify(p,bundle,stale,f.clock));
        var unavailable=f.reader(()->{throw new IOException("snapshot unavailable");},()->pinBytes(f.pin));
        check("unavailable snapshot", f.collect(p,unavailable).isEmpty() && !LabCryptographicEvidenceV3.verify(p,bundle,unavailable,f.clock));
        var noPin=f.reader(()->f.signed,()->{throw new IOException("pin unavailable");});
        check("unavailable pin", f.collect(p,noPin).isEmpty() && !LabCryptographicEvidenceV3.verify(p,bundle,noPin,f.clock));
        var badRootSig=f.signed.clone(); badRootSig[badRootSig.length-1]^=1;
        var invalidTrust=f.reader(()->badRootSig,()->pinBytes(f.pin));
        check("corrupted root signature", f.collect(p,invalidTrust).isEmpty() && !LabCryptographicEvidenceV3.verify(p,bundle,invalidTrust,f.clock));
        var counter=new AtomicInteger();
        var drift=f.reader(()->counter.incrementAndGet()==1 ? f.signed : f.signed(rotated),
            ()->pinBytes(counter.get()>=2 ? pin(rotated) : f.pin));
        check("pin drift during final verification", !LabCryptographicEvidenceV3.verify(p,bundle,drift,f.clock));
        for (int i=0;i<3;i++) {
            for (int fault=0;fault<4;fault++) {
                final int mode=fault;
                var calls=new AtomicInteger();
                var signers=new ArrayList<Signer>();
                for (int j=0;j<3;j++) {
                    var role=ROLES.get(j);
                    boolean broken=i==j;
                    signers.add(s->{
                        calls.incrementAndGet();
                        if (!broken) return sign(f.keys.get(role),s.bytes());
                        if (mode==0) throw new IOException("signer unavailable");
                        if (mode==1) return null;
                        if (mode==2) return sign(f.foreign,s.bytes());
                        throw new InterruptedException("signer interrupted");
                    });
                }
                boolean denied;
                boolean interrupted;
                try {
                    denied=LabCryptographicEvidenceV3.collect(p,f.trust,f.clock,signers.get(0),signers.get(1),signers.get(2)).isEmpty();
                } finally {
                    interrupted=Thread.interrupted();
                }
                check("signer fails closed "+i+"/"+fault,denied && calls.get()==i+1 && interrupted==(fault==3));
            }
        }
        check("null signer denied", LabCryptographicEvidenceV3.collect(p,f.trust,f.clock,null,f.signer(Purpose.MANIFEST),f.signer(Purpose.INDEPENDENT_DECISION)).isEmpty());
        var calls=new AtomicInteger();
        var expiry=LabCryptographicEvidenceV3.collect(p,f.trust,f.clock,s->{calls.incrementAndGet();f.clock.now=p.expiresAt();return sign(f.keys.get(Purpose.IDENTITY),s.bytes());},f.signer(Purpose.MANIFEST),f.signer(Purpose.INDEPENDENT_DECISION));
        check("expiry during signing denies remaining signers",expiry.isEmpty() && calls.get()==1);
        check("expiry equality denies verify and collect",!f.verify(p,bundle) && f.collect(p,f.trust).isEmpty());
        f.clock.now=NOW.minusNanos(1);
        check("rollback before candidate issue", !f.verify(p,bundle) && f.collect(p,f.trust).isEmpty());
        f.clock.now=NOW;
        var rollback=LabCryptographicEvidenceV3.collect(p,f.trust,f.clock,s->{f.clock.now=NOW.minusNanos(1);return sign(f.keys.get(Purpose.IDENTITY),s.bytes());},f.signer(Purpose.MANIFEST),f.signer(Purpose.INDEPENDENT_DECISION));
        check("rollback during signer", rollback.isEmpty());
        f.clock.now=NOW;
        var shortWindow=new Fixture(NOW.plusSeconds(2));
        var shortPrepared=shortWindow.prepared();
        var shortBundle=shortWindow.collect(shortPrepared,shortWindow.trust).orElseThrow();
        check("short trust window bounds signed evidence",shortBundle.proofs().getFirst().statement().expiresAt().equals(NOW.plusSeconds(2)));
        shortWindow.clock.now=NOW.plusSeconds(2);
        check("short trust expiry denies evidence",!shortWindow.verify(shortPrepared,shortBundle));
        check("no cached denial bypass",f.verify(p,bundle));
        f.clock.now=NOW.plusSeconds(1);
        var laterBundle=f.collect(p,f.trust).orElseThrow();
        check("later genuine bundle remains within original deadline",f.verify(p,laterBundle)
            && laterBundle.proofs().getFirst().statement().expiresAt().equals(p.expiresAt()));
        check("cross-bundle splice denied despite valid component signature",!f.verify(p,replace(bundle,1,laterBundle.proofs().get(1))));
        f.clock.now=NOW;
        check("future signed window denied",!f.verify(p,laterBundle));
        backendDomainBoundary(f, p, bundle);
        externalRoundtrip();
        System.out.println("CRYPTOGRAPHIC EVIDENCE V3 JAVA PASS: "+checks+" checks; real Ed25519; strict lab commitments; no PERMIT");
        return checks;
    }

    public static void main(String[] args) throws Exception { runChecks(); }
}
