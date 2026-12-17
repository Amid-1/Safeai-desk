package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader.Observation;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static ru.safeai.attestation.IdentityBindingService.*;

/** Dependency-free test entry point. SQL integration is a separate Docker test. */
public final class IdentityBindingServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String DIGEST = "a".repeat(64);
    private static final UUID ORG = id(1), OWNER = id(2), REVIEWER = id(3), APPROVER = id(4), REQUEST = id(5), CHAT = id(6);
    private static final Reference A = new Reference(id(10), LAB_ISSUER, id(11).toString(), 1);
    private static final Reference B = new Reference(id(12), LAB_ISSUER, id(13).toString(), 2);
    private static final Pair PAIR = new Pair(new Active(A,ORG,OWNER),new Active(B,ORG,APPROVER),2);
    private static final Binding EXPECTED = binding(APPROVER);
    private static int count;

    private IdentityBindingServiceTest() { }
    public static void main(String[] args) {
        if (runChecks() != 31) throw new AssertionError("Unexpected check count");
    }

    static int runChecks() {
        count = 0;
        check("matching metadata only", () -> result(fixed(PAIR), fresh(7), A, B, 3, CLOCK) == Result.METADATA_MATCH_ONLY);
        check("unknown or revoked binding", () -> denied((a,b)->Optional.empty(), fresh(7),A,B,3,CLOCK));
        check("wrong organization", () -> denied(fixed(new Pair(new Active(A,id(90),OWNER),PAIR.approver(),2)),fresh(7),A,B,3,CLOCK));
        check("wrong user", () -> denied(fixed(new Pair(new Active(A,ORG,id(90)),PAIR.approver(),2)),fresh(7),A,B,3,CLOCK));
        check("swapped actors", () -> denied(fixed(new Pair(PAIR.approver(),PAIR.owner(),2)),fresh(7),A,B,3,CLOCK));
        check("same binding", () -> denied(fixed(PAIR),fresh(7),A,A,3,CLOCK));
        check("same subject", () -> denied(fixed(PAIR),fresh(7),A,new Reference(id(14),LAB_ISSUER,A.subject(),2),3,CLOCK));
        check("wrong subject", () -> denied(fixed(PAIR),fresh(7),new Reference(A.bindingId(),LAB_ISSUER,id(99).toString(),1),B,3,CLOCK));
        check("old binding version", () -> denied(fixed(PAIR),fresh(7),new Reference(A.bindingId(),LAB_ISSUER,A.subject(),2),B,3,CLOCK));
        check("new binding cannot resurrect old reference", () -> denied(fixed(new Pair(new Active(new Reference(id(50),LAB_ISSUER,id(51).toString(),3),ORG,OWNER),PAIR.approver(),3)),fresh(7),A,B,3,CLOCK));
        check("unapproved authority", () -> denied(fixed(PAIR),(r,o,a)->Optional.empty(),A,B,3,CLOCK));
        check("authority epoch changed", () -> denied(fixed(PAIR),fresh(8),A,B,3,CLOCK));
        check("hold revision changed", () -> denied(fixed(PAIR),fresh(7),A,B,4,CLOCK));
        check("negative hold", () -> denied(fixed(PAIR),fresh(7),A,B,-1,CLOCK));
        check("registry revoked during observation", () -> {
            var calls = new AtomicInteger();
            return denied((a,b)->calls.getAndIncrement()==0?Optional.of(PAIR):Optional.empty(),fresh(7),A,B,3,CLOCK);
        });
        check("registry epoch changed during observation", () -> {
            var calls = new AtomicInteger();
            return denied((a,b)->Optional.of(calls.getAndIncrement()==0?PAIR:new Pair(PAIR.owner(),PAIR.approver(),3)),fresh(7),A,B,3,CLOCK);
        });
        check("registry unavailable", () -> denied((a,b)->{throw new SQLException("secret");},fresh(7),A,B,3,CLOCK));
        check("authority unavailable", () -> denied(fixed(PAIR),(r,o,a)->{throw new SQLException("secret");},A,B,3,CLOCK));
        check("runtime exception denied", () -> denied((a,b)->{throw new IllegalStateException();},fresh(7),A,B,3,CLOCK));
        check("old observation", () -> denied(fixed(PAIR),(r,o,a)->Optional.of(observation(7,NOW.minusSeconds(15),NOW.plusSeconds(60))),A,B,3,CLOCK));
        check("future observation", () -> denied(fixed(PAIR),(r,o,a)->Optional.of(observation(7,NOW.plusSeconds(1),NOW.plusSeconds(60))),A,B,3,CLOCK));
        check("expired grant", () -> denied(fixed(PAIR),(r,o,a)->Optional.of(observation(7,NOW,NOW)),A,B,3,CLOCK));
        check("deadline elapsed", () -> denied(fixed(PAIR),fresh(7),A,B,3,new SequenceClock(NOW,NOW,NOW.plusSeconds(15))));
        check("clock rollback", () -> denied(fixed(PAIR),fresh(7),A,B,3,new SequenceClock(NOW,NOW,NOW.minusSeconds(1))));
        check("wrong issuer rejected", () -> rejects(()->new Reference(id(10),LAB_ISSUER+"/",A.subject(),1)));
        check("noncanonical subject rejected", () -> rejects(()->new Reference(id(10),LAB_ISSUER,"1-1-1-1-1",1)));
        check("zero subject rejected", () -> rejects(()->new Reference(id(10),LAB_ISSUER,id(0).toString(),1)));
        check("self approval rejected by existing contract", () -> rejects(()->binding(OWNER)));
        check("reviewer cannot approve execution", () -> rejects(()->binding(REVIEWER)));
        check("non-loopback datasource refused", () -> rejects(()->new LocalDataSource("jdbc:postgresql://example.com:5432/safeai","x",new char[0])));
        check("untrusted URL options refused", () -> rejects(()->new LocalDataSource("jdbc:postgresql://127.0.0.1:5432/safeai?user=x","x",new char[0])));
        System.out.println("IDENTITY BINDING JAVA PASS: " + count + " tests; no evidence or permit issued");
        return count;
    }

    private static Binding binding(UUID approver) {
        return new Binding(REQUEST,ORG,OWNER,CHAT,REVIEWER,approver,1,2,3,4,5,6,7,8,7,9,DIGEST,DIGEST,id(21),id(22),id(23));
    }
    private static Observation observation(long epoch, Instant observed, Instant expires) {
        return new Observation(REQUEST,ORG,APPROVER,id(24),1,expires,observed,OWNER,REVIEWER,CHAT,
            1,2,3,3,4,5,6,7,8,epoch,9,DIGEST);
    }
    private static Registry fixed(Pair p) { return (a,b)->Optional.of(p); }
    private static Authority fresh(long epoch) { return (r,o,a)->Optional.of(observation(epoch,NOW,NOW.plusSeconds(60))); }
    private static Result result(Registry r,Authority a,Reference owner,Reference approver,long hold,Clock c) {
        return new IdentityBindingService(r,a,c).assess(EXPECTED,hold,owner,approver);
    }
    private static boolean denied(Registry r,Authority a,Reference owner,Reference approver,long hold,Clock c) {
        return result(r,a,owner,approver,hold,c)==Result.DENIED;
    }
    private static UUID id(long n) { return new UUID(0,n); }
    private static boolean rejects(Runnable action) {
        try { action.run(); return false; } catch (IllegalArgumentException expected) { return true; }
    }
    private static void check(String name,java.util.function.BooleanSupplier test) {
        if (!test.getAsBoolean()) throw new AssertionError(name);
        count++;
        System.out.println("PASS " + name);
    }
    private static final class SequenceClock extends Clock {
        private final Instant[] instants;
        private int index;
        SequenceClock(Instant... instants) { this.instants=instants.clone(); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
        @Override public Instant instant() { return instants[Math.min(index++,instants.length-1)]; }
    }
}
