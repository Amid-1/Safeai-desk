package ru.safeai.attestation;

import ru.safeai.gateway.erasure.ChatExecutionAuthorityReader;
import ru.safeai.gateway.erasure.ChatExecutionPermitVerifier.Binding;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.Properties;
import java.util.UUID;

/** A one-shot local process, not an HTTP service or a trusted attestation issuer. */
public final class AttestationLabMain {
    private AttestationLabMain() { }

    public static void main(String[] args) {
        if (args.length == 1 && "--help".equals(args[0])) {
            System.out.println("check <candidate.properties> : local metadata diagnostic only; no evidence or permit");
            return;
        }
        if (args.length != 2 || !"check".equals(args[0]) || System.console() == null) {
            System.err.println("DENIED: expected check <candidate.properties> in an interactive terminal");
            System.exit(2);
            return;
        }
        char[] registryPassword = null;
        char[] authorityPassword = null;
        int status = 2;
        try {
            var p = new Properties();
            try (var input = Files.newInputStream(Path.of(args[1]))) { p.load(input); }
            String registryUrl = p.getProperty("registryUrl");
            String authorityUrl = p.getProperty("authorityUrl");
            requireSeparateEndpoints(registryUrl, authorityUrl);
            var binding = new Binding(id(p,"requestId"), id(p,"organizationId"), id(p,"ownerId"),
                id(p,"chatId"), id(p,"reviewerId"), id(p,"executionApproverId"),
                n(p,"caseVersion"), n(p,"resourceVersion"), n(p,"reviewVersion"), n(p,"ownerTokenVersion"),
                n(p,"reviewerTokenVersion"), n(p,"approverTokenVersion"), n(p,"organizationAuthVersion"),
                n(p,"policyVersion"), n(p,"authorityEpoch"), n(p,"allHoldsEpoch"), p.getProperty("intakeDigest"),
                p.getProperty("manifestDigest"), id(p,"identityProofRef"), id(p,"manifestRef"), id(p,"decisionRef"));
            var owner = ref(p,"owner");
            var approver = ref(p,"approver");
            long hold = n(p,"holdRevision");
            registryPassword = System.console().readPassword("Registry reader password (hidden): ");
            authorityPassword = System.console().readPassword("V110 authority source password (hidden): ");
            var registry = new JdbcIdentityRegistry(new LocalDataSource(registryUrl,"safeai_idbind_reader",registryPassword));
            var authority = new ChatExecutionAuthorityReader(new LocalDataSource(authorityUrl,
                "safeai_erasure_authority_source",authorityPassword));
            var result = new IdentityBindingService(registry,authority::observe,Clock.systemUTC())
                .assess(binding,hold,owner,approver);
            System.out.println(result + ": no verified identity, evidence or permit issued");
            status = result == IdentityBindingService.Result.METADATA_MATCH_ONLY ? 0 : 2;
        } catch (Exception failure) {
            System.err.println("DENIED: invalid configuration or unavailable trusted source; no evidence issued");
        } finally {
            if (registryPassword != null) Arrays.fill(registryPassword,'\0');
            if (authorityPassword != null) Arrays.fill(authorityPassword,'\0');
        }
        System.exit(status);
    }

    static void requireSeparateEndpoints(String registryUrl, String authorityUrl) {
        if (!"safeai_attestation_lab".equals(LocalDataSource.database(registryUrl))
            || "safeai_attestation_lab".equals(LocalDataSource.database(authorityUrl))
            || LocalDataSource.port(registryUrl) == LocalDataSource.port(authorityUrl)) {
            throw new IllegalArgumentException("Separate local endpoints required");
        }
    }

    private static UUID id(Properties p, String key) {
        String value = p.getProperty(key);
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value) || id.equals(new UUID(0, 0))) {
            throw new IllegalArgumentException("Invalid configuration UUID");
        }
        return id;
    }
    private static long n(Properties p, String key) { return Long.parseLong(p.getProperty(key)); }
    private static IdentityBindingService.Reference ref(Properties p, String prefix) {
        return new IdentityBindingService.Reference(id(p,prefix+"BindingId"), p.getProperty(prefix+"Issuer"),
            p.getProperty(prefix+"Subject"), n(p,prefix+"EnrolledEpoch"));
    }
}
