package ru.safeai.attestation;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

final class StepUpLabTest {
    private static final Instant START = Instant.parse("2026-11-28T12:00:00Z");
    private static final Instant NOW = START.plusSeconds(10);
    private static final UUID SUBJECT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final String NONCE = "A".repeat(43);
    private static final String HEADER = "{\"alg\":\"RS256\",\"kid\":\"lab\",\"typ\":\"JWT\"}";
    private static final String CLAIMS = "{\"iss\":\"" + StepUpOidc.ISSUER + "\",\"sub\":\"" + SUBJECT
        + "\",\"aud\":\"" + StepUpOidc.CLIENT + "\",\"azp\":\"" + StepUpOidc.CLIENT + "\",\"nonce\":\"" + NONCE
        + "\",\"acr\":\"2\",\"auth_time\":" + START.getEpochSecond() + ",\"iat\":" + NOW.getEpochSecond()
        + ",\"exp\":" + NOW.plusSeconds(60).getEpochSecond() + "}";
    private static KeyPair rsa;
    private static String jwks;
    private static int count;

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void pass(String name, Checked body) throws Exception {
        body.run(); count++; System.out.println("PASS " + name);
    }
    private static void deny(String name, Checked body) {
        try { body.run(); }
        catch (IllegalArgumentException | java.nio.charset.CharacterCodingException | java.security.SignatureException expected) {
            count++; System.out.println("PASS DENIED " + name); return;
        } catch (Exception unexpected) {
            throw new AssertionError("Unexpected failure: " + name, unexpected);
        }
        throw new AssertionError("Expected denial: " + name);
    }
    private static void check(boolean result) { if (!result) throw new AssertionError("Check failed"); }
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static String encode(String s) { return StepUpOidc.urlEncode(bytes(s)); }
    private static String unsigned(java.math.BigInteger n) {
        byte[] b = n.toByteArray();
        return StepUpOidc.urlEncode(b[0] == 0 ? Arrays.copyOfRange(b,1,b.length) : b);
    }
    private static String jwt(String header, String claims) throws Exception {
        String part = encode(header) + "." + encode(claims);
        var signer = Signature.getInstance("SHA256withRSA"); signer.initSign(rsa.getPrivate());
        signer.update(bytes(part)); return part + "." + StepUpOidc.urlEncode(signer.sign());
    }
    private static StepUpOidc.Verified verify(String h, String c, String keys) throws Exception {
        return StepUpOidc.validate(jwt(h,c), bytes(keys), SUBJECT, NONCE, START, NOW);
    }
    private static void badClaim(String name, String from, String to) {
        String mutated = CLAIMS.replace(from,to);
        check(!CLAIMS.equals(mutated));
        deny(name, () -> verify(HEADER, mutated,jwks));
    }
    public static void main(String[] args) throws Exception {
        if (runChecks() != 36) throw new AssertionError("Unexpected check count");
    }

    private static String setupRsa() throws Exception {
        var gen = KeyPairGenerator.getInstance("RSA"); gen.initialize(2048); rsa = gen.generateKeyPair();
        var key = (RSAPublicKey) rsa.getPublic();
        String entry = "{\"kid\":\"lab\",\"kty\":\"RSA\",\"alg\":\"RS256\",\"use\":\"sig\",\"n\":\""
            + unsigned(key.getModulus()) + "\",\"e\":\"" + unsigned(key.getPublicExponent()) + "\"}";
        jwks = "{\"keys\":[" + entry + "]}";
        return entry;
    }

    static StepUpOidc.Verified verifiedFixture() throws Exception {
        setupRsa();
        return verify(HEADER, CLAIMS, jwks);
    }

