package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Proxy;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/** Tests the exact JDBC call contract with simulated JDBC results, not a real database. */
final class LabPersistentIntentTest {
    static final Instant START = Instant.parse("2026-11-29T12:00:00Z");
    static final UUID OWNER = UUID.randomUUID(), APPROVER = UUID.randomUUID();
    private static int count;
    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void check(boolean b) { if (!b) throw new AssertionError("Check failed"); }
    private static void pass(String label, Checked test) throws Exception {
        test.run(); count++; System.out.println("PASS " + label);
    }
    private static void deny(String label, Checked test) throws Exception {
        try { test.run(); } catch (SQLException | IllegalArgumentException expected) {
            count++; System.out.println("PASS DENIED " + label); return;
        }
        throw new AssertionError("Expected denial: " + label);
    }
    static LabCandidateHandoff.Intent fixture() {
        UUID org = UUID.randomUUID();
        var owner = new IdentityBindingService.Active(new IdentityBindingService.Reference(UUID.randomUUID(),
            StepUpOidc.ISSUER, UUID.randomUUID().toString(), 1), org, UUID.randomUUID());
        var approver = new IdentityBindingService.Active(new IdentityBindingService.Reference(UUID.randomUUID(),
            StepUpOidc.ISSUER, UUID.randomUUID().toString(), 2), org, UUID.randomUUID());
        var pair = new IdentityBindingService.Pair(owner, approver, 2);
        var binding = new Binding(UUID.randomUUID(), org, owner.userId(), UUID.randomUUID(), UUID.randomUUID(),
            approver.userId(), 1,2,3,4,5,6,7,8,9,10,"a".repeat(64),"b".repeat(64),
            UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
        var state = new LabCandidateHandoff.State(binding, pair, 1, UUID.randomUUID(), 1, START.plusSeconds(600),
            UUID.randomUUID(), 1, "c".repeat(64));
        return new LabCandidateHandoff.Intent(UUID.randomUUID(), UUID.randomUUID(), state, START, START.plusSeconds(300));
    }
    private static UUID id(long n) { return new UUID(0,n); }
    private static LabCandidateHandoff.Intent golden() {
        var org=id(201);
        var owner=new IdentityBindingService.Active(new IdentityBindingService.Reference(id(10),
            StepUpOidc.ISSUER,id(110).toString(),7),org,id(301));
        var approver=new IdentityBindingService.Active(new IdentityBindingService.Reference(id(2),
            StepUpOidc.ISSUER,id(102).toString(),2),org,id(302));
        var pair=new IdentityBindingService.Pair(owner,approver,7);
        var binding=new Binding(id(1901),org,id(301),id(1902),id(1903),id(302),1,2,3,4,5,6,7,8,9,10,
            "a".repeat(64),"b".repeat(64),id(1904),id(1905),id(1906));
        var state=new LabCandidateHandoff.State(binding,pair,1,id(1910),1,START.plusSeconds(600),id(1911),1,"c".repeat(64));
        return new LabCandidateHandoff.Intent(id(1600),id(1700),state,START,START.plusSeconds(300));
    }
    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static String legacyDigest(LabCandidateHandoff.Intent i) throws Exception {
        var b = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(b)) {
            var s = i.state();
            out.writeUTF("SAFEAI_LAB_PREAUTH_INTENT_V1");
            out.writeUTF(LabEvidence.context(i.operation(),s.pair(),s.binding(),s.holdRevision()));
            out.writeUTF(i.permitId().toString()); out.writeUTF(s.grantId().toString());
            out.writeLong(s.grantRevision()); out.writeUTF(s.deploymentId().toString());
            out.writeLong(s.trustRevision()); out.writeUTF(s.trustDigest());
            for (Instant t : new Instant[]{i.createdAt(),i.expiresAt(),s.grantExpiresAt()}) {
                out.writeLong(t.getEpochSecond()); out.writeInt(t.getNano());
            }
        }
        return hash(b.toByteArray());
    }
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler));
    }
    static final class Jdbc {
        boolean autocommit = true, registered = true, nullValue, failClose;
        int rows = 1, next, opened, closed, timeout;
        String sql;
        final Map<Integer,Object> params = new HashMap<>();
        final Map<String,Object> receipt = new HashMap<>();
        DataSource source() {
            return proxy(DataSource.class,(o,m,a) -> {
                if (!m.getName().equals("getConnection")) throw new AssertionError(m.getName());
                opened++;
                return proxy(Connection.class,(c,cm,ca) -> switch(cm.getName()) {
                    case "getAutoCommit" -> autocommit;
                    case "prepareStatement" -> { sql=(String)ca[0]; yield statement(); }
                    case "close" -> { closed++; if (failClose) throw new SQLException("Ambiguous commit"); yield null; }
                    default -> throw new AssertionError(cm.getName());
                });
            });
        }
        PreparedStatement statement() {
            return proxy(PreparedStatement.class,(o,m,a) -> switch(m.getName()) {
                case "setQueryTimeout" -> { timeout=(Integer)a[0]; yield null; }
                case "setObject", "setString", "setBytes", "setLong" -> { params.put((Integer)a[0],a[1]); yield null; }
                case "executeQuery" -> result();
                case "close" -> null;
                default -> throw new AssertionError(m.getName());
            });
        }
        ResultSet result() {
            return proxy(ResultSet.class,(o,m,a) -> switch(m.getName()) {
                case "next" -> ++next<=rows;
                case "getBoolean" -> registered;
                case "wasNull" -> nullValue;
                case "getLong" -> receipt.getOrDefault((String)a[0],0L);
                case "getObject", "getString" -> receipt.get((String)a[0]);
                case "close" -> null;
                default -> throw new AssertionError(m.getName());
            });
        }
        void fill(LabCandidateHandoff.Intent i) throws Exception {
            receipt.put("operation_id",i.operation()); receipt.put("permit_id",i.permitId());
            receipt.put("intent_digest",i.digest()); receipt.put("owner_event",OWNER); receipt.put("approver_event",APPROVER);
            receipt.put("registry_epoch",2L); receipt.put("owner_authenticated_at",START.plusSeconds(60).atOffset(ZoneOffset.UTC));
            receipt.put("approver_authenticated_at",START.plusSeconds(230).atOffset(ZoneOffset.UTC));
            receipt.put("consumed_at",START.plusSeconds(240).atOffset(ZoneOffset.UTC));
        }
    }
    private static JdbcStepUpLab.Consumed consume(Jdbc j, LabCandidateHandoff.Intent i) throws Exception {
        return new JdbcPersistentIntentLab(new Jdbc().source(),j.source()).consumer(i)
            .commit(i.operation(),i.digest(),OWNER,APPROVER);
    }
    public static void main(String[] args) throws Exception {
        if (runChecks() != 27) throw new AssertionError("Unexpected check count");
    }

    static int runChecks() throws Exception {
        count = 0;
        var i = fixture(); var s = i.state();
        pass("cross-language canonical context golden vector", () -> {
            var g=golden(); var gs=g.state();
            check(LabEvidence.context(g.operation(),gs.pair(),gs.binding(),gs.holdRevision())
                .equals("bc9ff02d4a5d6f4af0e1d3ddbedd4e517680583445f0ad6c4f4f12decf31bb10"));
        });
        pass("cross-language canonical intent golden vector", () -> check(golden().digest()
            .equals("82a8b7cb7cad9abb6e671149735ff2fc63658e73df05ecb822bc5fee6f73de86")));
        pass("intent digest byte-for-byte backward compatible", () -> check(i.digest().equals(legacyDigest(i))));
        pass("context bytes match old digest", () -> check(hash(LabEvidence.contextBytes(i.operation(),s.pair(),s.binding(),s.holdRevision()))
            .equals(LabEvidence.context(i.operation(),s.pair(),s.binding(),s.holdRevision()))));
        pass("canonical arrays defensive", () -> { byte[] b=i.canonicalBytes(); b[0]^=1; check(!hash(b).equals(i.digest())); });
        pass("registration uses author only, complete canonical bytes and precise binding", () -> {
            var a=new Jdbc(); var v=new Jdbc();
            check(new JdbcPersistentIntentLab(a.source(),v.source()).register(i));
            check(a.opened==1 && a.closed==1 && v.opened==0 && a.timeout==5 && a.params.size()==10);
            check(a.sql.equals("SELECT persistent_intent_lab.register_intent(?,?,?,?,?,?,?,?,?,?)"));
            check(a.params.get(1).equals(i.operation()) && a.params.get(2).equals(i.permitId()) && a.params.get(3).equals(i.digest()));
            check(Arrays.equals((byte[])a.params.get(4),i.canonicalBytes()));
            check(Arrays.equals((byte[])a.params.get(5),LabEvidence.contextBytes(i.operation(),s.pair(),s.binding(),s.holdRevision())));
            check(a.params.get(6).equals(s.pair().owner().reference().bindingId())
                && a.params.get(7).equals(s.pair().approver().reference().bindingId()) && a.params.get(8).equals(2L));
            check(a.params.get(9).equals(i.createdAt().atOffset(ZoneOffset.UTC)) && a.params.get(10).equals(i.expiresAt().atOffset(ZoneOffset.UTC)));
        });
        deny("registration refuses uncommitted connection", () -> { var a=new Jdbc(); a.autocommit=false;
            new JdbcPersistentIntentLab(a.source(),new Jdbc().source()).register(i); });
        deny("creation precision rejected", () -> new JdbcPersistentIntentLab(new Jdbc().source(),new Jdbc().source())
            .register(new LabCandidateHandoff.Intent(i.operation(),i.permitId(),s,START.plusNanos(1),i.expiresAt())));
        for (int n : new int[]{0,2}) pass("registration rejects row count "+n, () -> { var a=new Jdbc(); a.rows=n;
            check(!new JdbcPersistentIntentLab(a.source(),new Jdbc().source()).register(i)); });
        pass("registration false rejected", () -> { var a=new Jdbc(); a.registered=false;
            check(!new JdbcPersistentIntentLab(a.source(),new Jdbc().source()).register(i)); });
        pass("registration NULL rejected", () -> { var a=new Jdbc(); a.nullValue=true;
            check(!new JdbcPersistentIntentLab(a.source(),new Jdbc().source()).register(i)); });
        pass("persistent receipt uses verifier only", () -> { var j=new Jdbc(); j.fill(i);
            var a=new Jdbc(); var c=new JdbcPersistentIntentLab(a.source(),j.source()).consumer(i).commit(i.operation(),i.digest(),OWNER,APPROVER);
            var second = new Jdbc(); second.fill(i);
            check(c.equals(consume(second, i)));
            check(c.epoch()==2 && c.consumedAt().equals(START.plusSeconds(240)) && j.opened==1 && j.closed==1 && a.opened==0);
            check(j.params.equals(Map.of(1,i.operation(),2,i.permitId(),3,i.digest(),4,OWNER,5,APPROVER)));
        });
        deny("consumer refuses context substitution before DB", () -> {
            var j=new Jdbc(); try { new JdbcPersistentIntentLab(new Jdbc().source(),j.source()).consumer(i)
                .commit(i.operation(),"f".repeat(64),OWNER,APPROVER); } finally { check(j.opened==0); }
        });
        for (String field : new String[]{"operation_id","permit_id","owner_event","approver_event"})
            deny("receipt rejects wrong "+field, () -> { var j=new Jdbc(); j.fill(i); j.receipt.put(field,UUID.randomUUID()); consume(j,i); });
        deny("receipt rejects wrong digest", () -> { var j=new Jdbc(); j.fill(i); j.receipt.put("intent_digest","f".repeat(64)); consume(j,i); });
        deny("receipt rejects wrong epoch", () -> { var j=new Jdbc(); j.fill(i); j.receipt.put("registry_epoch",3L); consume(j,i); });
        deny("receipt rejects NULL time", () -> { var j=new Jdbc(); j.fill(i); j.receipt.remove("consumed_at"); consume(j,i); });
        deny("receipt rejects expiry equality", () -> { var j=new Jdbc(); j.fill(i); j.receipt.put("consumed_at",i.expiresAt().atOffset(ZoneOffset.UTC)); consume(j,i); });
        deny("receipt rejects pre-intent auth", () -> { var j=new Jdbc(); j.fill(i); j.receipt.put("owner_authenticated_at",START.minusSeconds(1).atOffset(ZoneOffset.UTC)); consume(j,i); });
        deny("receipt rejects reversed auth", () -> { var j=new Jdbc(); j.fill(i); j.receipt.put("approver_authenticated_at",START.atOffset(ZoneOffset.UTC)); consume(j,i); });
        deny("receipt rejects multiple rows", () -> { var j=new Jdbc(); j.fill(i); j.rows=2; consume(j,i); });
        deny("receipt rejects zero rows", () -> { var j=new Jdbc(); j.fill(i); j.rows=0; consume(j,i); });
        deny("consumption refuses uncommitted connection", () -> { var j=new Jdbc(); j.autocommit=false; consume(j,i); });
        System.out.println("PERSISTENT INTENT JAVA PASS: "+count+" checks; lab only");
        return count;
    }
}
