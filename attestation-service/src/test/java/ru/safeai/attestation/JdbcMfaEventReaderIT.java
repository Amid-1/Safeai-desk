// SafeAI-Desk/attestation-service/src/test/java/ru/safeai/attestation/JdbcMfaEventReaderIT.java
package ru.safeai.attestation;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;

/** Real disposable PostgreSQL V8 path invoked exclusively by test_postgres.py. */
final class JdbcMfaEventReaderIT {
    private static String env(String key) {
        String value=System.getenv(key);
        if(value==null || value.isBlank()) throw new IllegalStateException("Missing disposable test input");
        return value;
    }

    private static void require(boolean value) {
        if(!value) throw new AssertionError("MFA event JDBC integration denied");
    }

    public static void main(String[] args) throws Exception {
        require(args.length==10);
        var operation=UUID.fromString(args[0]); var owner=UUID.fromString(args[2]); var approver=UUID.fromString(args[3]);
        String url=env("SAFEAI_MFA_IT_URL");
        var clock=Clock.systemUTC();
        var reader=JdbcMfaEventReader.local(url,env("SAFEAI_MFA_IT_READER").toCharArray(),clock);
        var rows=reader.read(operation,args[1],owner,approver).orElseThrow();
        require(rows.owner().event().equals(owner) && rows.approver().event().equals(approver)
            && rows.owner().subject().equals(UUID.fromString(args[4])) && rows.approver().subject().equals(UUID.fromString(args[5]))
            && rows.owner().nonceDigest().equals(args[6]) && rows.approver().nonceDigest().equals(args[8])
            && rows.owner().tokenDigest().equals(args[7]) && rows.approver().tokenDigest().equals(args[9]));
        var again=reader.read(operation,args[1],owner,approver).orElseThrow();
        require(rows.owner().equals(again.owner()) && rows.approver().equals(again.approver())
            && !again.observedAt().isBefore(rows.observedAt())
            && !rows.owner().authenticatedAt().isAfter(rows.approver().authenticatedAt())
            && !rows.approver().authenticatedAt().isAfter(rows.observedAt())
            && rows.observedAt().isBefore(rows.deadline()) && again.observedAt().isBefore(again.deadline()));
        var writer=new LocalDataSource(url,"safeai_stepup_lab",env("SAFEAI_MFA_IT_WRITER").toCharArray());
        var wrong=new JdbcMfaEventReader(writer,clock,System::nanoTime);
        require(wrong.read(operation,args[1],owner,approver).isEmpty());
        require(reader.read(operation,args[1],approver,owner).isEmpty());
        String wrongDigest=(args[1].charAt(0)=='f'?'e':'f')+args[1].substring(1);
        require(reader.read(operation,wrongDigest,owner,approver).isEmpty());
        require(clock.instant().isBefore(again.deadline()));
        System.out.println("MFA EVENT JDBC READY");
        try(var in=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            require("REVOKED".equals(in.readLine()) && clock.instant().isBefore(again.deadline()));
            require(reader.read(operation,args[1],owner,approver).isEmpty());
            require(clock.instant().isBefore(again.deadline()));
        }
        System.out.println("MFA EVENT READER JDBC POSTGRES PASS: exact commitments; fresh reads; denied writer and revocation; no PERMIT");
    }
}
