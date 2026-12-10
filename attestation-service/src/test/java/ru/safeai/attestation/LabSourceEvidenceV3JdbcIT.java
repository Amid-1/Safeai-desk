package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader.Observation;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Only the disposable runner invokes this test. Authority and inventory/trust are synthetic. */
final class LabSourceEvidenceV3JdbcIT {
    private static final Clock CLOCK = Clock.systemUTC();
    private LabSourceEvidenceV3JdbcIT() { }
    private static UUID id(long n) { return new UUID(0,n); }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing disposable test environment");
        return value;
    }
    private static DataSource source(String role, String secret) {
        String url = env("SAFEAI_V3_IT_URL");
        require(LocalDataSource.database(url).equals("safeai_attestation_lab"), "Wrong test database");
        return new LocalDataSource(url, role, env(secret).toCharArray());
    }
    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target,args); }
        catch (InvocationTargetException e) { throw e.getCause(); }
    }
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
    // No JDBC response is fabricated. Faults are injected at the test adapter boundary.
    private static DataSource instrument(DataSource real, String mode, int participants, AtomicInteger opens) {
        var barrier = new CyclicBarrier(participants);
        return proxy(DataSource.class,(obj,method,args) -> {
            if (!method.getName().equals("getConnection") || method.getParameterCount()!=0)
                throw new AssertionError("Unexpected datasource call");
            opens.incrementAndGet();
            if (mode.equals("unavailable")) throw new SQLException("Injected pre-connect failure", "08001");
            try { barrier.await(10,TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new SQLException("Test interrupted",e); }
            catch (Exception e) { throw new SQLException("Test barrier failed",e); }
            var connection=real.getConnection();
            if (mode.equals("nonautocommit")) {
                try { connection.setAutoCommit(false); }
                catch (SQLException e) { connection.close(); throw e; }
            }
            if (!mode.equals("close-fault") && !mode.equals("crash-after-close")) return connection;
            return proxy(Connection.class,(c,m,a) -> {
                Object result=invoke(connection,m,a);
                if (m.getName().equals("close")) {
                    // Intentional process termination in the disposable test JVM only.
                    // The parent process must prove durable state independently.
                    if (mode.equals("crash-after-close")) Runtime.getRuntime().halt(73);
                    throw new SQLException("Injected failure after physical close", "08006");
                }
                return result;
            });
        });
    }
    public static void main(String[] args) throws Exception {
        require(args.length==6,"Expected disposable fixture arguments");
        String mode=args[0];
        long op=Long.parseLong(args[1]), permit=Long.parseLong(args[2]);
        Instant created=Instant.ofEpochSecond(Long.parseLong(args[3]));
        UUID ownerEvent=id(Long.parseLong(args[4])), approverEvent=id(Long.parseLong(args[5]));
        var reader=new JdbcIdentityRegistry(source("safeai_idbind_reader","SAFEAI_V3_IT_READER"));
        var author=source("safeai_intent_lab","SAFEAI_V3_IT_AUTHOR");
        var verifier=source("safeai_stepup_lab","SAFEAI_V3_IT_VERIFIER");
        var org=id(201);
        // The expected pair is fixed by the fixture, NOT learned from the live reader.
        var pair=new IdentityBindingService.Pair(
            new IdentityBindingService.Active(new IdentityBindingService.Reference(id(10),IdentityBindingService.LAB_ISSUER,id(110).toString(),7),org,id(301)),
            new IdentityBindingService.Active(new IdentityBindingService.Reference(id(2),IdentityBindingService.LAB_ISSUER,id(102).toString(),2),org,id(302)),7);
        var b=new Binding(id(1901),org,id(301),id(1902),id(1903),id(302),1,2,3,4,5,6,7,8,9,10,
            "a".repeat(64),"b".repeat(64),id(1904),id(1905),id(1906));
        var state=new LabCandidateHandoff.State(b,pair,1,id(1910),1,created.plusSeconds(600),id(1911),1,"c".repeat(64));
        var intent=new LabCandidateHandoff.Intent(id(op),id(permit),state,created,created.plusSeconds(300));
        if (mode.equals("register")) {
            require(new JdbcPersistentIntentLab(author,verifier).register(intent),"JDBC registration failed");
            System.out.println("REGISTERED "+intent.digest());
            return;
        }
        require(java.util.Set.of("valid","race2","race10","close-fault","unavailable","nonautocommit","drift","swapped","legacy","rollback","crash-after-close","replay-only","login-denied").contains(mode),"Unknown mode");
        int n=mode.equals("race10")?10:mode.equals("race2")?2:1;
        var opens=new AtomicInteger();
        var observations=new AtomicInteger();
        var jdbc=new JdbcPersistentIntentLab(author,instrument(verifier,mode,n,opens));
        IdentityBindingService.Authority authority=(r,o,a)->Optional.of(new Observation(
            b.requestId(),b.organizationId(),b.executionApproverId(),state.grantId(),state.grantRevision(),
            state.grantExpiresAt(),CLOCK.instant(),b.ownerId(),b.reviewerId(),b.chatId(),b.caseVersion(),b.resourceVersion(),b.reviewVersion(),
            state.holdRevision(),b.ownerTokenVersion(),b.reviewerTokenVersion(),b.approverTokenVersion(),b.organizationAuthVersion(),
            b.policyVersion(),b.authorityEpoch(),b.allHoldsEpoch(),b.intakeDigest()));
        LabSourceEvidenceV3.ContextSource context=()->new LabSourceEvidenceV3.Context(b,
            mode.equals("drift") && observations.incrementAndGet()>2?2:1,state.deploymentId(),state.trustRevision(),state.trustDigest());
        var results=new ArrayList<java.util.concurrent.Future<Boolean>>();
        try (var pool=Executors.newFixedThreadPool(n)) {
            for(int i=0;i<n;i++) results.add(pool.submit(()->{
                var prepared=LabSourceEvidenceV3.prepare(intent,mode.equals("swapped")?approverEvent:ownerEvent,
                    mode.equals("swapped")?ownerEvent:approverEvent,reader,authority,context,jdbc,CLOCK);
                if(prepared.isEmpty()) return false;
                try(var in=new java.io.DataInputStream(new java.io.ByteArrayInputStream(prepared.get().bytes()))) {
                    require(in.readUTF().equals("SAFEAI_LAB_SOURCE_EVIDENCE_V3_CANDIDATE"),"Wrong domain");
                }
                return true;
            }));
            int winners=0;
            for(var result:results) if(result.get(25,TimeUnit.SECONDS)) winners++;
            boolean success=mode.equals("valid")||mode.equals("race2")||mode.equals("race10")||mode.equals("rollback");
            require(winners==(success?1:0),"Unexpected candidate count: "+winners);
            require(opens.get()==n,"Unexpected consume attempts: "+opens.get());
        }
        // On every already-consumed path the application must deny a new candidate.
        if(java.util.Set.of("valid","race2","race10","close-fault","drift","legacy","rollback").contains(mode)) {
            var replay=LabSourceEvidenceV3.prepare(intent,ownerEvent,approverEvent,reader,authority,
                ()->new LabSourceEvidenceV3.Context(b,1,state.deploymentId(),state.trustRevision(),state.trustDigest()),
                new JdbcPersistentIntentLab(author,verifier),CLOCK);
            require(replay.isEmpty(),"Replay created a candidate");
        }
        System.out.println("JDBC V3 CASE PASS: "+mode);
    }
}
