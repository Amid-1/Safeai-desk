// SafeAI-Desk/infra/knowledge/KnowledgeSignatureDrill.java
package ru.safeai.gateway.knowledge.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Изолированный тест совместимости SQL/Python/Java. Не является рабочим исполнителем. */
public class KnowledgeSignatureDrill {
    public static void main(String[] args) throws Exception {
        String envelope = Files.readString(Path.of(args[0]));
        String[] f = envelope.split("[|]", -1);
        var target = new KnowledgeSignedPermit.Target(UUID.fromString(args[1]), UUID.fromString(args[2]),
                UUID.fromString(args[3]), "BASE".equals(args[4]) ? null : UUID.fromString(args[4]),
                UUID.fromString(args[5]), Long.parseLong(args[6]));
        var trust = new KnowledgeSignedPermit.Trust(args[7], args[8], Integer.parseInt(args[9]),
                Long.parseLong(args[10]), args[11], args[12]);
        KnowledgeSignedPermit.verify(target, envelope, trust, Long.parseLong(args[13]));
    }
}
