package ru.safeai.attestation;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.*;

/** Real PostgreSQL and OpenBao, synthetic message and independent witness fixtures only. */
public final class LabMessagePermitPostgresTest {
    private static final Clock CLOCK = Clock.systemUTC();
    private static final List<String> ROLES = List.of("safeai_message_source_publisher",
            "safeai_message_source_reader","safeai_message_reserver","safeai_message_outcome_writer",
            "safeai_message_outcome_verifier","safeai_message_journal_reader");
    private record Connections(DataSource publisher, DataSource source, LabMessagePermitPostgres journal) {}

    private static Connections connections(int port, List<String> credentials) {
        if (credentials.size()!=ROLES.size() || port<1 || port>65535) throw new IllegalArgumentException("Invalid lab target");
        var sources = new ArrayList<DataSource>();
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/safeai_message_permit_lab";
        for (int i=0;i<ROLES.size();i++) {
            if (!credentials.get(i).matches("[A-Za-z0-9_-]{43}")) throw new IllegalArgumentException("Invalid lab credential");
            sources.add(new LocalDataSource(url,ROLES.get(i),credentials.get(i).toCharArray()));
        }
        return new Connections(sources.get(0),sources.get(1),
                new LabMessagePermitPostgres(sources.get(2),sources.get(3),sources.get(4),sources.get(5)));
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }

    private static LabMessagePermitIssuer issuer(Connections c, LabMessagePermitIssuerTest.Fixture fixture,
                                                  LabMessagePermitIssuer.Journal journal, LabMessagePermitIssuer.Signer signer) {
        return new LabMessagePermitIssuer(CLOCK,LabMessagePermitPostgres.source(c.source,fixture.reader()),journal,signer);
    }

    private static java.util.Optional<LabMessagePermitIssuer.Candidate> issue(LabMessagePermitIssuer i,
                                                                               LabMessagePermitIssuerTest.Fixture f) {
        return i.issue(f.envelope(),f.plan(),f.evidence());
    }

    private static void publish(Connections c, LabMessagePermitIssuerTest.Fixture f) throws Exception {
        check(LabMessagePermitPostgres.publish(c.publisher,f.source()),"independent publication");
    }

