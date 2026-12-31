// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/AccountLifecycleService.java
package ru.safeai.gateway.erasure;

import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import ru.safeai.gateway.common.security.ProductionEnvironmentCondition;
import ru.safeai.gateway.common.security.SafeAiUserPrincipal;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;

final class AccountLifecycleService {
    private final Environment env;
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http;

    AccountLifecycleService(Environment environment) {
        this(environment,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    AccountLifecycleService(Environment environment, HttpClient http) {
        this.http = http;
        env = environment;
        if (ProductionEnvironmentCondition.isProduction(env)
                || !"true".equals(env.getProperty("safeai.r6.isolated"))
                || !Arrays.equals(env.getActiveProfiles(), new String[]{"dev"}))
            throw new IllegalStateException("R6_PRODUCTION_HOLD");
    }

    private String config(String key) {
        return env.getRequiredProperty("safeai.r6." + key);
    }

    private JdbcTemplate db(String role) {
        String url = config("jdbc");
        if (!url.matches("jdbc:postgresql://[a-zA-Z0-9.-]+:[0-9]+/safeai_r6_disposable[?]sslmode=verify-full"))
            throw new IllegalStateException("R6_DATABASE");
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "safeai_account_" + role, config(role + "-password")));
        jdbc.setQueryTimeout(12);
        return jdbc;
    }

    String options(SafeAiUserPrincipal a) {
        return Objects.requireNonNull(db("api").queryForObject("SELECT account_flow.options(?,?)::text",
                String.class,a.getOrganizationId(),a.getId()));
    }

    UUID propose(SafeAiUserPrincipal a, UUID request, UUID successor) {
        return db("api").queryForObject("SELECT account_flow.open_plan(?,?,?,?)", UUID.class,
                request, a.getOrganizationId(), a.getId(), successor);
    }

    String inspect(SafeAiUserPrincipal a, UUID plan) {
        return Objects.requireNonNull(db("api").queryForObject("SELECT account_flow.details(?,?,?)::text",
                String.class, plan, a.getOrganizationId(), a.getId()));
    }

