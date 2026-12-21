package com.insurbank.gateway.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Service phía sau giả (Policy hoặc Payment): ghi lại đúng request Gateway gửi xuống (đường dẫn sau khi bỏ tiền tố,
 * header, body) để test kiểm TokenRelay, việc bỏ cookie và body multipart còn nguyên.
 *
 * <p>{@code POST /v1/claims} trả 202 như Policy; mọi request khác trả 200.
 */
public final class DownstreamStub implements AutoCloseable {

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();

    private DownstreamStub(HttpServer server) {
        this.server = server;
    }

    public static DownstreamStub start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            DownstreamStub stub = new DownstreamStub(server);
            server.createContext("/", stub::handle);
            server.start();
            return stub;
        } catch (IOException e) {
            throw new IllegalStateException("Không khởi động được service giả", e);
        }
    }

    public String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    public List<Received> received() {
        return List.copyOf(received);
    }

    public void reset() {
        received.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            exchange.getRequestHeaders().forEach((name, values) -> headers.put(name, String.join(",", values)));
            String pathAndQuery = exchange.getRequestURI().getRawPath()
                    + (exchange.getRequestURI().getRawQuery() != null ? "?" + exchange.getRequestURI().getRawQuery() : "");
            received.add(new Received(exchange.getRequestMethod(), pathAndQuery, headers, body));

            boolean submit = "POST".equals(exchange.getRequestMethod()) && "/v1/claims".equals(pathAndQuery);
            byte[] response = (submit
                            ? "{\"claimId\":\"CLM-2026-0000000000AB\",\"status\":\"OCR_PENDING\"}"
                            : "{\"ok\":true}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(submit ? 202 : 200, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        }
    }

    /** Một request service nhận được; {@code headers} không phân biệt hoa thường. */
    public record Received(String method, String pathAndQuery, Map<String, String> headers, byte[] body) {}
}
