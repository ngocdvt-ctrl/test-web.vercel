package vn.ngoc.web;

import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageOptions;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class PostsApi {
    private PostsApi() {}

    static void post(HttpExchange exchange, String id) throws Exception {
        if (!Api.method(exchange, "GET")) return;
        UUID uuid = uuid(id);
        if (uuid == null) {
            Http.json(exchange, 400, Map.of("message", "Invalid id"));
            return;
        }
        try (Connection db = Database.connect();
             PreparedStatement query = db.prepareStatement(
                     "SELECT id, title, content, created_at FROM posts WHERE id = ? AND published = TRUE LIMIT 1")) {
            query.setObject(1, uuid);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    Http.json(exchange, 404, Map.of("message", "Not Found"));
                    return;
                }
                Map<String, Object> post = new LinkedHashMap<>();
                post.put("id", rows.getObject("id"));
                post.put("title", rows.getString("title"));
                post.put("content", rows.getString("content"));
                post.put("created_at", timestamp(rows, "created_at"));
                Http.json(exchange, 200, post);
            }
        }
    }

    static void attachments(HttpExchange exchange, String id) throws Exception {
        if (!Api.method(exchange, "GET")) return;
        if (Http.cookie(exchange, AuthApi.cookieName()) == null) {
            Http.json(exchange, 401, Map.of("message", "Unauthorized"));
            return;
        }
        try (Connection db = Database.connect()) {
            if (!requireSession(exchange, db)) return;
            UUID uuid = uuid(id);
            if (uuid == null) {
                Http.json(exchange, 400, Map.of("message", "Invalid post id"));
                return;
            }
            try (PreparedStatement query = db.prepareStatement("""
                    SELECT a.id, a.filename, a.content_type, a.created_at FROM attachments a
                    JOIN posts p ON p.id = a.post_id
                    WHERE a.post_id = ? AND p.published = TRUE ORDER BY a.created_at ASC
                    """)) {
                query.setObject(1, uuid);
                try (ResultSet rows = query.executeQuery()) {
                    var attachments = new ArrayList<Map<String, Object>>();
                    while (rows.next()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", rows.getObject("id"));
                        item.put("filename", rows.getString("filename"));
                        item.put("content_type", rows.getString("content_type"));
                        item.put("created_at", timestamp(rows, "created_at"));
                        attachments.add(item);
                    }
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    Http.json(exchange, 200, attachments);
                }
            }
        }
    }

    static void download(HttpExchange exchange, String id) throws Exception {
        if (!Api.method(exchange, "GET")) return;
        if (Http.cookie(exchange, AuthApi.cookieName()) == null) {
            Http.json(exchange, 401, Map.of("message", "Unauthorized"));
            return;
        }
        try (Connection db = Database.connect()) {
            if (!requireSession(exchange, db)) return;
            UUID uuid = uuid(id);
            if (uuid == null) {
                Http.json(exchange, 400, Map.of("message", "Invalid attachment id"));
                return;
            }
            try (PreparedStatement query = db.prepareStatement("""
                    SELECT a.filename, a.storage_provider, a.storage_key, a.content_type
                    FROM attachments a JOIN posts p ON p.id = a.post_id
                    WHERE a.id = ? AND p.published = TRUE LIMIT 1
                    """)) {
                query.setObject(1, uuid);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) {
                        Http.json(exchange, 404, Map.of("message", "Attachment not found"));
                        return;
                    }
                    if (!"gcs".equals(rows.getString("storage_provider"))) {
                        Http.json(exchange, 400, Map.of("message", "Unsupported storage provider"));
                        return;
                    }
                    String encoded = System.getenv("GCS_SERVICE_ACCOUNT_JSON_B64");
                    String bucket = System.getenv("GCS_BUCKET");
                    if (encoded == null || bucket == null || bucket.isBlank()) throw new IOException("GCS configuration is missing");
                    byte[] json = Base64.getDecoder().decode(encoded.getBytes(StandardCharsets.UTF_8));
                    var fields = Http.JSON.readTree(json);
                    String email = fields.path("client_email").asText("");
                    String privateKey = fields.path("private_key").asText("");
                    if (email.isBlank() || privateKey.isBlank()) throw new IOException("GCS credentials are incomplete");
                    ServiceAccountCredentials credentials = ServiceAccountCredentials.fromPkcs8(
                            null, email, privateKey, null, null);
                    Storage storage = StorageOptions.newBuilder().setCredentials(credentials).build().getService();
                    String filename = rows.getString("filename");
                    if (filename == null || filename.isEmpty()) filename = "file";
                    filename = filename.replaceAll("[\\r\\n\"]", "_");
                    Map<String, String> parameters = new LinkedHashMap<>();
                    parameters.put("response-content-disposition", "inline; filename=\"" + filename + "\"");
                    String type = rows.getString("content_type");
                    if (type != null) parameters.put("response-content-type", type);
                    String url = storage.signUrl(BlobInfo.newBuilder(bucket, rows.getString("storage_key")).build(),
                            5, TimeUnit.MINUTES, Storage.SignUrlOption.withV4Signature(),
                            Storage.SignUrlOption.signWith(credentials), Storage.SignUrlOption.withQueryParams(parameters)).toString();
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    Http.redirect(exchange, url);
                }
            }
        }
    }

    private static boolean requireSession(HttpExchange exchange, Connection db) throws Exception {
        String session = Http.cookie(exchange, AuthApi.cookieName());
        if (session != null) {
            try (PreparedStatement query = db.prepareStatement(
                    "SELECT 1 FROM sessions WHERE session_token = ? AND expires_at > now() LIMIT 1")) {
                query.setString(1, session);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) return true;
                }
            }
        }
        Http.json(exchange, 401, Map.of("message", "Unauthorized"));
        return false;
    }

    private static UUID uuid(String input) {
        if (!input.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) return null;
        return UUID.fromString(input);
    }

    private static String timestamp(ResultSet rows, String column) throws Exception {
        var value = rows.getTimestamp(column);
        return value == null ? null : value.toInstant().toString();
    }
}
