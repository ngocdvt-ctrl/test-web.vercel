package ngocweb;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;

final class Database {
    private static HikariDataSource pool;
    private Database() {}

    /** Borrows a pooled connection; close() returns it to the pool. */
    static Connection connect() throws SQLException {
        return pool().getConnection();
    }

    // Created on first use so the static pages still work without a database.
    private static synchronized HikariDataSource pool() throws SQLException {
        if (pool == null) {
            HikariConfig config = config();
            config.setMaximumPoolSize(10);
            // Keep no idle connections for long, so Neon can suspend the database.
            config.setMinimumIdle(0);
            config.setIdleTimeout(60_000);
            config.setMaxLifetime(5 * 60_000);
            config.setConnectionTimeout(10_000);
            config.setInitializationFailTimeout(-1);
            pool = new HikariDataSource(config);
        }
        return pool;
    }

    private static HikariConfig config() throws SQLException {
        HikariConfig config = new HikariConfig();
        String value = System.getenv("DATABASE_URL");
        if (value == null || value.isBlank()) {
            throw new SQLException("DATABASE_URL is not configured");
        }
        if (value.startsWith("jdbc:")) {
            config.setJdbcUrl(value);
            return config;
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new SQLException("DATABASE_URL is invalid");
        }
        if (!"postgres".equals(uri.getScheme()) && !"postgresql".equals(uri.getScheme())) {
            throw new SQLException("DATABASE_URL must be a PostgreSQL URL");
        }
        if (uri.getRawUserInfo() != null) {
            String[] credentials = uri.getRawUserInfo().split(":", 2);
            config.setUsername(decode(credentials[0]));
            if (credentials.length == 2) config.setPassword(decode(credentials[1]));
        }
        String host = uri.getHost();
        if (host == null || uri.getRawPath() == null) throw new SQLException("Invalid DATABASE_URL");
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        String url = "jdbc:postgresql://" + host + (uri.getPort() < 0 ? "" : ":" + uri.getPort())
                + uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        config.setJdbcUrl(url);
        return config;
    }

    private static String decode(String value) {
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
