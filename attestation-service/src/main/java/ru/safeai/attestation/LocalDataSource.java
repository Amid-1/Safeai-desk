package ru.safeai.attestation;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.logging.Logger;

/** Local-only diagnostic adapter. No connection pool, production TLS or credential provider. */
final class LocalDataSource implements DataSource {
    private static final Pattern URL = Pattern.compile(
        "jdbc:postgresql://127\\.0\\.0\\.1:([1-9][0-9]{0,4})/([a-z][a-z0-9_]{0,62})");
    private final String url;
    private final Properties properties = new Properties();

    LocalDataSource(String url, String user, char[] password) {
        this(url, user, password, false);
    }

    static LocalDataSource receiptReader(String url, char[] password) {
        if (!"safeai_attestation_lab".equals(database(url))) {
            throw new IllegalArgumentException("Expected disposable Attestation database");
        }
        return new LocalDataSource(url, "safeai_receipt_reader", password, true);
    }

    static LocalDataSource mfaEventReader(String url, char[] password) {
        if (!"safeai_attestation_lab".equals(database(url))) {
            throw new IllegalArgumentException("Expected disposable Attestation database");
        }
        var source = new LocalDataSource(url, "safeai_mfa_event_reader", password, true);
        source.properties.setProperty("ApplicationName", "safeai-mfa-event-reader-lab");
        return source;
    }

    static LocalDataSource backendReader(String url, String role, char[] password) {
        if (!"safeai_v106_disposable".equals(database(url))
            || !("safeai_erasure_authority_source".equals(role) || "safeai_erasure_inventory_source".equals(role))) {
            throw new IllegalArgumentException("Expected disposable Backend source role");
        }
        var source = new LocalDataSource(url, role, password);
        source.properties.setProperty("readOnly", "true");
        source.properties.setProperty("readOnlyMode", "always");
        source.properties.setProperty("ApplicationName", "safeai-independent-admission-lab");
        return source;
    }

    private LocalDataSource(String url, String user, char[] password, boolean receiptReader) {
        database(url);
        if (user == null || !user.matches("[a-z][a-z0-9_]{0,62}") || password == null
            || password.length == 0 || password.length > 4096) {
            throw new IllegalArgumentException("Invalid local credentials");
        }
        for (char ch : password) {
            if (ch == 0) throw new IllegalArgumentException("Invalid local credentials");
        }
        this.url = url;
        properties.setProperty("user", user);
        properties.setProperty("password", new String(password));
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", "6");
        properties.setProperty("sslmode", "disable");
        properties.setProperty("ApplicationName", receiptReader
            ? "safeai-committed-receipt-lab" : "safeai-identity-binding-lab");
        // pgJDBC's default transaction mode does not enforce read-only in autocommit.
        if (receiptReader) properties.setProperty("readOnlyMode", "always");
    }

    private static java.util.regex.Matcher endpoint(String url) {
        if (url == null) throw new IllegalArgumentException("Missing JDBC URL");
        var match = URL.matcher(url);
        if (!match.matches() || Integer.parseInt(match.group(1)) > 65535) {
            throw new IllegalArgumentException("Only explicit IPv4 loopback JDBC URL is allowed");
        }
        return match;
    }

    static String database(String url) { return endpoint(url).group(2); }
    static int port(String url) { return Integer.parseInt(endpoint(url).group(1)); }

    @Override public Connection getConnection() throws SQLException {
        return DriverManager.getConnection(url, properties);
    }
    @Override public Connection getConnection(String user, String password) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }
    @Override public PrintWriter getLogWriter() { return null; }
    @Override public void setLogWriter(PrintWriter out) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setLoginTimeout(int seconds) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public int getLoginTimeout() { return 5; }
    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
    @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public boolean isWrapperFor(Class<?> iface) { return false; }
}
