package ru.safeai.gateway.erasure;

import ru.safeai.gateway.erasure.MessageExecutionPermitVerifier.Scope;
import ru.safeai.gateway.erasure.MessageTrustGuard.Receipt;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

/**
 * Independent post-commit reader for the disposable lab. Never share the writer
 * pool or credentials. The caller must bound acquisition at the DataSource.
 * A missing or unreadable receipt leaves the attempt burned and unconfirmed.
 */
public final class MessageTrustReceiptReader implements MessageTrustGuard.Receipts {
    private static final String SQL = """
            SELECT j.operation_id,j.permit_id,j.tenant_id,j.owner_id,j.chat_id,j.message_id,
                   j.scope,j.request_id,encode(j.permit_digest,'hex') AS commitment,j.outcome
            FROM ONLY public.message_journal_r3b j
            WHERE j.operation_id=? AND j.outcome='LOCAL_CONTENT_MASKED'
              AND octet_length(j.permit_digest)=32
              AND current_database()='safeai_message_source_disposable' AND NOT pg_is_in_recovery()
              AND current_setting('server_version_num')::int BETWEEN 160000 AND 169999
              AND current_setting('transaction_isolation')='read committed'
              AND current_setting('transaction_read_only')='on'
              AND session_user='safeai_message_receipt_reader_lab' AND current_user=session_user
              AND EXISTS (SELECT FROM pg_roles r WHERE r.rolname=session_user AND r.rolcanlogin
                  AND (r.rolvaliduntil IS NULL OR r.rolvaliduntil>statement_timestamp())
                  AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication
                      OR r.rolbypassrls OR r.rolinherit)
                  AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member=r.oid OR m.roleid=r.oid))
              AND has_database_privilege(session_user,current_database(),'CONNECT')
              AND NOT has_database_privilege(session_user,current_database(),'CREATE,TEMP,CONNECT WITH GRANT OPTION')
              AND has_schema_privilege(session_user,'public','USAGE')
              AND NOT has_schema_privilege(session_user,'public','CREATE,USAGE WITH GRANT OPTION')
              AND NOT EXISTS (SELECT FROM pg_namespace n WHERE n.nspname NOT IN
                    ('pg_catalog','information_schema','pg_toast','public')
                  AND n.nspname !~ '^pg_(temp|toast_temp)_[0-9]+$'
                  AND has_schema_privilege(session_user,n.oid,'USAGE,CREATE'))
              AND NOT EXISTS (SELECT FROM pg_shdepend d WHERE d.refclassid='pg_authid'::regclass
                  AND d.refobjid=session_user::regrole AND d.deptype='o')
              AND NOT EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
                  WHERE a.grantee=session_user::regrole)
              AND NOT EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
                  WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast')
                  AND has_function_privilege(session_user,p.oid,'EXECUTE'))
              AND NOT EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                  WHERE n.nspname NOT IN ('pg_catalog','information_schema','pg_toast')
                  AND CASE WHEN c.relkind IN ('r','p','v','m','f') THEN
                   has_table_privilege(session_user,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
                   OR has_any_column_privilege(session_user,c.oid,'INSERT,UPDATE,REFERENCES')
                   OR (c.oid<>'public.message_journal_r3b'::regclass
                       AND has_any_column_privilege(session_user,c.oid,'SELECT'))
                   WHEN c.relkind='S' THEN has_sequence_privilege(session_user,c.oid,'USAGE,SELECT,UPDATE')
                   ELSE false END)
              AND EXISTS (SELECT FROM pg_class c WHERE c.oid='public.message_journal_r3b'::regclass
                   AND c.relowner='safeai_migrator'::regrole AND c.relkind='r' AND c.relpersistence='p'
                   AND NOT (c.relrowsecurity OR c.relforcerowsecurity OR c.relispartition))
              AND NOT EXISTS (SELECT FROM pg_attribute a WHERE a.attrelid='public.message_journal_r3b'::regclass
                  AND a.attnum>0 AND NOT a.attisdropped AND (
                     has_column_privilege(session_user,a.attrelid,a.attnum,'SELECT WITH GRANT OPTION')
                     OR has_column_privilege(session_user,a.attrelid,a.attnum,'SELECT') IS DISTINCT FROM
                        (a.attname IN ('operation_id','permit_id','tenant_id','owner_id','chat_id','message_id',
                                       'scope','request_id','permit_digest','outcome'))))
            """;

    private final DataSource source;

    public MessageTrustReceiptReader(DataSource source) {
        this.source = Objects.requireNonNull(source);
    }

    @Override public Receipt read(UUID operation) {
        if (operation == null || operation.equals(new UUID(0, 0)) || Thread.currentThread().isInterrupted()) return null;
        long start = System.nanoTime();
        Receipt receipt;
        try (Connection c = source.getConnection()) {
            MessageReadTransaction.begin(c);
            try (var config = c.createStatement()) {
                config.setQueryTimeout(5);
                config.execute("SET LOCAL search_path=pg_catalog,pg_temp");
            }
            try (var s = c.prepareStatement(SQL)) {
                s.setQueryTimeout(5);
                s.setMaxRows(2);
                s.setObject(1, operation);
                try (var rows = s.executeQuery()) {
                    if (!rows.next()) return null;
                    receipt = new Receipt(rows.getObject("operation_id", UUID.class),
                            rows.getObject("permit_id", UUID.class), rows.getObject("tenant_id", UUID.class),
                            rows.getObject("owner_id", UUID.class), rows.getObject("chat_id", UUID.class),
                            rows.getObject("message_id", UUID.class), Scope.valueOf(rows.getString("scope")),
                            rows.getObject("request_id", UUID.class), rows.getString("commitment"),
                            rows.getString("outcome"));
                    if (!operation.equals(receipt.operation()) || rows.next()) return null;
                }
            }
            c.commit();
        } catch (SQLException | RuntimeException denied) {
            return null;
        }
        long elapsed = System.nanoTime() - start;
        return elapsed >= 0 && elapsed < 5_000_000_000L && !Thread.currentThread().isInterrupted() ? receipt : null;
    }
}
