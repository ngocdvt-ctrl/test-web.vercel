package vn.ngoc.web;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

final class Database {
    private Database() {}

    static Connection connect() throws SQLException {
        String value = System.getenv("DATABASE_URL");
        if (value == null || value.isBlank()) {
            throw new SQLException("DATABASE_URL is not configured");
        }
        if (value.startsWith("jdbc:")) {
            return DriverManager.getConnection(value);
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
        Properties properties = new Properties();
        if (uri.getRawUserInfo() != null) {
            String[] credentials = uri.getRawUserInfo().split(":", 2);
            properties.setProperty("user", decode(credentials[0]));
            if (credentials.length == 2) properties.setProperty("password", decode(credentials[1]));
        }
        String host = uri.getHost();
        if (host == null || uri.getRawPath() == null) throw new SQLException("Invalid DATABASE_URL");
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        String url = "jdbc:postgresql://" + host + (uri.getPort() < 0 ? "" : ":" + uri.getPort())
                + uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        return DriverManager.getConnection(url, properties);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
