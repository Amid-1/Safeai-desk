// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/AccountEvidence.java
package ru.safeai.gateway.erasure;

import io.minio.*;
import io.minio.messages.RetentionMode;
import org.springframework.core.env.Environment;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

// Отдельный бакет с default COMPLIANCE retention. Роли не должны иметь DeleteObject.
final class AccountEvidence {
    private final MinioClient store;
    private final String bucket;
    private final UUID deployment;

    AccountEvidence(Environment env) {
        var prefix = "safeai.r6.journal-";
        var endpoint = URI.create(env.getRequiredProperty(prefix+"endpoint"));
        if (!"https".equals(endpoint.getScheme()) || endpoint.getHost()==null || endpoint.getUserInfo()!=null
                || endpoint.getFragment()!=null || endpoint.getQuery()!=null) throw new SecurityException("R6_STORE");
        bucket = env.getRequiredProperty(prefix+"bucket");
        deployment = UUID.fromString(env.getRequiredProperty("safeai.r6.deployment"));
        store = MinioClient.builder().endpoint(endpoint.toString()).credentials(
                env.getRequiredProperty(prefix+"access"),env.getRequiredProperty(prefix+"secret")).build();
    }

    String write(UUID plan, String stage, String binding) throws Exception {
        if (!Set.of("prepare","disable","verified").contains(stage) || !binding.matches("[0-9a-f]{64}"))
            throw new SecurityException("R6_EVENT");
        String key = "r6/"+deployment+"/"+plan+"/"+stage;
        byte[] content = ("SAFEAI-R6-EVIDENCE-1|"+deployment+"|"+plan+"|"+stage+"|"+binding)
                .getBytes(StandardCharsets.US_ASCII);
        var put = store.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                .stream(new ByteArrayInputStream(content),content.length,-1).contentType("text/plain").build());
        var version = put.versionId();
        if (version==null || version.isBlank() || "null".equals(version)) throw new SecurityException("R6_UNVERSIONED");
        var retention = store.getObjectRetention(GetObjectRetentionArgs.builder().bucket(bucket)
                .object(key).versionId(version).build());
        if (retention==null || retention.mode()!=RetentionMode.COMPLIANCE || retention.retainUntilDate()==null
                || retention.retainUntilDate().toInstant().isBefore(Instant.now().plus(Duration.ofDays(30))))
            throw new SecurityException("R6_RETENTION");
        try (var stream = store.getObject(GetObjectArgs.builder().bucket(bucket).object(key).versionId(version).build())) {
            if (!MessageDigest.isEqual(content,stream.readNBytes(content.length+1)))
                throw new SecurityException("R6_EVIDENCE");
        }
        return version;
    }
}