    static int runChecks() throws Exception {
        count = 0;
        String entry = setupRsa();
        pass("signed OIDC token", () -> {
            var v = verify(HEADER,CLAIMS,jwks);
            check(v.subject().equals(SUBJECT) && v.authenticatedAt().equals(START)
                && v.nonceDigest().equals(StepUpOidc.digest(NONCE)) && v.tokenDigest().matches("[0-9a-f]{64}"));
        });
        badClaim("wrong issuer",StepUpOidc.ISSUER,"http://other.invalid");
        badClaim("wrong subject",SUBJECT.toString(),UUID.randomUUID().toString());
        badClaim("wrong audience","\"aud\":\""+StepUpOidc.CLIENT,"\"aud\":\"other");
        badClaim("wrong azp","\"azp\":\""+StepUpOidc.CLIENT,"\"azp\":\"other");
        badClaim("wrong nonce",NONCE,"B".repeat(43));
        badClaim("wrong ACR","\"acr\":\"2\"","\"acr\":\"1\"");
        badClaim("numeric ACR","\"acr\":\"2\"","\"acr\":2");
        badClaim("stale authentication","\"auth_time\":"+START.getEpochSecond(),"\"auth_time\":"+START.minusSeconds(1).getEpochSecond());
        badClaim("future issue","\"iat\":"+NOW.getEpochSecond(),"\"iat\":"+NOW.plusSeconds(1).getEpochSecond());
        badClaim("expired token","\"exp\":"+NOW.plusSeconds(60).getEpochSecond(),"\"exp\":"+NOW.getEpochSecond());
        badClaim("long lifetime","\"exp\":"+NOW.plusSeconds(60).getEpochSecond(),"\"exp\":"+NOW.plusSeconds(301).getEpochSecond());
        badClaim("fractional time","\"iat\":"+NOW.getEpochSecond(),"\"iat\":"+NOW.getEpochSecond()+".0");
        deny("future nbf", () -> verify(HEADER, CLAIMS.substring(0,CLAIMS.length()-1)+",\"nbf\":"+NOW.plusSeconds(1).getEpochSecond()+"}",jwks));
        deny("duplicate claim", () -> verify(HEADER,CLAIMS.substring(0,CLAIMS.length()-1)+",\"acr\":\"2\"}",jwks));
        deny("algorithm confusion", () -> verify(HEADER.replace("RS256","none"),CLAIMS,jwks));
        deny("header key injection", () -> verify(HEADER.replace("\"typ\":\"JWT\"","\"jku\":\"http://other.invalid\""),CLAIMS,jwks));
        deny("unknown kid", () -> verify(HEADER.replace("\"lab\"","\"unknown\""),CLAIMS,jwks));
        deny("duplicate kid", () -> verify(HEADER,CLAIMS,"{\"keys\":["+entry+","+entry+"]}"));
        deny("tampered signature", () -> {
            String t=jwt(HEADER,CLAIMS); StepUpOidc.validate(t.substring(0,t.lastIndexOf('.')+1)+"AAAA",bytes(jwks),SUBJECT,NONCE,START,NOW);
        });
        deny("expired challenge", () -> StepUpOidc.validate(jwt(HEADER,CLAIMS),bytes(jwks),SUBJECT,NONCE,START,START.plusSeconds(120)));
        deny("invalid UTF8", () -> StrictJson.object(new byte[]{(byte)0xc3,(byte)0x28}));
        deny("duplicate escaped JSON key", () -> StrictJson.object(bytes("{\"a\":1,\"\\u0061\":2}")));
        deny("noncanonical JSON number", () -> StrictJson.object(bytes("{\"a\":01}")));
        var ed = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] spki = ed.getPublic().getEncoded();
        var transit = new LabTransitSigner(Base64.getEncoder().encodeToString(Arrays.copyOfRange(spki,spki.length-32,spki.length)),Clock.fixed(NOW,ZoneOffset.UTC));
        var consumed = new JdbcStepUpLab.Consumed(2,START,START.plusSeconds(1),NOW.minusSeconds(1));
        UUID op=UUID.randomUUID(), a=UUID.randomUUID(), b=UUID.randomUUID();
        var evidence = new LabEvidence(op,"a".repeat(64),a,b,consumed,NOW);
        var sign = Signature.getInstance("Ed25519"); sign.initSign(ed.getPrivate()); sign.update(evidence.bytes());
        String signature="vault:v1:"+Base64.getEncoder().encodeToString(sign.sign());
        pass("Ed25519 external response format and pin", () -> check(transit.verify(evidence,signature)));
        pass("wrong signature version denied", () -> check(!transit.verify(evidence,signature.replace("v1:","v2:"))));
        pass("tampered evidence denied", () -> check(!transit.verify(new LabEvidence(op,"b".repeat(64),a,b,consumed,NOW),signature)));
        deny("duplicate event", () -> new LabEvidence(op,"a".repeat(64),a,a,consumed,NOW));
        deny("late signature", () -> new LabEvidence(op,"a".repeat(64),a,b,consumed,consumed.consumedAt().plusSeconds(15)));
        deny("wrong pin length", () -> new LabTransitSigner("AAAA",Clock.systemUTC()));
        deny("non-loopback HTTP", () -> LabHttp.exchange("http://example.invalid:18200/v1/transit/sign/lab-identity",null,null,null));
        var org = UUID.randomUUID();
        var owner = new IdentityBindingService.Active(new IdentityBindingService.Reference(UUID.randomUUID(),
            StepUpOidc.ISSUER, SUBJECT.toString(), 1), org, UUID.randomUUID());
        var approver = new IdentityBindingService.Active(new IdentityBindingService.Reference(UUID.randomUUID(),
            StepUpOidc.ISSUER, UUID.randomUUID().toString(), 2), org, UUID.randomUUID());
        var pair = new IdentityBindingService.Pair(owner, approver, 2);
        var binding = new ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding(UUID.randomUUID(), org,
            owner.userId(), UUID.randomUUID(), UUID.randomUUID(), approver.userId(), 1,2,3,4,5,6,7,8,9,10,
            "a".repeat(64), "b".repeat(64), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        String context = LabEvidence.context(op,pair,binding,1);
        pass("deterministic full binding digest", () -> check(context.equals(LabEvidence.context(op,pair,binding,1))));
        pass("hold revision changes context", () -> check(!context.equals(LabEvidence.context(op,pair,binding,2))));
        pass("registry epoch changes context", () -> check(!context.equals(LabEvidence.context(op,
            new IdentityBindingService.Pair(owner,approver,3),binding,1))));
        pass("operation UUID changes context", () -> check(!context.equals(LabEvidence.context(UUID.randomUUID(),pair,binding,1))));
        deny("swapped actor binding context", () -> LabEvidence.context(op,
            new IdentityBindingService.Pair(approver,owner,2),binding,1));
        System.out.println("STEP-UP JAVA PASS: " + count + " checks; lab diagnostic only");
        return count;
    }
}