    private static void live(Connections c, LabMessagePermitTransit transit, java.security.PublicKey pin) throws Exception {
        var f = LabMessagePermitIssuerTest.Fixture.create(pin,Scope.MESSAGE_CONTENT,null);
        publish(c,f);
        var candidate = issue(issuer(c,f,c.journal,transit),f).orElseThrow();
        LabMessagePermitIssuerTest.assertVerified(f,candidate);
        check(issue(issuer(c,f,c.journal,(e,p,a)-> { throw new AssertionError("replay reached KMS"); }),f).isEmpty(),
                "replay denied");

        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var count = new AtomicInteger();
        LabMessagePermitIssuer.Signer signer = (e,p,a) -> {
            count.incrementAndGet();
            var signature=Signature.getInstance("Ed25519");
            signature.initSign(key.getPrivate());
            signature.update(permitFrame(e,p,a));
            return HexFormat.of().formatHex(signature.sign());
        };
        var missing = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.MESSAGE_CONTENT,null);
        check(issue(issuer(c,missing,c.journal,signer),missing).isEmpty() && count.get()==0,"missing independent witness");
        var mismatch = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.MESSAGE_CONTENT,null);
        var original=mismatch.source();
        check(LabMessagePermitPostgres.publish(c.publisher,new LabMessagePermitIssuer.Observation(original.permitId(),
                original.binding(),original.snapshot(),original.pin(),original.deadline().plusSeconds(1))),
                "publish different exact commitment");
        check(issue(issuer(c,mismatch,c.journal,signer),mismatch).isEmpty() && count.get()==0,"source mismatch");
        var revoked = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.MESSAGE_CONTENT,null);
        publish(c,revoked);
        check(LabMessagePermitPostgres.revoke(c.publisher,revoked.envelope().binding().operationId()),"revocation");
        check(issue(issuer(c,revoked,c.journal,signer),revoked).isEmpty() && count.get()==0,"revoked before reservation");

        // Same nonce in another purpose and operation remains blocked by the global used_refs key.
        var collision = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.AI_RESPONSE_CONTENT,f.plan().nonce());
        publish(c,collision);
        check(issue(issuer(c,collision,c.journal,signer),collision).isEmpty() && count.get()==0,"cross-purpose replay");

        var racing = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.AI_RESPONSE_CONTENT,null);
        publish(c,racing);
        var ready = new CountDownLatch(8);
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i=0;i<8;i++) futures.add(pool.submit(() -> {
                ready.countDown();
                if (!go.await(5,TimeUnit.SECONDS)) throw new IOException("Race deadline");
                return issue(issuer(c,racing,c.journal,signer),racing).isPresent();
            }));
            check(ready.await(5,TimeUnit.SECONDS),"race ready");
            go.countDown();
            int accepted=0;
            for (var future:futures) if (future.get(15,TimeUnit.SECONDS)) accepted++;
            check(accepted==1 && count.get()==1,"concurrent single winner");
        }

        // Commit acknowledgement is lost AFTER a successful confirmed reservation.
        var ambiguous = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.MESSAGE_CONTENT,null);
        publish(c,ambiguous);
        LabMessagePermitIssuer.Journal lost = new LabMessagePermitIssuer.Journal() {
            @Override public boolean reserve(LabMessagePermitJournal.Attempt a,LabMessagePermitIssuer.Observation o)
                    throws Exception {
                check(c.journal.reserve(a,o),"committed reservation");
                throw new IOException("Injected acknowledgement loss");
            }
            @Override public void finish(LabMessagePermitJournal.Attempt a,LabMessagePermitJournal.State s,String hash) {
                throw new AssertionError("Unconfirmed reserve must not finish");
            }
        };
        check(issue(issuer(c,ambiguous,lost,signer),ambiguous).isEmpty() && count.get()==1,"lost commit acknowledgement");
        check(issue(issuer(c,ambiguous,c.journal,signer),ambiguous).isEmpty() && count.get()==1,"burned start");

        var revokedDuring = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.MESSAGE_CONTENT,null);
        publish(c,revokedDuring);
        check(issue(issuer(c,revokedDuring,c.journal,(e,p,a)-> {
            String result = signer.sign(e,p,a);
            check(LabMessagePermitPostgres.revoke(c.publisher,e.binding().operationId()),"concurrent revocation");
            return result;
        }),revokedDuring).isEmpty() && count.get()==2,"revocation after signer");

        var lostResponse = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.MESSAGE_CONTENT,null);
        publish(c,lostResponse);
        check(issue(issuer(c,lostResponse,c.journal,(e,p,a)-> {
            signer.sign(e,p,a);
            throw new IOException("Injected lost response");
        }),lostResponse).isEmpty() && count.get()==3,"lost signer response");
        check(issue(issuer(c,lostResponse,c.journal,signer),lostResponse).isEmpty() && count.get()==3,"lost response replay");

        var lostTerminal = LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.MESSAGE_CONTENT,null);
        publish(c,lostTerminal);
        LabMessagePermitIssuer.Journal terminal = new LabMessagePermitIssuer.Journal() {
            @Override public boolean reserve(LabMessagePermitJournal.Attempt a,LabMessagePermitIssuer.Observation o)
                    throws Exception { return c.journal.reserve(a,o); }
            @Override public void finish(LabMessagePermitJournal.Attempt a,LabMessagePermitJournal.State s,String hash)
                    throws Exception {
                c.journal.finish(a,s,hash);
                throw new IOException("Injected terminal acknowledgement loss");
            }
        };
        check(issue(issuer(c,lostTerminal,terminal,signer),lostTerminal).isEmpty() && count.get()==4,
                "no candidate after lost terminal acknowledgement");
        check(issue(issuer(c,lostTerminal,c.journal,signer),lostTerminal).isEmpty() && count.get()==4,
                "terminal replay denied");

        System.out.println("MESSAGE JOURNAL JDBC LIVE PASS: exact witness; real OpenBao; committed start; concurrent replay; revocation; acknowledgement loss; no PERMIT");
    }

    private static void crash(Connections c, LabMessagePermitTransit transit,java.security.PublicKey pin,boolean afterKms)
            throws Exception {
        var f=LabMessagePermitIssuerTest.Fixture.create(pin,Scope.MESSAGE_CONTENT,null);
        publish(c,f);
        issue(issuer(c,f,c.journal,(e,p,a)-> {
            if (afterKms) transit.sign(e,p,a);
            Runtime.getRuntime().halt(afterKms?76:74);
            throw new AssertionError("halt returned");
        }),f);
        throw new AssertionError("Expected crash after committed START");
    }

    private static void offline() throws Exception {
        var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var f=LabMessagePermitIssuerTest.Fixture.create(key.getPublic(),Scope.MESSAGE_CONTENT,null);
        var o=f.source();
        String hash=LabMessagePermitPostgres.observationDigest(o);
        check(hash.matches("[0-9a-f]{64}") && hash.equals(LabMessagePermitPostgres.observationDigest(o)),
                "stable exact observation commitment");
        check(!hash.equals(LabMessagePermitPostgres.observationDigest(new LabMessagePermitIssuer.Observation(
                java.util.UUID.randomUUID(),o.binding(),o.snapshot(),o.pin(),o.deadline()))),"permit bound");
        check(!hash.equals(LabMessagePermitPostgres.observationDigest(new LabMessagePermitIssuer.Observation(
                o.permitId(),o.binding(),o.snapshot(),o.pin(),o.deadline().plusSeconds(1)))),"deadline bound");
        var b=o.binding();
        var v=b.versions();
        var changed=new Binding(b.deploymentId(),b.operationId(),b.requestId(),b.caseId(),b.tenantId(),b.ownerId(),
                b.chatId(),b.messageId(),b.scope(),b.reviewerId(),b.approverId(),
                new Versions(v.caseVersion(),v.chatVersion(),v.reviewVersion(),v.ownerTokenVersion(),
                        v.reviewerTokenVersion(),v.approverTokenVersion(),v.authVersion(),v.policyVersion(),
                        v.authorityEpoch(),v.holdsEpoch()+1),b.intakeDigest(),b.manifestDigest(),b.evidenceDigest());
        check(!hash.equals(LabMessagePermitPostgres.observationDigest(new LabMessagePermitIssuer.Observation(
                o.permitId(),changed,o.snapshot(),o.pin(),o.deadline()))),"holds epoch bound");
        var stale=new ExternalPin(o.pin().deploymentId(),o.pin().revision()+1,o.pin().snapshotDigest(),o.pin().rootPublicKeyHex());
        check(!hash.equals(LabMessagePermitPostgres.observationDigest(new LabMessagePermitIssuer.Observation(
                o.permitId(),o.binding(),o.snapshot(),stale,o.deadline()))),"external trust pin bound");
        var snapshot=new Snapshot(o.snapshot().deploymentId(),o.snapshot().revision(),o.snapshot().issuedAt(),
                o.snapshot().expiresAt(),o.snapshot().keys().reversed(),o.snapshot().rootSignature());
        check(hash.equals(LabMessagePermitPostgres.observationDigest(new LabMessagePermitIssuer.Observation(
                o.permitId(),o.binding(),snapshot,o.pin(),o.deadline()))),"canonical key order");
        try {
            LabMessagePermitPostgres.observationDigest(new LabMessagePermitIssuer.Observation(
                    o.permitId(),o.binding(),o.snapshot(),o.pin(),o.deadline().plusNanos(1)));
            throw new AssertionError("Invalid PostgreSQL precision accepted");
        } catch (IllegalArgumentException expected) { /* precision denied */ }
        var same=new LocalDataSource("jdbc:postgresql://127.0.0.1:1/safeai_message_permit_lab",
                ROLES.getFirst(),new char[]{'x'});
        try {
            new LabMessagePermitPostgres(same,same,same,same);
            throw new AssertionError("Shared role source accepted");
        } catch (IllegalArgumentException expected) { /* separated data sources required */ }
        System.out.println("MESSAGE JOURNAL OFFLINE PASS: exact source commitment; precision; distinct data sources; no PERMIT");
    }

    public static void main(String[] args) throws Exception {
        if (args.length==0) { offline(); return; }
        if (args.length!=4 || !List.of("live","crash-before","crash-after").contains(args[0])) {
            throw new IllegalArgumentException("Lab invocation only");
        }
        byte[] raw=System.in.readNBytes(8193);
        check(raw.length<=8192,"credential limit");
        var credentials=List.of(new String(raw,StandardCharsets.US_ASCII).split("\\n",-1));
        java.util.Arrays.fill(raw,(byte)0);
        check(credentials.size()==7,"separate credentials");
        Connections c=connections(Integer.parseInt(args[1]),credentials.subList(0,6));
        var pin=LabEd25519.pinnedKey(args[3]);
        var transit=new LabMessagePermitTransit(Integer.parseInt(args[2]),credentials.get(6),pin);
        if (args[0].equals("live")) live(c,transit,pin);
        else crash(c,transit,pin,args[0].equals("crash-after"));
    }
}
