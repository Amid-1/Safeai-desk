package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Envelope;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Offline checks: real cryptography, exact JDBC interactions with simulated driver results. */
final class AttestationHardeningChecks {
    private static final Instant NOW = Instant.parse("2026-11-29T12:00:00Z");
    private static final String JDBC = "jdbc:postgresql://127.0.0.1:";
    private static final String OIDC = "http://127.0.0.1:18881/realms/safeai-erasure-lab/protocol/openid-connect";
    private static final String SIGN = "http://127.0.0.1:18200/v1/transit/sign/";
    private static final String HASH = "a".repeat(64);
    private static final UUID ORG = id(1), OWNER = id(2), APPROVER = id(3);
    private static final IdentityBindingService.Pair PAIR = new IdentityBindingService.Pair(
        new IdentityBindingService.Active(new IdentityBindingService.Reference(id(4), StepUpOidc.ISSUER, id(5).toString(), 1), ORG, OWNER),
        new IdentityBindingService.Active(new IdentityBindingService.Reference(id(6), StepUpOidc.ISSUER, id(7).toString(), 2), ORG, APPROVER), 2);
    private int count;

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static UUID id(long value) { return new UUID(0, value); }
    private static void check(boolean value) { if (!value) throw new AssertionError("Hardening check failed"); }
    private void pass(String name, Checked test) throws Exception {
        try { test.run(); } catch (Exception | AssertionError e) { throw new AssertionError(name, e); }
        count++;
        System.out.println("PASS " + name);
    }
    private void denied(String name, Class<? extends Exception> type, Checked test) throws Exception {
        pass(name, () -> {
            try { test.run(); } catch (Exception failure) {
                if (type.isInstance(failure)) return;
                throw failure;
            }
            throw new AssertionError("Expected denial");
        });
    }
    private static byte[] json(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
    private static final class Jdbc {
        boolean autocommit = true;
        boolean failQuery;
        int opened, closed, statementsClosed, resultsClosed, timeout, cursor = -1;
        String sql;
        boolean wasNull;
        final Map<Integer,Object> params = new HashMap<>();
        final List<Map<Object,Object>> rows;
        Jdbc(List<Map<Object,Object>> rows) { this.rows = rows; }
        DataSource source() {
            return proxy(DataSource.class, (o,m,a) -> {
                if (!m.getName().equals("getConnection")) throw new AssertionError(m.getName());
                opened++;
                return proxy(Connection.class, (c,cm,ca) -> switch (cm.getName()) {
                    case "getAutoCommit" -> autocommit;
                    case "prepareStatement" -> { sql = (String)ca[0]; yield statement(); }
                    case "close" -> { closed++; yield null; }
                    default -> throw new AssertionError(cm.getName());
                });
            });
        }
        private PreparedStatement statement() {
            return proxy(PreparedStatement.class, (o,m,a) -> switch (m.getName()) {
                case "setQueryTimeout" -> { timeout = (int)a[0]; yield null; }
                case "setObject", "setString", "setLong" -> { params.put((Integer)a[0],a[1]); yield null; }
                case "executeQuery" -> {
                    if (failQuery) throw new SQLException("synthetic query failure");
                    yield result();
                }
                case "close" -> { statementsClosed++; yield null; }
                default -> throw new AssertionError(m.getName());
            });
        }
        private Object value(Object column) {
            Object value = rows.get(cursor).get(column);
            wasNull = value == null;
            return value;
        }
        private ResultSet result() {
            return proxy(ResultSet.class, (o,m,a) -> switch (m.getName()) {
                case "next" -> ++cursor < rows.size();
                case "getObject", "getString" -> value(a[0]);
                case "getLong" -> { Object v = value(a[0]); yield v == null ? 0L : (Long)v; }
                case "wasNull" -> wasNull;
                case "close" -> { resultsClosed++; yield null; }
                default -> throw new AssertionError(m.getName());
            });
        }
        void assertClosed() { check(opened == 1 && closed == 1 && statementsClosed == 1 && resultsClosed == 1); }
    }
    private static Map<Object,Object> row(IdentityBindingService.Active actor) {
        return new HashMap<>(Map.of("binding_id", actor.reference().bindingId(), "issuer", actor.reference().issuer(),
            "subject", UUID.fromString(actor.reference().subject()), "enrolled_epoch", actor.reference().enrolledEpoch(),
            "organization_id", actor.organizationId(), "user_id", actor.userId(), "registry_epoch", 2L));
    }
    private static IdentityBindingService.Pair read(Jdbc jdbc) throws SQLException {
        return new JdbcIdentityRegistry(jdbc.source()).readPair(id(4), id(6)).orElseThrow();
    }
    private void registry() throws Exception {
        pass("registry exact SQL parameters, unordered rows and cleanup", () -> {
            var j = new Jdbc(List.of(row(PAIR.approver()),row(PAIR.owner())));
            check(read(j).equals(PAIR));
            check(j.sql.equals("SELECT * FROM identity_binding.read_pair(?,?)") && j.timeout == 5);
            check(j.params.equals(Map.of(1,id(4),2,id(6)))); j.assertClosed();
        });
        pass("registry one row is not a pair", () -> {
            var j = new Jdbc(List.of(row(PAIR.owner())));
            check(new JdbcIdentityRegistry(j.source()).readPair(id(4),id(6)).isEmpty()); j.assertClosed();
        });
        pass("registry empty result", () -> {
            var j = new Jdbc(List.of());
            check(new JdbcIdentityRegistry(j.source()).readPair(id(4),id(6)).isEmpty()); j.assertClosed();
        });
        pass("registry nil, null and duplicate IDs never connect", () -> {
            var j = new Jdbc(List.of()); var registry = new JdbcIdentityRegistry(j.source());
            check(registry.readPair(id(0),id(6)).isEmpty() && registry.readPair(null,id(6)).isEmpty()
                && registry.readPair(id(4),id(4)).isEmpty() && j.opened == 0);
        });
        for (String field : List.of("binding_id","issuer","subject","enrolled_epoch","organization_id","user_id","registry_epoch")) {
            denied("registry rejects missing " + field, SQLException.class, () -> {
                var bad = row(PAIR.owner()); bad.remove(field);
                var j = new Jdbc(List.of(bad,row(PAIR.approver())));
                try { read(j); } finally { j.assertClosed(); }
            });
        }
        for (var field : List.of("registry_epoch","enrolled_epoch","binding_id","subject","issuer")) {
            denied("registry rejects substituted " + field, SQLException.class, () -> {
                var bad = row(PAIR.approver());
                bad.put(field, switch (field) {
                    case "registry_epoch" -> 3L;
                    case "enrolled_epoch" -> 3L;
                    case "binding_id" -> id(4);
                    case "subject" -> id(5);
                    default -> "https://other.invalid";
                });
                var j = new Jdbc(List.of(row(PAIR.owner()),bad));
                try { read(j); } finally { j.assertClosed(); }
            });
        }
        denied("registry third row denied", SQLException.class, () -> {
            var j = new Jdbc(List.of(row(PAIR.owner()),row(PAIR.approver()),row(PAIR.owner())));
            try { read(j); } finally { j.assertClosed(); }
        });
        denied("registry refuses transaction without autocommit", SQLException.class, () -> {
            var j = new Jdbc(List.of()); j.autocommit = false;
            try { read(j); } finally { check(j.closed == 1 && j.sql == null); }
        });
        denied("registry SQL failure closes statement and connection", SQLException.class, () -> {
            var j = new Jdbc(List.of()); j.failQuery = true;
            try { read(j); } finally { check(j.closed == 1 && j.statementsClosed == 1 && j.resultsClosed == 0); }
        });
    }
    private static Instant start(Jdbc j) throws SQLException {
        return new JdbcStepUpLab(j.source()).start(id(8), id(9), HASH, PAIR, "OWNER", HASH);
    }
    private static JdbcStepUpLab.Consumed consume(Jdbc j) throws SQLException {
        return new JdbcStepUpLab(j.source()).consume(id(9), HASH, id(8), id(10));
    }
    private static Map<Object,Object> consumedRow() {
        return new HashMap<>(Map.of(1,2L,2,NOW.minusSeconds(3).atOffset(ZoneOffset.UTC),
            3,NOW.minusSeconds(2).atOffset(ZoneOffset.UTC),4,NOW.atOffset(ZoneOffset.UTC)));
    }
    private void stepUpJdbc() throws Exception {
        var verified = StepUpLabTest.verifiedFixture();
        pass("record verified JWT event with exact SQL and parameters", () -> {
            var j = new Jdbc(List.of(Map.of()));
            new JdbcStepUpLab(j.source()).record(id(8),verified);
            check(j.sql.equals("SELECT step_up_lab.record_event(?,?,?,?,?)") && j.timeout == 5);
            check(j.params.equals(Map.of(1,id(8),2,verified.subject(),3,verified.nonceDigest(),
                4,verified.tokenDigest(),5,verified.authenticatedAt().atOffset(ZoneOffset.UTC))));
            j.assertClosed();
        });
        for (var rows : List.of(List.<Map<Object,Object>>of(), List.<Map<Object,Object>>of(Map.of(),Map.of()))) {
            denied("record rejects unexpected row count " + rows.size(), SQLException.class, () -> {
                var j = new Jdbc(rows);
                try { new JdbcStepUpLab(j.source()).record(id(8),verified); } finally { j.assertClosed(); }
            });
        }
        denied("record SQL failure closes statement and connection", SQLException.class, () -> {
            var j = new Jdbc(List.of()); j.failQuery = true;
            try { new JdbcStepUpLab(j.source()).record(id(8),verified); }
            finally { check(j.closed == 1 && j.statementsClosed == 1 && j.resultsClosed == 0); }
        });
        pass("challenge SQL, exact parameters and cleanup", () -> {
            var j = new Jdbc(List.of(Map.of(1,NOW.atOffset(ZoneOffset.UTC))));
            check(start(j).equals(NOW));
            check(j.sql.equals("SELECT step_up_lab.start_challenge(?,?,?,?,?,?,?,?)") && j.timeout == 5);
            check(j.params.equals(Map.of(1,id(8),2,id(9),3,HASH,4,id(4),5,id(6),6,"OWNER",7,HASH,8,2L)));
            j.assertClosed();
        });
        for (var rows : List.of(List.<Map<Object,Object>>of(), List.<Map<Object,Object>>of(Map.of()),
                List.<Map<Object,Object>>of(Map.of(1,NOW.atOffset(ZoneOffset.UTC)),Map.of(1,NOW.atOffset(ZoneOffset.UTC))))) {
            denied("challenge missing, NULL or extra row (" + rows.size() + ")", SQLException.class, () -> {
                var j = new Jdbc(rows); try { start(j); } finally { j.assertClosed(); }
            });
        }
        pass("consumption SQL, exact parameters and chronology", () -> {
            var j = new Jdbc(List.of(consumedRow())); var value = consume(j);
            check(value.equals(new JdbcStepUpLab.Consumed(2,NOW.minusSeconds(3),NOW.minusSeconds(2),NOW)));
            check(j.sql.equals("SELECT * FROM step_up_lab.consume_pair(?,?,?,?)") && j.timeout == 5);
            check(j.params.equals(Map.of(1,id(9),2,HASH,3,id(8),4,id(10)))); j.assertClosed();
        });
        for (int column : new int[]{1,2,3,4}) {
            denied("consume rejects NULL column " + column, SQLException.class, () -> {
                var row = consumedRow(); row.remove(column); var j = new Jdbc(List.of(row));
                try { consume(j); } finally { j.assertClosed(); }
            });
        }
        denied("consume rejects zero epoch", SQLException.class, () -> {
            var row = consumedRow(); row.put(1,0L); consume(new Jdbc(List.of(row)));
        });
        denied("consume rejects reversed chronology", SQLException.class, () -> {
            var row = consumedRow(); row.put(2,NOW.atOffset(ZoneOffset.UTC)); consume(new Jdbc(List.of(row)));
        });
        denied("consume rejects timestamp after commit", SQLException.class, () -> {
            var row = consumedRow(); row.put(3,NOW.plusSeconds(1).atOffset(ZoneOffset.UTC)); consume(new Jdbc(List.of(row)));
        });
        denied("consume rejects multiple rows", SQLException.class, () -> consume(new Jdbc(List.of(consumedRow(),consumedRow()))));
        denied("consume rejects no rows", SQLException.class, () -> consume(new Jdbc(List.of())));
        denied("step-up refuses non-autocommit", SQLException.class, () -> {
            var j = new Jdbc(List.of()); j.autocommit = false;
            try { consume(j); } finally { check(j.closed == 1 && j.sql == null); }
        });
    }
    private void boundaries() throws Exception {
        pass("local endpoints accepted", () -> {
            AttestationLabMain.requireSeparateEndpoints(JDBC+"5433/safeai_attestation_lab",JDBC+"5432/safeai");
            check(LocalDataSource.port(JDBC+"65535/safeai") == 65535);
        });
        for (String port : List.of("0","05432","65536","99999")) {
            denied("invalid JDBC port " + port, IllegalArgumentException.class, () -> LocalDataSource.port(JDBC+port+"/safeai"));
        }
        denied("same local endpoint denied", IllegalArgumentException.class, () ->
            AttestationLabMain.requireSeparateEndpoints(JDBC+"5432/safeai_attestation_lab",JDBC+"5432/safeai"));
        denied("wrong registry database denied", IllegalArgumentException.class, () ->
            AttestationLabMain.requireSeparateEndpoints(JDBC+"5433/safeai",JDBC+"5432/safeai"));
        denied("NUL in database password denied", IllegalArgumentException.class, () ->
            new LocalDataSource(JDBC+"5432/safeai","safeai_idbind_reader",new char[]{'a',0}));
        denied("empty database password denied", IllegalArgumentException.class, () ->
            new LocalDataSource(JDBC+"5432/safeai","safeai_idbind_reader",new char[0]));
        pass("datasource rejects alternate credentials", () -> {
            var ds = new LocalDataSource(JDBC+"5432/safeai","safeai_idbind_reader",new char[]{'x'});
            try { ds.getConnection("postgres","x"); } catch (java.sql.SQLFeatureNotSupportedException expected) { return; }
            throw new AssertionError("Alternate credentials accepted");
        });
        pass("four exact HTTP endpoints allowed", () -> {
            check(LabHttp.reviewedEndpoint(OIDC+"/certs",null,null,null).getPort() == 18881);
            check(LabHttp.reviewedEndpoint(OIDC+"/token","x","application/x-www-form-urlencoded",null).getPort() == 18881);
            for (String key : List.of("lab-identity","lab-permit")) {
                check(LabHttp.reviewedEndpoint(SIGN+key,"{}","application/json","test-only").getPort() == 18200);
            }
        });
        for (String url : List.of(SIGN+"production", "http://127.0.0.1:18200/v1/sys/health", OIDC+"/certs?x=1",
            OIDC+"/certs#x", OIDC+"/../certs", OIDC.replace("127.0.0.1","localhost")+"/certs")) {
            denied("unreviewed HTTP path " + url, IllegalArgumentException.class, () -> LabHttp.reviewedEndpoint(url,null,null,null));
        }
        denied("token never sent to IdP", IllegalArgumentException.class, () ->
            LabHttp.reviewedEndpoint(OIDC+"/token","x","application/x-www-form-urlencoded","test-only"));
        denied("missing token on KMS", IllegalArgumentException.class, () -> LabHttp.reviewedEndpoint(SIGN+"lab-permit","{}","application/json",null));
        denied("CRLF in token denied", IllegalArgumentException.class, () -> LabHttp.reviewedEndpoint(SIGN+"lab-permit","{}","application/json","test-only\r\n"));
        denied("HTTP body limit", IllegalArgumentException.class, () -> LabHttp.reviewedEndpoint(SIGN+"lab-permit","x".repeat(131073),"application/json","test-only"));
        pass("browser callback percent decoding", () -> check(LabBrowserOidc.query("code=a%2Db&state=abc").equals(Map.of("code","a-b","state","abc"))));
        for (String raw : List.of("state=x&state=y","state=x&st%61te=y","state","code=%QQ","code="+"x".repeat(8192))) {
            denied("invalid callback shape " + raw.substring(0,Math.min(24,raw.length())), IllegalArgumentException.class, () -> LabBrowserOidc.query(raw));
        }
        pass("random nonce has canonical size and changes", () -> {
            String first = LabBrowserOidc.random();
            check(first.matches("[A-Za-z0-9_-]{43}") && Base64.getUrlDecoder().decode(first).length == 32 && !first.equals(LabBrowserOidc.random()));
        });
        pass("post-sign lower and upper time bounds", () -> {
            check(!StepUpLabMain.outsidePostSignWindow(NOW,NOW,NOW.minusSeconds(1)));
            check(StepUpLabMain.outsidePostSignWindow(NOW.minusNanos(1),NOW,NOW.minusSeconds(1)));
            check(StepUpLabMain.outsidePostSignWindow(NOW.plusSeconds(14),NOW,NOW.minusSeconds(1)));
        });
    }
    private void cryptoAndHandoff() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] spki = key.getPublic().getEncoded();
        String raw = Base64.getEncoder().encodeToString(Arrays.copyOfRange(spki,spki.length-32,spki.length));
        var pin = LabEd25519.pinnedKey(raw);
        var consumption = new JdbcStepUpLab.Consumed(2,NOW.minusSeconds(3),NOW.minusSeconds(2),NOW.minusSeconds(1));
        var evidence = new LabEvidence(id(9),HASH,id(8),id(10),consumption,NOW);
        var signature = Signature.getInstance("Ed25519"); signature.initSign(key.getPrivate()); signature.update(evidence.bytes());
        String signed = "vault:v1:" + Base64.getEncoder().encodeToString(signature.sign());
        pass("shared Ed25519 valid and malformed signatures", () -> {
            check(LabEd25519.verify(pin,evidence.bytes(),signed));
            check(!LabEd25519.verify(pin,evidence.bytes(),"vault:v1:"+"!".repeat(88)));
            check(!LabEd25519.verify(pin,evidence.bytes(),signed.substring(0,signed.length()-1)));
            check(!LabEd25519.verify(pin,evidence.bytes(),null));
        });
        pass("identity signature window future and deadline denied", () -> {
            check(new LabTransitSigner(raw,Clock.fixed(NOW,ZoneOffset.UTC)).verify(evidence,signed));
            check(!new LabTransitSigner(raw,Clock.fixed(NOW.minusNanos(1),ZoneOffset.UTC)).verify(evidence,signed));
            check(!new LabTransitSigner(raw,Clock.fixed(NOW.plusSeconds(14),ZoneOffset.UTC)).verify(evidence,signed));
        });
        var binding = new Binding(id(20),ORG,OWNER,id(21),id(22),APPROVER,1,2,3,4,5,6,7,8,9,10,HASH,HASH,id(23),id(24),id(25));
        var state = new LabCandidateHandoff.State(binding,PAIR,1,id(26),1,NOW.plusSeconds(300),id(27),1,HASH);
        var intent = new LabCandidateHandoff.Intent(id(9),id(28),state,NOW.minusSeconds(20),NOW.plusSeconds(60));
        var envelope = new Envelope(intent.permitId(),binding,NOW,intent.expiresAt());
        for (UUID collision : List.of(intent.operation(),intent.permitId(),binding.requestId(),state.grantId(),PAIR.owner().reference().bindingId())) {
            denied("direct diagnostic rejects event collision " + collision, IllegalArgumentException.class, () ->
                new LabCandidateHandoff.Diagnostic(intent,intent.digest(),collision,id(10),consumption,envelope,NOW.plusSeconds(14)));
        }
        pass("valid direct diagnostic remains accepted", () -> check(new LabCandidateHandoff.Diagnostic(intent,intent.digest(),id(8),id(10),consumption,envelope,NOW.plusSeconds(14)).bytes().length>0));
        for (String text : List.of("{\"x\":\"\\uD800\"}","{\"x\":\"\\uDC00\"}","{\"x\":1,}","{\"x\":1}{}","{\"x\":9223372036854775808}","{\"x\":"+"[".repeat(18)+"0"+"]".repeat(18)+"}")) {
            denied("strict JSON rejects invalid structure " + text.substring(0,Math.min(25,text.length())), IllegalArgumentException.class, () -> StrictJson.object(json(text)));
        }
        pass("strict JSON accepts escaped surrogate pair and integer", () -> {
            var object = StrictJson.object(json("{\"x\":\"\\uD83D\\uDE00\",\"i\":7}"));
            check(object.get("x").equals("😀") && object.get("i").equals(7L));
        });
    }
    static int runChecks() throws Exception {
        var suite = new AttestationHardeningChecks();
        suite.registry(); suite.stepUpJdbc(); suite.boundaries(); suite.cryptoAndHandoff();
        System.out.println("ATTESTATION HARDENING JAVA PASS: " + suite.count + " checks; offline only");
        return suite.count;
    }
    public static void main(String[] args) throws Exception {
        if (runChecks() != 82) throw new AssertionError("Unexpected hardening check count");
    }
}
