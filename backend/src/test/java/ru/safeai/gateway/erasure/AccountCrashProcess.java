// SafeAI-Desk/backend/src/test/java/ru/safeai/gateway/erasure/AccountCrashProcess.java
package ru.safeai.gateway.erasure;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.env.MockEnvironment;
import java.io.DataInputStream;
import java.sql.DriverManager;
import java.util.UUID;

// Дочерняя JVM теста. Родитель сверяет результат только по журналу PostgreSQL.
public final class AccountCrashProcess {
    public static void main(String[] args) throws Exception {
        var input = new DataInputStream(System.in);
        try (var connection = DriverManager.getConnection(input.readUTF(), input.readUTF(), input.readUTF())) {
            if (!"safeai_r6_disposable".equals(connection.getCatalog())) throw new IllegalStateException();
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection,true));
            jdbc.execute("SET SESSION AUTHORIZATION safeai_account_worker");
            connection.setAutoCommit(false);
            var env = new MockEnvironment().withProperty("safeai.r6.isolated","true")
                    .withProperty("safeai.r6.version","1").withProperty("safeai.r6.spki",args[1]);
            env.setActiveProfiles("dev");
            new AccountLifecycleService(env).prepare(UUID.fromString(args[0]),jdbc);
            if ("before".equals(args[2])) Runtime.getRuntime().halt(70);
            connection.commit();
            Runtime.getRuntime().halt(71);
        }
    }
}
