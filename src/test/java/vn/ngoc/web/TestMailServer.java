package vn.ngoc.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class TestMailServer {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        HttpClient client = HttpClient.newHttpClient();
        URI endpoint = URI.create("http://127.0.0.1:" + port + "/fake-brevo");
        AuthApi.VerificationMailer mailer = (exchange, email, name, token, subject) ->
                Mail.sendTo(client, endpoint, "test-key", "sender@example.test", "https://example.test",
                        email, name, token, subject);
        AtomicInteger status = new AtomicInteger(201);
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Map<String, Object>> captured = new AtomicReference<>(Map.of());
        server.createContext("/", exchange -> {
            try {
                switch (exchange.getRequestURI().getPath()) {
                    case "/api/register" -> AuthApi.register(exchange, mailer);
                    case "/api/resend" -> AuthApi.resend(exchange, mailer, true);
                    case "/fake-brevo" -> {
                        calls.incrementAndGet();
                        captured.set(Map.of("key", exchange.getRequestHeaders().getFirst("api-key"),
                                "body", Http.body(exchange)));
                        Http.empty(exchange, status.get());
                    }
                    case "/capture" -> Http.json(exchange, 200, Map.of("calls", calls.get(), "last", captured.get()));
                    case "/status" -> {
                        status.set(Integer.parseInt(Http.query(exchange, "code")));
                        Http.empty(exchange, 204);
                    }
                    default -> Http.empty(exchange, 404);
                }
            } catch (Exception e) {
                e.printStackTrace(System.err);
                if (exchange.getResponseCode() == -1) Http.json(exchange, 500, Map.of("message", "Test server error"));
            } finally {
                exchange.close();
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }
}
