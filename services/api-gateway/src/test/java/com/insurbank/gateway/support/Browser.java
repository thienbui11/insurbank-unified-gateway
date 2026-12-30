package com.insurbank.gateway.support;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

/**
 * Trình duyệt tối giản cho IT: giữ cookie như trình duyệt thật, KHÔNG tự đi theo chuyển hướng để test kiểm từng bước
 * của luồng đăng nhập (Gateway → Keycloak → Gateway).
 */
public final class Browser {

    private final URI gateway;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    private final HttpClient http;

    public Browser(URI gateway) {
        this.gateway = gateway;
        this.http = HttpClient.newBuilder()
                .cookieHandler(cookies)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /** GET một đường dẫn của Gateway hoặc một URL tuyệt đối (VD header Location trỏ sang Keycloak). */
    public HttpResponse<String> get(String pathOrUrl) {
        return send(HttpRequest.newBuilder(resolve(pathOrUrl)).header("Accept", "text/html").GET());
    }

    /** GET nguyên văn từng byte, cho tệp nhị phân. */
    public HttpResponse<byte[]> getBytes(String path) {
        return send(HttpRequest.newBuilder(resolve(path)).GET(), HttpResponse.BodyHandlers.ofByteArray());
    }

    public HttpResponse<String> send(HttpRequest.Builder request) {
        return send(request, HttpResponse.BodyHandlers.ofString());
    }

    private <T> HttpResponse<T> send(HttpRequest.Builder request, HttpResponse.BodyHandler<T> body) {
        try {
            return http.send(request.timeout(Duration.ofSeconds(20)).build(), body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public URI resolve(String pathOrUrl) {
        return gateway.resolve(pathOrUrl);
    }

    /** Giá trị cookie hiện có cho Gateway (VD {@code SESSION}, {@code XSRF-TOKEN}). */
    public Optional<String> cookie(String name) {
        return httpCookie(name).map(HttpCookie::getValue);
    }

    /** Cookie kèm thuộc tính (HttpOnly...) như trình duyệt đang giữ. */
    public Optional<HttpCookie> httpCookie(String name) {
        return cookies.getCookieStore().get(gateway).stream()
                .filter(cookie -> cookie.getName().equals(name))
                .findFirst();
    }

    public static String location(HttpResponse<?> response) {
        return response.headers().firstValue("Location")
                .orElseThrow(() -> new AssertionError("Không có Location, status " + response.statusCode()));
    }
}
