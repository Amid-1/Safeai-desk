package ru.safeai.attestation;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Objects;
import java.util.Properties;
import java.util.logging.Logger;

/** Local-only diagnostic adapter. No connection pool, production TLS or credential provider. */
final class LocalDataSource implements DataSource {
    private final String url;
    private final Properties properties = new Properties();

    LocalDataSource(String url, String user, char[] password) {
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{1,5}/[a-z][a-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("Only explicit IPv4 loopback JDBC URL is allowed");
        }
        this.url = url;
        properties.setProperty("user", Objects.requireNonNull(user));
        properties.setProperty("password", new String(Objects.requireNonNull(password)));
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", "6");
        properties.setProperty("sslmode", "disable");
        properties.setProperty("ApplicationName", "safeai-identity-binding-lab");
    }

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
