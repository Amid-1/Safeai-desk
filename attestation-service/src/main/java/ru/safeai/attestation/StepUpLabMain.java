package ru.safeai.attestation;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

/** Interactive diagnostic for disposable synthetic actors, not an evidence issuer or HTTP API. */
final class StepUpLabMain {
    private StepUpLabMain() { }

    public static void main(String[] args) {
        if (args.length != 3 || System.console() == null) {
            System.err.println("DENIED: run the disposable live lab from an interactive terminal");
            System.exit(2);
            return;
        }
        char[] reader = null;
        char[] writer = null;
        char[] token = null;
        int status = 2;
        try {
            String url = args[0];
            if (!LocalDataSource.database(url).equals("safeai_attestation_lab")) throw new IllegalArgumentException("Lab DB required");
            reader = requiredEnv("SAFEAI_STEPUP_DISPOSABLE_READER");
            writer = requiredEnv("SAFEAI_STEPUP_DISPOSABLE_WRITER");
            var registry = new JdbcIdentityRegistry(new LocalDataSource(url, "safeai_idbind_reader", reader));
            var db = new JdbcStepUpLab(new LocalDataSource(url, "safeai_stepup_lab", writer));
            UUID owner = UUID.fromString(args[1]);
            UUID approver = UUID.fromString(args[2]);
            var pair = registry.readPair(owner, approver).orElseThrow();
            var clock = Clock.systemUTC();
            String pin = System.console().readLine("Independently obtained lab-identity v1 public key (base64): ");
            var signer = new LabTransitSigner(pin, clock);
            token = System.console().readPassword("Scoped lab-identity signing token (hidden, never root): ");
            if (token == null || token.length < 8) throw new IllegalArgumentException("Missing scoped token");
            UUID op = UUID.randomUUID();
            // Synthetic IDs only, intentionally not a V110 observation or trusted Candidate.
            var binding = new ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding(
                UUID.randomUUID(), pair.owner().organizationId(), pair.owner().userId(), UUID.randomUUID(),
                UUID.randomUUID(), pair.approver().userId(), 0,0,0,0,0,0,0,0,0,0,
                StepUpOidc.digest("synthetic intake"), StepUpOidc.digest("synthetic manifest"),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
            String digest = LabEvidence.context(op, pair, binding, 0);
            var browser = new LabBrowserOidc();
            UUID first = authenticate(db, browser, clock, pair, op, digest, "OWNER");
            UUID second = authenticate(db, browser, clock, pair, op, digest, "APPROVER");
            if (registry.readPair(owner, approver).filter(pair::equals).isEmpty())
                throw new IllegalStateException("Registry changed");
            var consumed = db.consume(op, digest, first, second);
            if (consumed.epoch() != pair.registryEpoch()) throw new IllegalStateException("Registry changed");
            Instant now = clock.instant();
            signer.signAndVerify(new LabEvidence(op, digest, first, second, consumed, now), token);
            if (registry.readPair(owner, approver).filter(pair::equals).isEmpty()
                || outsidePostSignWindow(clock.instant(), now, consumed.consumedAt()))
                throw new IllegalStateException("Post-sign check failed");
            System.out.println("STEP-UP LIVE LAB PASS: two verified OIDC events, committed consumption, external Ed25519");
            System.out.println("Synthetic operation only; no trusted SafeAI evidence or permit issued");
            status = 0;
        } catch (Exception failure) {
            System.err.println("STEP-UP LIVE LAB DENIED: failed input, source, authentication, storage or signing; no proof released");
        } finally {
            if (reader != null) Arrays.fill(reader, '\0');
            if (writer != null) Arrays.fill(writer, '\0');
            if (token != null) Arrays.fill(token, '\0');
        }
        System.exit(status);
    }

    static boolean outsidePostSignWindow(Instant now, Instant signedAt, Instant consumedAt) {
        return now.isBefore(signedAt) || !now.isBefore(consumedAt.plusSeconds(15));
    }

    private static UUID authenticate(JdbcStepUpLab db, LabBrowserOidc browser, Clock clock,
                                     IdentityBindingService.Pair pair, UUID operation, String digest,
                                     String actor) throws Exception {
        System.out.println("Authenticate " + actor + " using its own Keycloak account.");
        // Prompt before creating the challenge, not during its 120-second lifetime.
        if (!"START".equals(System.console().readLine("Type START when ready: ")))
            throw new IllegalStateException("Cancelled");
        UUID id = UUID.randomUUID();
        String nonce = LabBrowserOidc.random();
        Instant started = db.start(id, operation, digest, pair, actor, StepUpOidc.digest(nonce));
        var ref = "OWNER".equals(actor) ? pair.owner().reference() : pair.approver().reference();
        var verified = browser.authenticate(UUID.fromString(ref.subject()), nonce, started, clock);
        db.record(id, verified);
        System.out.println(actor + " step-up event committed");
        return id;
    }

    private static char[] requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || !value.matches("[A-Za-z0-9_-]{43}"))
            throw new IllegalArgumentException("Expected disposable launcher credential");
        return value.toCharArray();
    }
}
