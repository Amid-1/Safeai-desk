// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/LabCanonicalMfaFixture.java
package ru.safeai.attestation;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Real disposable signatures; all actor, database, realm and KMS observations in this fixture are synthetic. */
public final class LabCanonicalMfaFixture implements AutoCloseable {
    private static final HexFormat HEX=HexFormat.of();
    private static final String REALM="a".repeat(64), NONCE_OWNER="A".repeat(43), NONCE_APPROVER="B".repeat(43);
    static final Instant NOW=LabCanonicalAdmissionFixture.NOW;
    public final LabCanonicalAdmissionFixture base;
    public final LabCanonicalMfaAdmission admission;
    public boolean missingRows, mismatchRows, policyLost, realmChanged;
    int records;
    enum Mode { VALID, MISSING_AMR, WRONG_AMR, DUPLICATE_AMR, WRONG_SUBJECT, WRONG_NONCE, WRONG_KEY,
        WRONG_POLICY_PIN, INVALID_POLICY_SIGNATURE, REALM_DRIFT, POST_RECORD_POLICY_LOSS, AMBIGUOUS_RECORD }

    public LabCanonicalMfaFixture() throws Exception { this(Mode.VALID); }

    LabCanonicalMfaFixture(Mode mode) throws Exception {
        base=new LabCanonicalAdmissionFixture();
        try {
            var generator=KeyPairGenerator.getInstance("RSA"); generator.initialize(2048); var rsa=generator.generateKeyPair();
            var reviewer=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            RSAPublicKey key=(RSAPublicKey)rsa.getPublic();
            String jwks="{\"keys\":[{\"kid\":\"lab-mfa\",\"kty\":\"RSA\",\"alg\":\"RS256\",\"use\":\"sig\",\"n\":\""
                +unsigned(key.getModulus().toByteArray())+"\",\"e\":\""+unsigned(key.getPublicExponent().toByteArray())+"\"}]}";
            var approved=new LabCanonicalMfaPolicy.Policy(base.pin.deploymentId(),1,REALM,"lab-mfa",
                mode==Mode.WRONG_KEY?"b".repeat(64):sha(key.getEncoded()),NOW.minusSeconds(120),NOW.plusSeconds(60));
            var pin=LabCanonicalMfaPolicy.pin(approved);
            byte[] signature=sign(reviewer,LabCanonicalMfaPolicy.bytes(approved),"Ed25519");
            if(mode==Mode.INVALID_POLICY_SIGNATURE) signature[0]^=1;
            var signed=new LabCanonicalMfaPolicy.Signed(approved,HEX.formatHex(signature));
            var policy=new LabCanonicalMfaPolicy(base.pin.deploymentId(),HEX.formatHex(reviewer.getPublic().getEncoded()),
                sha(reviewer.getPublic().getEncoded()),()->policyLost?null:signed,
                ()->mode==Mode.WRONG_POLICY_PIN?new LabCanonicalMfaPolicy.Pin(pin.deployment(),pin.revision(),"c".repeat(64)):pin,
                ()->new LabCanonicalMfaPolicy.RealmObservation(realmChanged||mode==Mode.REALM_DRIFT?"b".repeat(64):REALM,
                    clock().instant(),clock().instant().plusSeconds(15)),clock());
            var committed=new ArrayList<LabCanonicalMfaSession.Event>();
            var ids=List.of(base.ownerEvent,base.approverEvent).iterator();
            var nonces=List.of(NONCE_OWNER,NONCE_APPROVER).iterator();
            var intent=base.prepared.intent();
            var session=new LabCanonicalMfaSession(intent,policy,new LabCanonicalMfaSession.Recorder() {
                UUID event;
                LabCanonicalMfaSession.Role role;
                @Override public Instant start(UUID id,UUID operation,String digest,IdentityBindingService.Pair actors,
                                               String actor,String nonceDigest) {
                    if(!operation.equals(intent.operation()) || !actors.equals(intent.state().pair())) throw new AssertionError("Wrong intent");
                    event=id; role=LabCanonicalMfaSession.Role.valueOf(actor);
                    return clock().instant();
                }
                @Override public void record(UUID id,StepUpOidc.Verified verified) throws Exception {
                    if(!id.equals(event)) throw new AssertionError("Wrong event");
                    records++;
                    // Simulated independent SQL event rows; the real path must read these
                    // from the actual committed DB rather than the retained session.
                    committed.add(new LabCanonicalMfaSession.Event(intent.operation(),intent.digest(),id,role,
                        verified.subject(),verified.nonceDigest(),verified.tokenDigest(),verified.authenticatedAt()));
                    if(mode==Mode.AMBIGUOUS_RECORD) throw new java.io.IOException("Simulated lost commit ack");
                    if(mode==Mode.POST_RECORD_POLICY_LOSS) policyLost=true;
                    setTime(role==LabCanonicalMfaSession.Role.OWNER?base.approverAuth:NOW);
                }
            },(subject,nonce,started,clock)->verified(rsa,jwks,subject,nonce,started,mode,clock),
                clock(),ids::next,nonces::next);
            setTime(base.ownerAuth);
            var pair=session.authenticate();
            if(session.authenticate().isPresent()) throw new AssertionError("Session reused");
            setTime(NOW);
            admission=pair.isEmpty()?null:new LabCanonicalMfaAdmission(base.prepared,base.bundle,pair.orElseThrow(),
                base.semantic,policy,(operation,digest,owner,approver)->{
                    if(missingRows) return Optional.empty();
                    if(!operation.equals(intent.operation()) || !digest.equals(intent.digest())
                        || !owner.equals(base.ownerEvent) || !approver.equals(base.approverEvent)) return Optional.empty();
                    var first=committed.getFirst();
                    if(mismatchRows) first=new LabCanonicalMfaSession.Event(first.operation(),first.intentDigest(),first.event(),
                        first.role(),first.subject(),first.nonceDigest(),"c".repeat(64),first.authenticatedAt());
                    return Optional.of(new LabCanonicalMfaAdmission.EventRows(first,committed.get(1),clock().instant(),
                        clock().instant().plusSeconds(15)));
                },clock());
        } catch (Exception | Error failure) {
            try { base.close(); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public Clock clock() { return base.clock; }
    private void setTime(Instant instant) { ((LabCryptographicEvidenceV3Test.MutableClock)base.clock).now=instant; }

    private static StepUpOidc.Verified verified(KeyPair rsa,String jwks,UUID subject,String nonce,
                                               Instant started,Mode mode,Clock clock) throws Exception {
        String amr=switch(mode) {
            case MISSING_AMR -> "";
            case WRONG_AMR -> ",\"amr\":[\"mfa\",\"pwd\",\"otp\"]";
            case DUPLICATE_AMR -> ",\"amr\":[\"pwd\",\"mfa\",\"webauthn\",\"webauthn\"]";
            default -> ",\"amr\":[\"webauthn\",\"pwd\",\"mfa\"]";
        };
        String claims="{\"iss\":\""+StepUpOidc.ISSUER+"\",\"aud\":\""+StepUpOidc.CLIENT+"\",\"sub\":\""
            +(mode==Mode.WRONG_SUBJECT?UUID.randomUUID():subject)+"\",\"nonce\":\""
            +(mode==Mode.WRONG_NONCE?"Z".repeat(43):nonce)+"\",\"acr\":\"2\",\"auth_time\":"+started.getEpochSecond()
            +",\"iat\":"+started.getEpochSecond()+",\"exp\":"+NOW.plusSeconds(60).getEpochSecond()+amr+"}";
        String payload=StepUpOidc.urlEncode("{\"alg\":\"RS256\",\"kid\":\"lab-mfa\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
            +"."+StepUpOidc.urlEncode(claims.getBytes(StandardCharsets.UTF_8));
        String jwt=payload+"."+StepUpOidc.urlEncode(sign(rsa,payload.getBytes(StandardCharsets.US_ASCII),"SHA256withRSA"));
        return StepUpOidc.validate(jwt,jwks.getBytes(StandardCharsets.UTF_8),subject,nonce,started,clock.instant());
    }

    private static byte[] sign(KeyPair key,byte[] bytes,String algorithm) throws Exception {
        var signature=Signature.getInstance(algorithm); signature.initSign(key.getPrivate()); signature.update(bytes); return signature.sign();
    }
    private static String unsigned(byte[] bytes) {
        return StepUpOidc.urlEncode(bytes[0]==0?Arrays.copyOfRange(bytes,1,bytes.length):bytes);
    }
    private static String sha(byte[] bytes) throws Exception { return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    @Override public void close() throws java.io.IOException { base.close(); }
}
