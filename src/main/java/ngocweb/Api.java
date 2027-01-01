package ngocweb;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Map;

final class Api {
    private Api() {}

    static void handle(HttpExchange exchange, String path) throws Exception {
        try {
            switch (path) {
                case "/api/login" -> AuthApi.login(exchange);
                case "/api/logout" -> AuthApi.logout(exchange);
                case "/api/register" -> AuthApi.register(exchange);
                case "/api/resend" -> AuthApi.resend(exchange);
                case "/api/verify" -> AuthApi.verify(exchange);
                case "/api/me" -> AuthApi.me(exchange);
                case "/api/admin/users" -> AuthApi.users(exchange);
                case "/api/admin/users/role" -> AuthApi.role(exchange);
                case "/api/cron/cleanup-sessions" -> cleanupSessions(exchange);
                default -> {
                    String[] parts = path.split("/");
                    if (parts.length == 4 && parts[2].equals("posts")) {
                        PostsApi.post(exchange, parts[3]);
                    } else if (parts.length == 5 && parts[2].equals("posts") && parts[4].equals("attachments")) {
                        PostsApi.attachments(exchange, parts[3]);
                    } else if (parts.length == 5 && parts[2].equals("attachments") && parts[4].equals("download")) {
                        PostsApi.download(exchange, parts[3]);
                    } else {
                        Http.json(exchange, 404, Map.of("message", "Not Found"));
                    }
                }
            }
        } catch (Http.BadRequest e) {
            Http.json(exchange, 400, Map.of("message", e.getMessage()));
        }
    }

    private static void cleanupSessions(HttpExchange exchange) throws Exception {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (!method(exchange, "GET")) return;
        String secret = System.getenv("CRON_SECRET");
        if (secret == null || secret.isBlank()) {
            System.err.println("Session cleanup unavailable: CRON_SECRET is not configured");
            Http.json(exchange, 503, Map.of("message", "Session cleanup is not configured"));
            return;
        }
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization == null || !MessageDigest.isEqual(
                ("Bearer " + secret).getBytes(StandardCharsets.UTF_8),
                authorization.getBytes(StandardCharsets.UTF_8))) {
            Http.json(exchange, 401, Map.of("message", "Unauthorized"));
            return;
        }
        try (Connection db = Database.connect();
             PreparedStatement delete = db.prepareStatement("DELETE FROM sessions WHERE expires_at < now()")) {
            int deleted = delete.executeUpdate();
            System.out.println("Session cleanup deleted " + deleted + " expired session(s)");
            Http.json(exchange, 200, Map.of("deleted", deleted));
        }
    }

    static boolean method(HttpExchange exchange, String allowed) throws IOException {
        for (String method : allowed.split(", ")) {
            if (exchange.getRequestMethod().equals(method)) return true;
        }
        exchange.getResponseHeaders().set("Allow", allowed);
        Http.json(exchange, 405, Map.of("message", "Method Not Allowed"));
        return false;
    }

    static String string(Object value) {
        return value instanceof String s ? s : "";
    }
}
