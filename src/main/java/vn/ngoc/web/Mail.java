package vn.ngoc.web;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

final class Mail {
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private Mail() {}

    static boolean configured() {
        return !System.getenv().getOrDefault("BREVO_API_KEY", "").isBlank()
                && !System.getenv().getOrDefault("MAIL_FROM", "").isBlank();
    }

    static void send(HttpExchange exchange, String email, String name, String token, String subject) throws IOException, InterruptedException {
        if (!configured()) throw new IOException("Brevo configuration is missing");
        String base = System.getenv("APP_BASE_URL");
        if (base == null || base.isBlank()) {
            String host = exchange.getRequestHeaders().getFirst("Host");
            if (host == null || !host.matches("[A-Za-z0-9.\\-:\\[\\]]+")) throw new IOException("Invalid host");
            String proto = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
            base = ("https".equals(proto) ? "https" : "http") + "://" + host;
        }
        sendTo(CLIENT, URI.create("https://api.brevo.com/v3/smtp/email"), System.getenv("BREVO_API_KEY"),
                System.getenv("MAIL_FROM"), base, email, name, token, subject);
    }

    static void sendTo(HttpClient client, URI endpoint, String apiKey, String from, String base,
                       String email, String name, String token, String subject) throws IOException, InterruptedException {
        String verifyUrl = base.replaceAll("/+$", "") + "/api/verify?token=" + token;
        String html = "<p>" + escape(name == null || name.isEmpty() ? "ユーザー" : name)
                + " 様</p><p>以下のリンクをクリックしてメールアドレスを確認してください。</p>"
                + "<p><a href=\"" + escape(verifyUrl) + "\">" + escape(verifyUrl) + "</a></p><p>※リンクの有効期限：1時間</p>";
        byte[] body = Http.JSON.writeValueAsBytes(Map.of(
                "sender", Map.of("email", from),
                "to", List.of(Map.of("email", email)),
                "subject", subject,
                "htmlContent", html));
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(20))
                .header("api-key", apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        if (status < 200 || status >= 300) throw new IOException("Brevo returned HTTP " + status);
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
