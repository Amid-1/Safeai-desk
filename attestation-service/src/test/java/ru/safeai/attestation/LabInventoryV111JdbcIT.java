package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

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

/** Disposable two-database acceptance. Trust is root-signed; OIDC events are explicitly synthetic. */
final class LabInventoryV111JdbcIT {
    private static final Clock CLOCK = Clock.systemUTC();
    private LabInventoryV111JdbcIT() { }
    private static void require(boolean value, String why) {
        if (!value) throw new AssertionError(why);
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
        require(args.length==1, "Disposable fixture required");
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
        var jdbc=new JdbcPersistentIntentLab(author,verifier);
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
        for (int index : List.of(0,1,2,4,5,6,7,3)) {
            String mode = switch (index) {
                case 0 -> "valid";
                case 1 -> "wrong-manifest";
                case 2 -> "login-denied";
                case 3 -> "post-consumption-hold";
                case 4 -> "trust-invalid-signature";
                case 5 -> "trust-stale-snapshot";
                case 6 -> "trust-pre-consumption-rotation";
                case 7 -> "trust-post-consumption-rotation";
                default -> throw new AssertionError("Unexpected fixture case");
            };
            // Reset only the disposable test files between independent operations.
            Files.copy(snapshots.resolve("initial.bin"), snapshot, StandardCopyOption.REPLACE_EXISTING);
            Files.copy(pins.resolve("initial.txt"), pin, StandardCopyOption.REPLACE_EXISTING);
            var initial = trust.read().orElseThrow().pin();
            require(initial.revision() == number(trustConfig,"revision")
                && initial.snapshotSha256().equals(trustConfig.getProperty("digest")), "Initial public pin mismatch");
            long base=50000+100L*index;
            var b=new Binding(uuid(p,"request"),org,owner,uuid(p,"chat"),uuid(p,"reviewer"),approver,
                number(p,"caseVersion"),number(p,"resourceVersion"),number(p,"reviewVersion"),number(p,"ownerTokenVersion"),
                number(p,"reviewerTokenVersion"),number(p,"approverTokenVersion"),number(p,"orgVersion"),number(p,"policyVersion"),
                number(p,"authorityEpoch"),number(p,"allHoldsEpoch"),p.getProperty("intakeDigest"),
                mode.equals("wrong-manifest")?hash(base):p.getProperty("manifestDigest"),id(base+4),uuid(p,"manifestRef"),id(base+5));
            var state=new LabCandidateHandoff.State(b,pair,number(p,"holdRevision"),uuid(p,"grant"),number(p,"grantRevision"),
                Instant.parse(p.getProperty("grantExpires")),initial.deploymentId(),initial.revision(),initial.snapshotSha256());
            Instant created=CLOCK.instant().truncatedTo(ChronoUnit.SECONDS);
            var intent=new LabCandidateHandoff.Intent(id(base),id(base+1),state,created,created.plusSeconds(120));
            require(jdbc.register(intent),"Intent registration failed");
            UUID oe=id(base+2), ae=id(base+3);
            event(verifier,intent,oe,"OWNER",id(411),base+10);
            event(verifier,intent,ae,"APPROVER",id(421),base+12);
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
                if (mode.equals("post-consumption-hold") && read==3) {
                    // A separate privileged fixture process applies a real Backend hold.
                    // It never receives credentials for the Attestation database.
                    Files.createFile(fixture.resolveSibling("mutate-ready"));
                    long deadline=System.nanoTime()+5_000_000_000L;
                    while (!Files.exists(fixture.resolveSibling("mutate-done"))) {
                        if (System.nanoTime()>=deadline) throw new IllegalStateException("Hold fixture timed out");
                        Thread.sleep(20);
                    }
                }
                return (mode.equals("login-denied")?unavailable:inventory).observe(request,organization);
            };
            var result=LabSourceEvidenceV3.prepareTrusted(intent,oe,ae,registry,authority::observe,
                trust,observed,jdbc,CLOCK);
            require(result.isPresent()==mode.equals("valid"),"Unexpected diagnostic result: "+mode);
            if (mode.equals("valid")) {
                require(reads.get()==4,"Expected four real inventory observations");
                require(result.orElseThrow().bytes().length>0,"Missing diagnostic bytes");
                var replay=LabSourceEvidenceV3.prepareTrusted(intent,oe,ae,registry,authority::observe,
                    trust,inventory::observe,jdbc,CLOCK);
                require(replay.isEmpty(),"Replay returned candidate");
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
