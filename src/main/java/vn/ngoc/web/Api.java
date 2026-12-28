package vn.ngoc.web;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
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
