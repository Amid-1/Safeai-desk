package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Purpose;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Disposable two-database acceptance. Trust is root-signed; OIDC events are explicitly synthetic. */
final class LabInventoryV111JdbcIT {
    private static final Clock CLOCK = Clock.systemUTC();
    private LabInventoryV111JdbcIT() { }
    private static void require(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }
    /** Bounded asynchronous file handshake with the separate mutation fixture. */
    private static void awaitFixture(Path fixture, String readyName, String doneName) throws Exception {
        Path done=fixture.resolveSibling(doneName);
        Files.createFile(fixture.resolveSibling(readyName));
        var completed=new CompletableFuture<Void>();
        try (var scheduler=Executors.newSingleThreadScheduledExecutor()) {
            var task=scheduler.scheduleWithFixedDelay(()-> {
                try {
                    if (Files.exists(done)) completed.complete(null);
                } catch (RuntimeException failure) {
                    completed.completeExceptionally(failure);
                }
            },0,20,TimeUnit.MILLISECONDS);
            try {
                completed.get(5,TimeUnit.SECONDS);
            } catch (TimeoutException failure) {
                throw new IllegalStateException("Disposable fixture handshake timed out",failure);
            } finally {
                task.cancel(false);
            }
        }
    }

    private static UUID id(long value) { return new UUID(0, value); }
    private static UUID uuid(Properties p, String key) { return UUID.fromString(p.getProperty(key)); }
    private static long number(Properties p, String key) { return Long.parseLong(p.getProperty(key)); }
    private static DataSource source(String url, String db, String role, String env) {
        require(LocalDataSource.database(url).equals(db), "Unexpected disposable database");
        return new LocalDataSource(url, role, System.getenv(env).toCharArray());
    }
    private static String hash(long value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            Long.toString(value).getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }
    private static void event(DataSource verifier, LabCandidateHandoff.Intent intent, UUID event,
                              String actor, UUID subject, long sequence) throws Exception {
        String nonce = hash(sequence), token = hash(sequence+1);
        new JdbcStepUpLab(verifier).start(event, intent.operation(), intent.digest(), intent.state().pair(), actor, nonce);
        // Test-only fixture, deliberately not a claim of JWT/Keycloak acceptance.
        try (var c = verifier.getConnection(); var p = c.prepareStatement(
            "SELECT step_up_lab.record_event(?,?,?,?,date_trunc('second',clock_timestamp()))")) {
            require(c.getAutoCommit(), "Fresh transaction required");
            p.setQueryTimeout(5);
            p.setObject(1,event); p.setObject(2,subject); p.setString(3,nonce); p.setString(4,token);
            try (var r = p.executeQuery()) { require(r.next() && !r.next(), "Event insert failed"); }
        }
    }
    public static void main(String[] args) throws Exception {
        require(args.length==2 && List.of("normal", "crash", "recover", "hold", "full-success",
            "full-pre-sign-denied", "full-post-sign-denied").contains(args[1]),
            "Disposable fixture and phase required");
        String phase=args[1];
        Path fixture=Path.of(args[0]);
        var p=new Properties();
        try (var in=Files.newInputStream(fixture)) { p.load(in); }
        String backend=p.getProperty("backendUrl"), attestation=System.getenv("SAFEAI_V111_ATTESTATION_URL");
        require(LocalDataSource.port(backend)!=LocalDataSource.port(attestation), "Databases must be independent");
        var authority=new ChatExecutionAuthorityReader(source(backend,"safeai_v106_disposable",
            "safeai_erasure_authority_source","SAFEAI_V111_AUTHORITY_PASSWORD"));
        var inventory=new JdbcInventorySource(source(backend,"safeai_v106_disposable",
            "safeai_erasure_inventory_source","SAFEAI_V111_INVENTORY_PASSWORD"));
        var unavailable=new JdbcInventorySource(new LocalDataSource(backend,"safeai_erasure_inventory_source",
            UUID.randomUUID().toString().toCharArray()));
        var registry=new JdbcIdentityRegistry(source(attestation,"safeai_attestation_lab","safeai_idbind_reader","SAFEAI_V111_READER_PASSWORD"));
        var author=source(attestation,"safeai_attestation_lab","safeai_intent_lab","SAFEAI_V111_AUTHOR_PASSWORD");
        var verifier=source(attestation,"safeai_attestation_lab","safeai_stepup_lab","SAFEAI_V111_VERIFIER_PASSWORD");
        var recoveryAttempts=new AtomicInteger();
        DataSource recoveryVerifier=(DataSource) java.lang.reflect.Proxy.newProxyInstance(
            DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class}, (proxy,method,parameters)-> {
                if (method.getName().equals("getConnection") && method.getParameterCount()==0) {
                    recoveryAttempts.incrementAndGet();
                    return verifier.getConnection();
                }
                throw new UnsupportedOperationException("Unexpected recovery fixture call");
            });
        var jdbc=new JdbcPersistentIntentLab(author,phase.equals("recover")?recoveryVerifier:verifier);
        UUID org=uuid(p,"org"), owner=uuid(p,"owner"), approver=uuid(p,"approver");
        var pair=new IdentityBindingService.Pair(
            new IdentityBindingService.Active(new IdentityBindingService.Reference(id(410),IdentityBindingService.LAB_ISSUER,id(411).toString(),1),org,owner),
            new IdentityBindingService.Active(new IdentityBindingService.Reference(id(420),IdentityBindingService.LAB_ISSUER,id(421).toString(),2),org,approver),2);
        require(registry.readPair(id(410),id(420)).orElseThrow().equals(pair),"Registry fixture mismatch");
        // The separate publisher JVM has exited. Only public material is available here.
        var trustConfig = new Properties();
        var directory = fixture.getParent();
        try (var in = Files.newInputStream(directory.resolve("trust.properties"))) { trustConfig.load(in); }
        var snapshots = directory.resolve("trust-snapshots");
        var pins = directory.resolve("trust-pins");
        var snapshot = snapshots.resolve("current.bin");
        var pin = pins.resolve("current.txt");
        var trust = IndependentTrustReader.files(uuid(trustConfig,"deployment"), trustConfig.getProperty("root"),
            trustConfig.getProperty("fingerprint"), snapshot, pin, CLOCK);
        // Hold remains last because it changes the Backend fixture permanently.
        for (int index : switch (phase) {
            case "normal" -> List.of(0,1,2,4,5,6,7,9);
            case "crash", "recover" -> List.of(8);
            case "hold" -> List.of(3);
            case "full-success" -> List.of(10);
            case "full-pre-sign-denied" -> List.of(11);
            case "full-post-sign-denied" -> List.of(12);
            default -> throw new AssertionError("Unexpected phase");
        }) {
            String mode = switch (index) {
                case 0 -> "valid";
                case 1 -> "wrong-manifest";
                case 2 -> "login-denied";
                case 3 -> "post-consumption-hold";
                case 4 -> "trust-invalid-signature";
                case 5 -> "trust-stale-snapshot";
                case 6 -> "trust-pre-consumption-rotation";
                case 7 -> "trust-post-consumption-rotation";
                case 8 -> "crash-recovery";
                case 9 -> "concurrent-replay";
                case 10,11,12 -> phase;
                default -> throw new AssertionError("Unexpected fixture case");
            };
            // Reset only the disposable test files between independent operations.
            Files.copy(snapshots.resolve("initial.bin"), snapshot, StandardCopyOption.REPLACE_EXISTING);
            Files.copy(pins.resolve("initial.txt"), pin, StandardCopyOption.REPLACE_EXISTING);
            var initial = trust.read().orElseThrow().pin();
            require(initial.revision() == number(trustConfig,"revision")
                && initial.snapshotSha256().equals(trustConfig.getProperty("digest")), "Initial public pin mismatch");
            long base=50000+100L*index;
            boolean full = index >= 10;
            UUID manifestRef = full ? id(base+6) : uuid(p,"manifestRef");
            String manifestDigest = p.getProperty("manifestDigest");
            if (full) {
                var actual = inventory.observe(uuid(p,"request"),org).orElseThrow();
                require(actual.manifest(uuid(p,"manifestRef")).digest().equals(manifestDigest),
                    "Original Backend inventory fixture changed");
                // Fresh correlation ID; recompute the full manifest from real inventory.
                manifestDigest = actual.manifest(manifestRef).digest();
            }
            var b=new Binding(uuid(p,"request"),org,owner,uuid(p,"chat"),uuid(p,"reviewer"),approver,
                number(p,"caseVersion"),number(p,"resourceVersion"),number(p,"reviewVersion"),number(p,"ownerTokenVersion"),
                number(p,"reviewerTokenVersion"),number(p,"approverTokenVersion"),number(p,"orgVersion"),number(p,"policyVersion"),
                number(p,"authorityEpoch"),number(p,"allHoldsEpoch"),p.getProperty("intakeDigest"),
                mode.equals("wrong-manifest")?hash(base):manifestDigest,id(base+4),manifestRef,id(base+5));
            var state=new LabCandidateHandoff.State(b,pair,number(p,"holdRevision"),uuid(p,"grant"),number(p,"grantRevision"),
                Instant.parse(p.getProperty("grantExpires")),initial.deploymentId(),initial.revision(),initial.snapshotSha256());
            var crashRecord=directory.resolve("crash-intent.txt");
            boolean recovering=phase.equals("recover");
            Instant created=recovering ? Instant.parse(Files.readAllLines(crashRecord).getFirst())
                : CLOCK.instant().truncatedTo(ChronoUnit.SECONDS);
            var intent=new LabCandidateHandoff.Intent(id(base),id(base+1),state,created,created.plusSeconds(120));
            UUID oe=id(base+2), ae=id(base+3);
            if (recovering) {
                require(Files.readAllLines(crashRecord).equals(List.of(created.toString(),intent.digest())),
                    "Restart must use the exact original intent");
                require(CLOCK.instant().isBefore(intent.expiresAt()), "Recovery must precede intent expiry");
            } else {
                require(jdbc.register(intent),"Intent registration failed");
                event(verifier,intent,oe,"OWNER",id(411),base+10);
                event(verifier,intent,ae,"APPROVER",id(421),base+12);
                if (phase.equals("crash")) {
                    Files.write(crashRecord,List.of(created.toString(),intent.digest()),
                        java.nio.file.StandardOpenOption.CREATE_NEW);
                }
            }
            // The independent publisher pins this exact intent before consumption.
            String liveAnchor = full ? LabLiveWitnessIT.receiveAnchor() : null;
            if (index==0) {
                // Snapshot after registration and both events, before consumption.
                // Register the watcher before publishing readiness to avoid a lost signal.
                try (var watch=directory.getFileSystem().newWatchService()) {
                    directory.register(watch,java.nio.file.StandardWatchEventKinds.ENTRY_CREATE);
                    Files.createFile(directory.resolve("backup-ready"));
                    long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(45);
                    while (!Files.exists(directory.resolve("backup-done"))) {
                        long remaining=deadline-System.nanoTime();
                        require(remaining>0,"Pre-consumption backup timed out");
                        var key=watch.poll(remaining,java.util.concurrent.TimeUnit.NANOSECONDS);
                        require(key!=null,"Pre-consumption backup timed out");
                        key.pollEvents();
                        require(key.reset(),"Backup watcher invalidated");
                    }
                }
            }
            if (index == 4) {
                byte[] forged = Files.readAllBytes(snapshot);
                forged[forged.length - 1] ^= 1;
                Files.write(snapshot, forged);
            } else if (index == 5) {
                Files.copy(pins.resolve("rotated.txt"), pin, StandardCopyOption.REPLACE_EXISTING);
            }
            var reads=new AtomicInteger();
            LabSourceEvidenceV3.InventorySource observed=(request,organization)-> {
                int read=reads.incrementAndGet();
                if ((index == 6 && read == 2) || (index == 7 && read == 3)) {
                    Files.copy(snapshots.resolve("rotated.bin"), snapshot, StandardCopyOption.REPLACE_EXISTING);
                    Files.copy(pins.resolve("rotated.txt"), pin, StandardCopyOption.REPLACE_EXISTING);
                    // Positive control: this really is an authentic new generation,
                    // not merely an unreadable or malformed source.
                    require(trust.read().orElseThrow().pin().revision() == 2, "Invalid rotation fixture");
                }
                if (phase.equals("crash") && read==3) {
                    // Read 3 happens only after consumeReceipt returned and JDBC resources closed.
                    // Deliberately terminate before post-consumption verification or candidate return.
                    System.out.println("V111 CRASH AFTER COMMIT: "+intent.digest());
                    System.out.flush();
                    Runtime.getRuntime().halt(73);
                }
                if (mode.equals("post-consumption-hold") && read==3) {
                    // A separate privileged fixture process applies a real Backend hold.
                    // It never receives credentials for the Attestation database.
                    awaitFixture(fixture,"mutate-ready","mutate-done");
                }
                return (mode.equals("login-denied")?unavailable:inventory).observe(request,organization);
            };
            if (index==9) {
                // Two independent attempts share only immutable intent and source configuration.
                // Both must reach the second pre-consumption inventory read before either continues.
                var ready=new CountDownLatch(2);
                var go=new CountDownLatch(1);
                try (var pool=Executors.newFixedThreadPool(2)) {
                    java.util.concurrent.Callable<Boolean> attempt=()-> {
                        var localReads=new AtomicInteger();
                        LabSourceEvidenceV3.InventorySource barrier=(request,organization)-> {
                            var actual=inventory.observe(request,organization);
                            if (localReads.incrementAndGet()==2) {
                                ready.countDown();
                                require(go.await(5,TimeUnit.SECONDS), "Replay barrier timed out");
                            }
                            return actual;
                        };
                        return LabSourceEvidenceV3.prepareTrusted(intent,oe,ae,registry,authority::observe,
                            trust,barrier,jdbc,CLOCK).isPresent();
                    };
                    var first=pool.submit(attempt);
                    var second=pool.submit(attempt);
                    try {
                        require(ready.await(5,TimeUnit.SECONDS), "Both replay attempts must be ready");
                        go.countDown();
                        require((first.get(20,TimeUnit.SECONDS)?1:0)+(second.get(20,TimeUnit.SECONDS)?1:0)==1,
                            "Exactly one concurrent candidate required");
                    } finally {
                        go.countDown();
                        pool.shutdownNow();
                        require(pool.awaitTermination(20,TimeUnit.SECONDS), "Replay workers did not terminate");
                    }
                }
                System.out.println("V111 TWO DB CASE PASS: "+mode+" "+intent.digest());
                continue;
            }
            var result=LabSourceEvidenceV3.prepareTrusted(intent,oe,ae,registry,authority::observe,
                trust,observed,jdbc,CLOCK);
            require(!phase.equals("crash"), "Crash injection did not reach committed receipt");
            require(result.isPresent()==(mode.equals("valid") || full),"Unexpected diagnostic result: "+mode);
            if (full) {
                var prepared = result.orElseThrow();
                require(reads.get()==4, "Expected four real inventory observations");
                var signed = LabCryptographicEvidenceV3.collect(prepared,trust,CLOCK,
                    LabEvidenceSignerFixture.remote(directory,Purpose.IDENTITY),
                    LabEvidenceSignerFixture.remote(directory,Purpose.MANIFEST),
                    LabEvidenceSignerFixture.remote(directory,Purpose.INDEPENDENT_DECISION)).orElseThrow();
                var semantic = LabTrustedSemanticEvidence.local(attestation,
                    System.getenv("SAFEAI_V111_RECEIPT_PASSWORD").toCharArray(),backend,
                    System.getenv("SAFEAI_V111_AUTHORITY_PASSWORD").toCharArray(),
                    System.getenv("SAFEAI_V111_INVENTORY_PASSWORD").toCharArray(),
                    uuid(trustConfig,"deployment"),trustConfig.getProperty("root"),
                    trustConfig.getProperty("fingerprint"),snapshot,pin,CLOCK);
                var witness = new LabLiveWitnessIT(directory, liveAnchor, initial, b.manifestDigest(),
                    prepared.receipt().digest(), System.getenv("SAFEAI_FULL_KMS_PIN"), trust);
                LabFullLiveSigningIT.run(mode,attestation,prepared,signed,semantic,CLOCK,witness,()-> {
                    Files.copy(snapshots.resolve("rotated.bin"),snapshot,StandardCopyOption.REPLACE_EXISTING);
                    Files.copy(pins.resolve("rotated.txt"),pin,StandardCopyOption.REPLACE_EXISTING);
                    require(trust.read().orElseThrow().pin().revision()==2,"Invalid authentic trust rotation");
                });
                continue;
            }
            if (mode.equals("valid")) {
                require(reads.get()==4,"Expected four real inventory observations");
                require(result.orElseThrow().bytes().length>0,"Missing diagnostic bytes");
                var prepared=result.orElseThrow();
                // Independent post-consumption gate. No new receipt or signing reservation.
                awaitFixture(fixture,"admission-before","admission-start");
                char[] receiptSecret=System.getenv("SAFEAI_V111_RECEIPT_PASSWORD").toCharArray();
                char[] authoritySecret=System.getenv("SAFEAI_V111_AUTHORITY_PASSWORD").toCharArray();
                char[] inventorySecret=System.getenv("SAFEAI_V111_INVENTORY_PASSWORD").toCharArray();
                var admission=LabIndependentAdmission.local(attestation,receiptSecret,backend,authoritySecret,inventorySecret,CLOCK);
                var admitted=admission.observe(prepared).orElseThrow(()->new AssertionError("Independent admission failed"));
                require(admitted.receipt().receipt().equals(prepared.receipt())
                    && admitted.receipt().identity().equals(pair) && admitted.authority().grantId().equals(state.grantId())
                    && admitted.inventory().manifest(b.manifestRef()).matchesBinding(b)
                    && admitted.deadline().equals(prepared.expiresAt()), "Independent admission mismatch");
                // Actual wrong login to each isolated Backend source, not a mock denial.
                require(LabIndependentAdmission.local(attestation,receiptSecret,backend,inventorySecret,authoritySecret,CLOCK)
                    .observe(prepared).isEmpty(), "Swapped Backend credentials accepted");
                require(LabIndependentAdmission.local(attestation,receiptSecret,backend,authoritySecret,
                    UUID.randomUUID().toString().toCharArray(),CLOCK).observe(prepared).isEmpty(), "Wrong inventory credential accepted");
                require(admission.observe(prepared).isPresent(), "Fresh admission after negative probes failed");
                var signed=LabCryptographicEvidenceV3.collect(prepared,trust,CLOCK,
                    LabEvidenceSignerFixture.remote(directory,Purpose.IDENTITY),
                    LabEvidenceSignerFixture.remote(directory,Purpose.MANIFEST),
                    LabEvidenceSignerFixture.remote(directory,Purpose.INDEPENDENT_DECISION)).orElseThrow();
                require(LabCryptographicEvidenceV3.verify(prepared,signed,trust,CLOCK),"Signed commitment did not verify");
                // Reuse the exact receipt and change only a signature. The cryptographic
                // gate, not a failed SQL query, must reject the damaged proof.
                var proofs=new java.util.ArrayList<>(signed.proofs());
                var first=proofs.getFirst();
                String damaged=(first.signatureHex().startsWith("0")?"1":"0")+first.signatureHex().substring(1);
                proofs.set(0,new LabCryptographicEvidenceV3.Proof(first.statement(),damaged));
                var tampered = new LabCryptographicEvidenceV3.Bundle(proofs);
                require(!LabCryptographicEvidenceV3.verify(prepared,tampered,trust,CLOCK),
                    "Tampered commitment verified");

                // Semantic admission of the exact signed lab bundle, with real JDBC
                // and separately provisioned public trust. No signer callback here.
                var semantic = LabTrustedSemanticEvidence.local(attestation, receiptSecret, backend, authoritySecret,
                    inventorySecret, uuid(trustConfig,"deployment"), trustConfig.getProperty("root"),
                    trustConfig.getProperty("fingerprint"), snapshot, pin, CLOCK);
                require(semantic.verify(prepared,tampered).isEmpty(), "Tampered semantic evidence accepted");
                var wrongSemantic = LabTrustedSemanticEvidence.local(attestation, receiptSecret, backend, inventorySecret,
                    authoritySecret, uuid(trustConfig,"deployment"), trustConfig.getProperty("root"),
                    trustConfig.getProperty("fingerprint"), snapshot, pin, CLOCK);
                require(wrongSemantic.verify(prepared,signed).isEmpty(), "Signed evidence bypassed independent source login");
                var semanticResult = semantic.verify(prepared,signed).orElseThrow(
                    () -> new AssertionError("Trusted semantic evidence failed"));
                require(semanticResult.prepared()==prepared && semanticResult.bundle()==signed
                    && !semanticResult.deadline().isAfter(prepared.expiresAt())
                    && !semanticResult.deadline().isAfter(signed.proofs().getFirst().statement().expiresAt())
                    && semanticResult.window().deadline().equals(semanticResult.deadline()),
                    "Semantic evidence changed registered attempt or deadline");
                // The signature is a test-only challenge, never a PERMIT or a journal mutation.
                var gate = new LabSigningRevalidation(semantic, prepared, signed, CLOCK, System::nanoTime,
                    semanticResult.deadline());
                var key = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                var signature = java.security.Signature.getInstance("Ed25519");
                byte[] challenge = ("SAFEAI_LAB_REVALIDATION_FIXTURE_V1:" + intent.digest())
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                signature.initSign(key.getPrivate());
                signature.update(challenge);
                require(gate.advance(LabSigningRevalidation.Checkpoint.RESERVATION), "Reservation checkpoint denied");
                require(gate.advance(LabSigningRevalidation.Checkpoint.PRE_SIGN), "Pre-sign checkpoint denied");
                byte[] diagnostic = signature.sign();
                require(gate.advance(LabSigningRevalidation.Checkpoint.POST_SIGN), "Post-sign checkpoint denied");
                signature.initVerify(key.getPublic());
                signature.update(challenge);
                require(signature.verify(diagnostic), "Diagnostic signature invalid");
                require(gate.advance(LabSigningRevalidation.Checkpoint.OUTCOME_CONFIRMATION),
                    "Outcome confirmation checkpoint denied");
                require(!gate.advance(LabSigningRevalidation.Checkpoint.RESERVATION)
                    && !gate.deadline().isAfter(semanticResult.deadline()), "Attempt resumed or deadline extended");
                // Parent verifies all Attestation ledger rows before the success markers and replay.
                awaitFixture(fixture,"admission-after","admission-checked");
                System.out.println("V111 TWO DB ADMISSION PASS: committed V6 receipt; V110 authority; V111 manifest; wrong credentials denied; unchanged ledgers; no PERMIT");
                System.out.println("V111 TWO DB CRYPTO EVIDENCE PASS: 3 isolated signer JVMs; strict receipt binding; tamper denied; no PERMIT");
                System.out.println("V111 TWO DB SEMANTIC EVIDENCE PASS: exact signed commitments; independent V6 V110 V111 and pinned trust; tamper and wrong credential denied; unchanged ledgers; no PERMIT");
                System.out.println("V111 TWO DB REVALIDATION PASS: four fresh checkpoints; lab diagnostic signature; unchanged ledgers; no PERMIT");
                var replay=LabSourceEvidenceV3.prepareTrusted(intent,oe,ae,registry,authority::observe,
                    trust,inventory::observe,jdbc,CLOCK);
                require(replay.isEmpty(),"Replay returned candidate");
            } else if (recovering) {
                require(reads.get()==2 && recoveryAttempts.get()==1,
                    "Restart must attempt consumption exactly once, not fail an earlier source check");
                // Independent explicit negative SQL probe, not an automatic retry.
                try {
                    new JdbcPersistentIntentLab(author,verifier).consumeReceipt(intent,intent.digest(),oe,ae);
                    throw new AssertionError("Database accepted already consumed intent");
                } catch (java.sql.SQLException denied) {
                    require("23505".equals(denied.getSQLState()), "Expected durable uniqueness rejection, not an unrelated failure");
                }
            } else if (mode.equals("post-consumption-hold")) {
                require(reads.get()==3 && Files.exists(fixture.resolveSibling("mutate-done")),"Missing real post-consumption hold");
            } else {
                int expectedReads = index == 6 ? 2 : index == 7 ? 3 : 1;
                require(reads.get()==expectedReads,"Unexpected retry or fallback");
            }
            System.out.println("V111 TWO DB CASE PASS: "+mode+" "+intent.digest());
        }
    }
}
