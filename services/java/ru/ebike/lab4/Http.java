package ru.ebike.lab4;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

final class Http {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    record Reply(int status, Map<String, Object> body) {}

    static final class Error extends RuntimeException {
        final int status;
        final String code;

        Error(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    static Error bad(String field) {
        return new Error(400, "VALIDATION_ERROR", "Некорректное поле: " + field);
    }

    static String id() { return UUID.randomUUID().toString(); }

    static String uuid(Object value, String field) {
        if (!(value instanceof String text) || !text.matches("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw bad(field);
        }
        return text.toLowerCase(Locale.ROOT);
    }

    static String text(Map<String, Object> data, String field, int min, int max) {
        if (!(data.get(field) instanceof String value) || value.length() < min || value.length() > max
                || (min > 0 && value.isBlank())) throw bad(field);
        return value;
    }

    static String zone(String value) {
        if (value == null || value.length() > 40 || !value.matches("[a-z0-9]+(-[a-z0-9]+)*")) throw bad("zoneId");
        return value;
    }

    static Instant instant(Object value, String field) {
        if (!(value instanceof String text)) throw bad(field);
        try { return Instant.parse(text); }
        catch (DateTimeParseException e) { throw bad(field); }
    }

    static long amount(Map<String, Object> data) {
        Object value = data.get("amountMinor");
        if (!(value instanceof Integer || value instanceof Long)
                || ((Number) value).longValue() < 1 || ((Number) value).longValue() > 100_000_000) throw bad("amountMinor");
        return ((Number) value).longValue();
    }

    static String rub(Map<String, Object> data) {
        if (!"RUB".equals(data.get("currency"))) throw bad("currency");
        return "RUB";
    }

    static void fields(Map<String, Object> body, String... allowed) {
        if (!Set.of(allowed).containsAll(body.keySet())) throw bad("unexpected property");
    }

    static String key(HttpExchange x) {
        String key = x.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null) throw new Error(400, "IDEMPOTENCY_KEY_REQUIRED", "Укажите Idempotency-Key.");
        return uuid(key, "Idempotency-Key");
    }

    static Map<String, Object> parse(byte[] bytes) {
        try {
            Map<String, Object> result = JSON.readValue(bytes, new TypeReference<>() {});
            if (result != null) return result;
        } catch (IOException ignored) {
            // Return a consistent error for malformed JSON and for values other than objects.
        }
        throw new Error(400, "INVALID_JSON", "Ожидается JSON-объект.");
    }

    static Map<String, Object> read(HttpExchange x) throws IOException {
        return parse(x.getRequestBody().readAllBytes());
    }

    static Map<String, Object> payload(Map<String, Object> event) {
        return JSON.convertValue(event.get("payload"), new TypeReference<>() {});
    }

    static Map<String, String> query(HttpExchange x) {
        Map<String, String> values = new LinkedHashMap<>();
        String query = x.getRequestURI().getRawQuery();
        if (query == null) return values;
        try {
            for (String part : query.split("&")) {
                String[] pair = part.split("=", 2);
                values.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "");
            }
        } catch (IllegalArgumentException e) { throw bad("query"); }
        return values;
    }

    static Map<String, Object> page(List<?> list, Map<String, String> query) {
        int page = integer(query, "page", 1, Integer.MAX_VALUE);
        int size = integer(query, "size", 20, 100);
        int from = (int) Math.min((long) (page - 1) * size, list.size());
        int to = (int) Math.min((long) from + size, list.size());
        return Map.of("items", list.subList(from, to), "page", page, "size", size, "hasNext", to < list.size());
    }

    private static int integer(Map<String, String> query, String field, int fallback, int max) {
        try {
            int value = Integer.parseInt(query.getOrDefault(field, Integer.toString(fallback)));
            if (value >= 1 && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // Report the query parameter that failed validation.
        }
        throw bad(field);
    }

    static void send(HttpExchange x, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        x.getResponseHeaders().set("Content-Type",
                status >= 400 ? "application/problem+json" : "application/json; charset=utf-8");
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
    }

    static void problem(HttpExchange x, Error error) throws IOException {
        send(x, error.status, Map.of("type", "https://api.ebike.example/problems/" + error.code.toLowerCase(Locale.ROOT),
                "title", error.status >= 500 ? "Ошибка сервиса" : "Ошибка запроса", "status", error.status,
                "code", error.code, "detail", error.getMessage(), "traceId", id()));
    }

    static Error missing(String code, String detail) { return new Error(404, code, detail); }
    static Error conflict(String code, String detail) { return new Error(409, code, detail); }
    static Error route() { return missing("ROUTE_NOT_FOUND", "Маршрут не найден."); }

    static HttpResponse<byte[]> request(int port, String path, String method, byte[] bytes, Map<String, String> headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15));
        headers.forEach(request::header);
        request.method(method, bytes.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(bytes));
        try {
            return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable(port);
        } catch (IOException e) {
            throw unavailable(port);
        }
    }

    private static Error unavailable(int port) {
        return new Error(503, "DEPENDENCY_UNAVAILABLE", "Локальный сервис на порту " + port + " недоступен.");
    }

    static Map<String, Object> call(String service, String path, String method, Object body, String key) {
        Map<String, String> headers = new HashMap<>(Map.of("Authorization", "Bearer " + Auth.issue("service", "lab4-runtime"),
                "Content-Type", "application/json"));
        if (key != null) headers.put("Idempotency-Key", key);
        return expect(request(MicroserviceRuntime.PORTS.get(service), path, method, bytes(body), headers));
    }

    static byte[] bytes(Object body) {
        try { return body == null ? new byte[0] : JSON.writeValueAsBytes(body); }
        catch (IOException e) { throw new IllegalStateException(e); }
    }

    static Map<String, Object> expect(HttpResponse<byte[]> response) {
        var result = parse(response.body());
        if (response.statusCode() >= 400) {
            throw new Error(response.statusCode(), String.valueOf(result.get("code")), String.valueOf(result.get("detail")));
        }
        return result;
    }
}
