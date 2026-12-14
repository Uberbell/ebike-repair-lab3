package ru.ebike.lab4;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Local lab runtime. Each bounded context owns its own in-memory store and HTTP port. */
public final class MicroserviceRuntime implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(MicroserviceRuntime.class.getName());
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient CLIENT = HttpClient.newHttpClient();
    static final Map<String, Integer> PORTS = Map.of(
            "catalog", 3101, "schedule", 3102, "orders", 3103,
            "payment", 3104, "notification", 3105, "masters", 3106);
    static final String SERVICE_ID = "1b594f0e-44ef-44c9-8762-251f7cbec101";
    static final String SLOT_HAPPY = "1b594f0e-44ef-44c9-8762-251f7cbec102";
    static final String SLOT_SAGA = "1b594f0e-44ef-44c9-8762-251f7cbec112";
    static final String ZONE = "msk-center";

    private final MockBroker broker = new MockBroker();
    private final CatalogService catalog = new CatalogService();
    private final ScheduleService schedule = new ScheduleService();
    private final OrdersService orders = new OrdersService(broker);
    private final PaymentService payment = new PaymentService(broker);
    private final NotificationService notification = new NotificationService(broker);
    private final MasterService masters = new MasterService(broker);
    private final List<HttpServer> servers = new ArrayList<>();
    private final List<ExecutorService> serverExecutors = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        new MicroserviceRuntime().start();
        System.out.println("API Gateway: http://localhost:3000");
        System.out.println("Для остановки нажмите Ctrl+C.");
    }

    void start() throws IOException {
        startServer("catalog", PORTS.get("catalog"), (x, p) -> catalog.handle(x, p));
        startServer("schedule", PORTS.get("schedule"), (x, p) -> schedule.handle(x, p));
        startServer("orders", PORTS.get("orders"), (x, p) -> orders.handle(x, p));
        startServer("payment", PORTS.get("payment"), (x, p) -> payment.handle(x, p));
        startServer("notification", PORTS.get("notification"), (x, p) -> notification.handle(x, p));
        startServer("masters", PORTS.get("masters"), (x, p) -> masters.handle(x, p));
        startServer("gateway", 3000, this::gateway);
    }

    private void startServer(String name, int port, Endpoint endpoint) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try { endpoint.handle(exchange, exchange.getRequestURI().getPath()); }
            catch (ApiException e) { respond(exchange, e.status, problem(e.status, e.code, e.getMessage())); }
            catch (Exception e) {
                LOG.log(Level.SEVERE, name + " request failed: " + exchange.getRequestURI(), e);
                respond(exchange, 500, problem(500, "INTERNAL_ERROR", "Внутренняя ошибка сервиса."));
            }
        });
        server.start();
        servers.add(server);
        serverExecutors.add(executor);
        LOG.info(() -> name + " listening on " + port);
    }

    @Override public void close() {
        servers.forEach(server -> server.stop(0));
        serverExecutors.forEach(ExecutorService::shutdownNow);
        broker.close();
    }

    private void gateway(HttpExchange exchange, String path) throws Exception {
        int port;
        if (path.startsWith("/api/v1/services") || path.startsWith("/internal/v1/services/")) port = PORTS.get("catalog");
        else if (path.startsWith("/api/v1/slots") || path.startsWith("/internal/v1/holds")) port = PORTS.get("schedule");
        else if (path.startsWith("/internal/v1/demo/holds/")) port = PORTS.get("schedule");
        else if (path.matches("/api/v1/orders/[^/]+/payment") || path.matches("/internal/v1/payments/[^/]+")) port = PORTS.get("payment");
        else if (path.startsWith("/api/v1/master/orders")) port = PORTS.get("masters");
        else if (path.startsWith("/api/v1/orders") || path.startsWith("/internal/v1/orders/")) port = PORTS.get("orders");
        else if (path.startsWith("/api/v1/notifications")) port = PORTS.get("notification");
        else if (path.startsWith("/webhooks/v1/payments") || path.startsWith("/internal/v1/payments")) port = PORTS.get("payment");
        else { respond(exchange, 404, problem(404, "GATEWAY_ROUTE_NOT_FOUND", "API Gateway не нашёл маршрут.")); return; }

        URI target = URI.create("http://127.0.0.1:" + port + exchange.getRequestURI());
        HttpRequest.Builder request = HttpRequest.newBuilder(target).timeout(java.time.Duration.ofSeconds(3));
        exchange.getRequestHeaders().forEach((key, values) -> {
            if (!List.of("host", "content-length", "connection", "transfer-encoding", "upgrade",
                    "expect", "te", "trailer", "proxy-authorization", "proxy-authenticate")
                    .contains(key.toLowerCase(java.util.Locale.ROOT)))
                values.forEach(value -> request.header(key, value));
        });
        String method = exchange.getRequestMethod();
        request.method(method, method.equals("GET") || method.equals("HEAD")
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
        HttpResponse<byte[]> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        response.headers().firstValue("content-type").ifPresent(v -> exchange.getResponseHeaders().set("Content-Type", v));
        response.headers().firstValue("location").ifPresent(v -> exchange.getResponseHeaders().set("Location", v));
        exchange.sendResponseHeaders(response.statusCode(), response.body().length);
        exchange.getResponseBody().write(response.body());
        exchange.close();
    }

    static Map<String, Object> problem(int status, String code, String detail) {
        return Map.of("type", "https://api.ebike.example/problems/" + code.toLowerCase().replace('_', '-'),
                "title", status >= 500 ? "Ошибка сервиса" : "Некорректный запрос", "status", status,
                "code", code, "detail", detail, "traceId", UUID.randomUUID().toString());
    }

    static Map<String, Object> read(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        if (bytes.length == 0) return new LinkedHashMap<>();
        try { return JSON.readValue(bytes, new TypeReference<>() {}); }
        catch (JsonProcessingException e) { throw new ApiException(400, "INVALID_JSON", "Тело запроса должно содержать корректный JSON-объект."); }
    }

    static void respond(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    static Map<String, Object> call(int port, String path, String method, Object body, String key) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(java.time.Duration.ofSeconds(3));
            if (body != null) builder.header("Content-Type", "application/json");
            if (key != null) builder.header("Idempotency-Key", key);
            byte[] data = body == null ? new byte[0] : JSON.writeValueAsBytes(body);
            builder.method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(data));
            HttpResponse<String> response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            Map<String, Object> payload = response.body().isBlank() ? Map.of() : JSON.readValue(response.body(), new TypeReference<>() {});
            if (response.statusCode() >= 400) throw new ApiException(response.statusCode(), String.valueOf(payload.getOrDefault("code", "DEPENDENCY_ERROR")), String.valueOf(payload.getOrDefault("detail", "Ошибка зависимого сервиса.")));
            return payload;
        } catch (ApiException e) { throw e; }
        catch (Exception e) { throw new ApiException(503, "SERVICE_UNAVAILABLE", e.getMessage()); }
    }

    static String value(Map<String, Object> map, String key) { Object v = map.get(key); return v == null ? null : String.valueOf(v); }
    static long number(Map<String, Object> map, String key) { return ((Number) map.get(key)).longValue(); }
    static String hash(Object input) { return RequestFingerprint.hash(input); }
    static Map<String, String> query(HttpExchange x) {
        Map<String, String> result = new LinkedHashMap<>();
        String raw = x.getRequestURI().getRawQuery();
        if (raw != null) for (String part : raw.split("&")) {
            String[] pair = part.split("=", 2);
            result.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), pair.length > 1 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "");
        }
        return result;
    }

    @FunctionalInterface private interface Endpoint { void handle(HttpExchange exchange, String path) throws Exception; }
    static final class ApiException extends RuntimeException {
        final int status; final String code;
        ApiException(int status, String code, String detail) { super(detail); this.status = status; this.code = code; }
    }












}

