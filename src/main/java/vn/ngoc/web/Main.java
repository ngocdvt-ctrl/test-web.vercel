package vn.ngoc.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executors;

public final class Main {
    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "3000"));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", Main::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("Listening on port " + port);
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api") || path.startsWith("/api/")) {
                Api.handle(exchange, path);
            } else {
                serveStatic(exchange, path);
            }
        } catch (Exception e) {
            System.err.println("Request failed: " + e);
            e.printStackTrace(System.err);
            if (exchange.getResponseCode() == -1) Http.json(exchange, 500, Map.of("message", "Internal Server Error"));
        } finally {
            exchange.close();
        }
    }

    private static void serveStatic(HttpExchange exchange, String path) throws IOException {
        if (!exchange.getRequestMethod().equals("GET") && !exchange.getRequestMethod().equals("HEAD")) {
            exchange.getResponseHeaders().set("Allow", "GET, HEAD");
            Http.text(exchange, 405, "Method Not Allowed");
            return;
        }
        Path root = Path.of("public").toAbsolutePath().normalize();
        Path file = root.resolve(path.equals("/") ? "index.html" : path.substring(1)).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            Http.text(exchange, 404, "Not Found");
            return;
        }
        String filename = file.getFileName().toString();
        String type = filename.endsWith(".html") ? "text/html; charset=utf-8"
                : filename.endsWith(".css") ? "text/css; charset=utf-8"
                : filename.endsWith(".js") ? "text/javascript; charset=utf-8"
                : Files.probeContentType(file);
        exchange.getResponseHeaders().set("Content-Type", type == null ? "application/octet-stream" : type);
        if (exchange.getRequestMethod().equals("HEAD")) {
            exchange.getResponseHeaders().set("Content-Length", Long.toString(Files.size(file)));
            exchange.sendResponseHeaders(200, -1);
        } else {
            exchange.sendResponseHeaders(200, Files.size(file));
            Files.copy(file, exchange.getResponseBody());
        }
    }
}