    private record Challenge(String issuer, UUID sub, String body, int version) {
        String nonce() throws GeneralSecurityException {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(body.getBytes(StandardCharsets.UTF_8)));
        }
    }

    private Challenge challenge(SafeAiUserPrincipal a, UUID p, String digest) {
        if (digest == null || !digest.matches("[a-f0-9]{64}")) throw new SecurityException("R6_CONTEXT");
        var c = Objects.requireNonNull(db("verifier").queryForObject(
                "SELECT issuer,sub,body,key_version FROM account_guard.challenge(?,?,?)",
                (rs,i) -> new Challenge(rs.getString(1),rs.getObject(2,UUID.class),rs.getString(3),rs.getInt(4)),
                p,a.getOrganizationId(),a.getId()));
        if (!config("issuer").equals(c.issuer())
                || !c.body().endsWith("|"+digest) || c.version()!=Integer.parseInt(config("version")))
            throw new SecurityException("R6_CONTEXT");
        return c;
    }

    Map<String,String> step(SafeAiUserPrincipal a, UUID p, String digest) throws GeneralSecurityException {
        var c = challenge(a,p,digest);
        return Map.of("issuer",c.issuer(),"nonce",c.nonce(),"client",config("client"));
    }

    private HttpRequest.Builder request(String url) {
        URI target = URI.create(url);
        if (!"https".equals(target.getScheme()) || target.getHost()==null || target.getUserInfo()!=null
                || target.getQuery()!=null || target.getFragment()!=null) throw new SecurityException("R6_URI");
        return HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(8));
    }

    // Отсутствие обязательных полей не должно приводить к ошибке сервера.
    static AccountProof.Step readStep(Jwt jwt) {
        var audience = jwt.getAudience();
        var methods = jwt.getClaimAsStringList("amr");
        if (audience == null || audience.size() != 1 || audience.getFirst() == null
                || audience.getFirst().isBlank() || methods == null || methods.isEmpty()
                || methods.stream().anyMatch(value -> value == null || value.isBlank())) {
            throw new SecurityException("R6_STEP_UP");
        }
        return new AccountProof.Step(jwt.getClaimAsString("iss"), jwt.getSubject(),
                audience.getFirst(), jwt.getClaimAsString("azp"),
                jwt.getClaimAsString("acr"),Set.copyOf(methods),
                jwt.getClaimAsInstant("auth_time"),jwt.getIssuedAt(),jwt.getExpiresAt(),
                jwt.getClaimAsString("nonce"),jwt.getId());
    }

    void approve(SafeAiUserPrincipal a, UUID p, String digest, String token) throws Exception {
        var c = challenge(a,p,digest);
        if (token==null || token.length()>16384) throw new SecurityException("R6_TOKEN");
        String keys = c.issuer()+"/protocol/openid-connect/certs";
        request(keys);
        var jwt = NimbusJwtDecoder.withJwkSetUri(keys).build().decode(token);
        var claims = readStep(jwt);
        AccountProof.validate(claims,config("issuer"),c.sub(),config("client"),c.nonce(),Instant.now());
        String payload = c.body()+"|"+claims.id();
        checkKey(c.version(),config("bao-token"));
        byte[] proof = sign(payload,c.version());
        checkKey(c.version(),config("bao-token"));
        AccountProof.validate(claims,config("issuer"),c.sub(),config("client"),c.nonce(),Instant.now());
        db("verifier").queryForObject("SELECT account_guard.accept(?,?,?,?,?,?)",Object.class,
                p,a.getOrganizationId(),a.getId(),c.body(),claims.id(),proof);
    }

    // Смена версии требует нового доверенного ключа и повторного согласования.
    void checkKey(int version,String token) throws Exception {
        var key = config("key");
        if (!key.matches("[a-z][a-z0-9_-]{1,63}") || version!=Integer.parseInt(config("version")))
            throw new SecurityException("R6_KEY");
        //noinspection UastIncorrectHttpHeaderInspection
        var req = request(config("bao")+"/v1/transit/keys/"+key).header("X-Vault-Token",token).GET().build();
        var result = http.send(req,HttpResponse.BodyHandlers.ofString());
        if (result.statusCode()!=200 || result.body().length()>262144) throw new SecurityException("R6_TRUST");
        var data = json.readTree(result.body()).path("data");
        var entry = data.path("keys").path(Integer.toString(version));
        if (!key.equals(data.path("name").asString()) || !"ed25519".equals(data.path("type").asString())
            || !data.path("latest_version").isIntegralNumber() || data.path("latest_version").asLong()!=version
            || !data.path("exportable").isBoolean() || data.path("exportable").asBoolean()
            || !data.path("allow_plaintext_backup").isBoolean() || data.path("allow_plaintext_backup").asBoolean())
            throw new SecurityException("R6_ROTATION");
        byte[] raw=Base64.getDecoder().decode(entry.path("public_key").asString());
        byte[] pin=Base64.getDecoder().decode(config("spki"));
        if (raw.length!=32 || pin.length!=44 || !MessageDigest.isEqual(Arrays.copyOfRange(pin,12,44),raw)
            || !HexFormat.of().formatHex(pin,0,12).equals("302a300506032b6570032100"))
            throw new SecurityException("R6_PIN");
    }

    byte[] sign(String payload,int version) throws Exception {
        String key = config("key");
        if (!key.matches("[a-z][a-z0-9_-]{1,63}")) throw new SecurityException("R6_KEY");
        var body = json.writeValueAsString(Map.of("key_version",version,
                "input",Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8))));
        // Пользовательский заголовок Transit, как в KnowledgeSignedWorkerIT.
        //noinspection UastIncorrectHttpHeaderInspection
        var req = request(config("bao")+"/v1/transit/sign/"+key)
                .header("X-Vault-Token",config("bao-token")).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var result = http.send(req,HttpResponse.BodyHandlers.ofString());
        if (result.statusCode()!=200 || result.body().length()>8192) throw new SecurityException("R6_TRANSIT");
        String signature = json.readTree(result.body()).path("data").path("signature").asString();
        return AccountProof.verify(config("spki"),version,payload,signature);
    }

    // Запуск только из отдельного процесса, без открытого HTTP-метода исполнения.
    void prepare(UUID p) throws Exception {
        int version=Integer.parseInt(config("version"));
        checkKey(version,config("bao-read-token"));
        var worker=db("worker");
        if (Boolean.TRUE.equals(worker.queryForObject("SELECT account_flow.completed(?,?)",Boolean.class,
                p,UUID.fromString(config("deployment"))))) return;
        var values=worker.query("SELECT payload FROM account_guard.proofs(?) ORDER BY payload",
                (rs,i)->rs.getString(1),p);
        if (values.size()!=2 || values.stream().anyMatch(value->!value.startsWith(
                "SAFEAI-R6-1|"+UUID.fromString(config("deployment"))+"|"+version+"|"+p+"|")))
            throw new SecurityException("R6_DEPLOYMENT");
        new AccountEvidence(env).write(p,"prepare",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(String.join("\n",values).getBytes(StandardCharsets.UTF_8))));
        checkKey(version,config("bao-read-token"));
        prepare(p,worker);
    }

    void prepare(UUID p, JdbcTemplate worker) {
        var valid = worker.query("SELECT payload,jti,proof,key_version FROM account_guard.proofs(?)",
                (rs,i) -> {
                    int version = rs.getInt(4);
                    if (version!=Integer.parseInt(config("version"))) throw new SecurityException("R6_VERSION");
                    return AccountProof.verify(config("spki"),version,rs.getString(1)+"|"+rs.getString(2),
                            "vault:v"+version+":"+Base64.getEncoder().encodeToString(rs.getBytes(3)));
                },p);
        if (valid.size()!=2) throw new SecurityException("R6_CONSENT");
        worker.queryForObject("SELECT account_guard.prepare_access(?)",Object.class,p);
    }

    private record Job(UUID id,String issuer,UUID sub,UUID lease) {}

    boolean dispatch() throws Exception {
        var db = db("dispatch");
        var jobs = db.query("SELECT plan_id,issuer,sub,lease FROM account_guard.claim_logout()",
                (rs,i)->new Job(rs.getObject(1,UUID.class),rs.getString(2),rs.getObject(3,UUID.class),rs.getObject(4,UUID.class)));
        if (jobs.isEmpty()) return false;
        var job = jobs.getFirst();
        if (!config("issuer").equals(job.issuer()) || !"isolated-realm".equals(config("realm-mode")))
            throw new SecurityException("R6_REALM");
        var realm = new AccountRealm(http,job.issuer(),config("logout-token"),config("client-uuids"));
        var evidence = new AccountEvidence(env);
        var binding=binding(db,job);
        evidence.write(job.id(),"disable",binding);
        if (!binding.equals(binding(db,job))) throw new SecurityException("R6_DRIFT");
        realm.disable(job.sub());
        if (!binding.equals(binding(db,job))) throw new SecurityException("R6_DRIFT");
        evidence.write(job.id(),"verified",binding);
        if (!binding.equals(binding(db,job))) throw new SecurityException("R6_DRIFT");
        db.queryForObject("SELECT account_flow.confirm_logout(?,?,?)",Object.class,job.id(),job.lease(),binding);
        return true;
    }

    private String binding(JdbcTemplate jdbc,Job job) {
        return Objects.requireNonNull(jdbc.queryForObject("""
                SELECT binding FROM account_flow.dispatch_binding(?,?) WHERE deployment=?
                """,String.class,job.id(),job.lease(),UUID.fromString(config("deployment"))));
    }
}
