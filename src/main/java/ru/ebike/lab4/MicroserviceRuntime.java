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
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final Map<String, Integer> PORTS = Map.of(
            "catalog", 3101, "schedule", 3102, "orders", 3103,
            "payment", 3104, "notification", 3105);
    private static final String SERVICE_ID = "1b594f0e-44ef-44c9-8762-251f7cbec101";
    private static final String SLOT_HAPPY = "1b594f0e-44ef-44c9-8762-251f7cbec102";
    private static final String SLOT_SAGA = "1b594f0e-44ef-44c9-8762-251f7cbec112";
    private static final String ZONE = "msk-center";

    private final MockBroker broker = new MockBroker();
    private final CatalogService catalog = new CatalogService();
    private final ScheduleService schedule = new ScheduleService();
    private final OrdersService orders = new OrdersService(broker);
    private final PaymentService payment = new PaymentService(broker);
    private final NotificationService notification = new NotificationService(broker);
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

    private static Map<String, Object> problem(int status, String code, String detail) {
        return Map.of("type", "https://api.ebike.example/problems/" + code.toLowerCase().replace('_', '-'),
                "title", status >= 500 ? "Ошибка сервиса" : "Некорректный запрос", "status", status,
                "code", code, "detail", detail, "traceId", UUID.randomUUID().toString());
    }

    private static Map<String, Object> read(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        if (bytes.length == 0) return new LinkedHashMap<>();
        try { return JSON.readValue(bytes, new TypeReference<>() {}); }
        catch (JsonProcessingException e) { throw new ApiException(400, "INVALID_JSON", "Тело запроса должно содержать корректный JSON-объект."); }
    }

    private static void respond(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static Map<String, Object> call(int port, String path, String method, Object body, String key) {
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

    private static String value(Map<String, Object> map, String key) { Object v = map.get(key); return v == null ? null : String.valueOf(v); }
    private static long number(Map<String, Object> map, String key) { return ((Number) map.get(key)).longValue(); }
    private static String hash(Object input) { return RequestFingerprint.hash(input); }
    private static Map<String, String> query(HttpExchange x) {
        Map<String, String> result = new LinkedHashMap<>();
        String raw = x.getRequestURI().getRawQuery();
        if (raw != null) for (String part : raw.split("&")) {
            String[] pair = part.split("=", 2);
            result.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), pair.length > 1 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "");
        }
        return result;
    }

    @FunctionalInterface private interface Endpoint { void handle(HttpExchange exchange, String path) throws Exception; }
    private static final class ApiException extends RuntimeException {
        final int status; final String code;
        ApiException(int status, String code, String detail) { super(detail); this.status = status; this.code = code; }
    }

    private static final class MockBroker {
        private final Map<String, List<Consumer<Map<String, Object>>>> subscriptions = new ConcurrentHashMap<>();
        private final ExecutorService dispatcher = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "mock-amqp-dispatcher"); t.setDaemon(true); return t; });
        void subscribe(String topic, Consumer<Map<String, Object>> consumer) { subscriptions.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>()).add(consumer); }
        void publish(String topic, Map<String, Object> payload) {
            Map<String, Object> event = new LinkedHashMap<>(payload);
            event.put("eventId", UUID.randomUUID().toString()); event.put("occurredAt", Instant.now().toString()); event.put("eventType", topic);
            CompletableFuture.runAsync(() -> subscriptions.getOrDefault(topic, List.of()).forEach(c -> c.accept(event)), dispatcher).join();
        }
        void close() { dispatcher.shutdownNow(); }
    }

    private static final class CatalogService {
        private final List<Map<String, Object>> services = List.of(
                Map.of("id", SERVICE_ID, "name", "Диагностика электропривода", "description", "Диагностика двигателя, контроллера и датчиков.", "durationMinutes", 60),
                Map.of("id", "1b594f0e-44ef-44c9-8762-251f7cbec110", "name", "Регулировка тормозов", "description", "Регулировка тормозной системы велосипеда.", "durationMinutes", 60));
        void handle(HttpExchange x, String path) throws Exception {
            if (x.getRequestMethod().equals("GET") && path.equals("/api/v1/services")) {
                Map<String, String> q = query(x); respond(x, 200, Map.of("items", services, "page", Integer.parseInt(q.getOrDefault("page", "1")), "size", Integer.parseInt(q.getOrDefault("size", "20")), "hasNext", false)); return;
            }
            Matcher m = Pattern.compile("/internal/v1/services/([^/]+)/quote").matcher(path);
            if (x.getRequestMethod().equals("GET") && m.matches()) {
                Map<String, String> q = query(x);
                if (!SERVICE_ID.equals(m.group(1)) || !ZONE.equals(q.get("zoneId"))) throw new ApiException(404, "SERVICE_NOT_FOUND", "Услуга или зона не найдена.");
                respond(x, 200, Map.of("serviceId", SERVICE_ID, "zoneId", ZONE, "priceVersion", 7, "amountMinor", 350000, "currency", "RUB")); return;
            }
            respond(x, 404, problem(404, "NOT_FOUND", "Маршрут каталога не найден."));
        }
    }

    private static final class ScheduleService {
        private final Map<String, Map<String, Object>> slots = new ConcurrentHashMap<>();
        private final Map<String, Map<String, Object>> holds = new ConcurrentHashMap<>();
        ScheduleService() {
            slots.put(SLOT_HAPPY, slot(SLOT_HAPPY, "2030-04-15T09:00:00Z"));
            slots.put(SLOT_SAGA, slot(SLOT_SAGA, "2030-04-15T11:00:00Z"));
            slots.put("1b594f0e-44ef-44c9-8762-251f7cbec113", slot("1b594f0e-44ef-44c9-8762-251f7cbec113", "2030-04-16T09:00:00Z"));
        }
        private Map<String, Object> slot(String id, String starts) { return new ConcurrentHashMap<>(Map.of("id", id, "startsAt", starts, "endsAt", Instant.parse(starts).plus(1, ChronoUnit.HOURS).toString(), "zoneId", ZONE, "status", "AVAILABLE")); }
        void handle(HttpExchange x, String path) throws Exception {
            if (x.getRequestMethod().equals("GET") && path.equals("/api/v1/slots")) {
                Map<String, String> q = query(x); List<Map<String, Object>> rows = slots.values().stream().filter(s -> "AVAILABLE".equals(s.get("status"))).filter(s -> q.getOrDefault("zoneId", ZONE).equals(s.get("zoneId"))).filter(s -> q.get("date") == null || String.valueOf(s.get("startsAt")).startsWith(q.get("date"))).sorted(Comparator.comparing(s -> String.valueOf(s.get("startsAt")))).toList();
                respond(x, 200, Map.of("items", rows, "page", Integer.parseInt(q.getOrDefault("page", "1")), "size", Integer.parseInt(q.getOrDefault("size", "20")), "hasNext", false)); return;
            }
            if (x.getRequestMethod().equals("POST") && path.equals("/internal/v1/holds")) {
                Map<String, Object> b = read(x); String orderId = value(b, "orderId"), slotId = value(b, "slotId"), holdId = value(b, "holdId");
                if (orderId == null || slotId == null || holdId == null || x.getRequestHeaders().getFirst("Idempotency-Key") == null) throw new ApiException(400, "INVALID_REQUEST", "Нужны holdId, orderId, slotId и Idempotency-Key.");
                Map<String, Object> existing = holds.values().stream().filter(h -> orderId.equals(h.get("orderId"))).findFirst().orElse(null);
                if (existing != null) { respond(x, 200, existing); return; }
                Map<String, Object> slot = slots.get(slotId);
                if (slot == null || !"AVAILABLE".equals(slot.get("status")) || !value(b, "zoneId").equals(slot.get("zoneId"))) throw new ApiException(409, "SLOT_UNAVAILABLE", "Выбранное окно занято или отсутствует.");
                String expiresAt = value(b, "expiresAt");
                Map<String, Object> hold = new ConcurrentHashMap<>(Map.of("holdId", holdId, "orderId", orderId, "slotId", slotId, "zoneId", ZONE, "expiresAt", expiresAt, "status", "ACTIVE"));
                holds.put(holdId, hold); slot.put("status", "HELD"); slot.put("holdId", holdId); slot.put("orderId", orderId); slot.put("deadline", expiresAt);
                respond(x, 201, hold); return;
            }
            Matcher byOrder = Pattern.compile("/internal/v1/demo/holds/by-order/([^/]+)").matcher(path);
            if (x.getRequestMethod().equals("GET") && byOrder.matches()) {
                Map<String, Object> h = holds.values().stream().filter(v -> byOrder.group(1).equals(v.get("orderId"))).findFirst().orElse(null);
                if (h == null) throw new ApiException(404, "HOLD_NOT_FOUND", "Удержание не найдено."); respond(x, 200, h); return;
            }
            Matcher expire = Pattern.compile("/internal/v1/demo/holds/([^/]+)/expire").matcher(path);
            if (x.getRequestMethod().equals("POST") && expire.matches()) {
                Map<String, Object> h = holds.get(expire.group(1)); if (h == null) throw new ApiException(404, "HOLD_NOT_FOUND", "Удержание не найдено.");
                h.put("status", "EXPIRED"); Map<String, Object> slot = slots.get(h.get("slotId")); slot.put("status", "AVAILABLE"); slot.remove("holdId"); slot.remove("orderId"); respond(x, 200, Map.of("holdId", h.get("holdId"), "status", "EXPIRED")); return;
            }
            Matcher holdPath = Pattern.compile("/internal/v1/holds/([^/]+)(?:/(confirm|release))?").matcher(path);
            if (holdPath.matches()) {
                Map<String, Object> h = holds.get(holdPath.group(1)); if (h == null) throw new ApiException(404, "HOLD_NOT_FOUND", "Удержание не найдено.");
                String operation = holdPath.group(2);
                if ("confirm".equals(operation)) {
                    if (!"ACTIVE".equals(h.get("status")) || Instant.parse(String.valueOf(h.get("expiresAt"))).isBefore(Instant.now())) throw new ApiException(409, "HOLD_EXPIRED", "Удержание истекло или снято.");
                    h.put("status", "CONFIRMED"); slots.get(h.get("slotId")).put("status", "BOOKED"); respond(x, 200, h); return;
                }
                if ("release".equals(operation)) { h.put("status", "RELEASED"); slots.get(h.get("slotId")).put("status", "AVAILABLE"); respond(x, 200, h); return; }
                respond(x, 200, h); return;
            }
            respond(x, 404, problem(404, "NOT_FOUND", "Маршрут расписания не найден."));
        }
    }

    private static final class OrdersService {
        private final MockBroker broker;
        private final Map<String, Map<String, Object>> orders = new ConcurrentHashMap<>();
        private final Map<String, String> idempotency = new ConcurrentHashMap<>();
        OrdersService(MockBroker broker) {
            this.broker = broker;
            broker.subscribe("payment.captured", e -> call(PORTS.get("orders"), "/internal/v1/orders/payment-captured", "POST", e, "event-" + e.get("eventId")));
        }
        void handle(HttpExchange x, String path) throws Exception {
            if (x.getRequestMethod().equals("POST") && path.equals("/api/v1/orders")) { create(x); return; }
            if (x.getRequestMethod().equals("GET") && path.equals("/api/v1/orders")) { respond(x, 200, Map.of("items", new ArrayList<>(orders.values()), "page", 1, "size", 20, "hasNext", false)); return; }
            Matcher capture = Pattern.compile("/internal/v1/orders/payment-captured").matcher(path);
            if (x.getRequestMethod().equals("POST") && capture.matches()) { onCaptured(x); return; }
            if (x.getRequestMethod().equals("POST") && path.equals("/internal/v1/orders/payment-refunded")) { onRefunded(x); return; }
            Matcher orderPath = Pattern.compile("/api/v1/orders/([^/]+)").matcher(path);
            if (x.getRequestMethod().equals("GET") && orderPath.matches()) {
                Map<String, Object> o = orders.get(orderPath.group(1)); if (o == null) throw new ApiException(404, "ORDER_NOT_FOUND", "Заказ не найден."); respond(x, 200, publicOrder(o)); return;
            }
            respond(x, 404, problem(404, "NOT_FOUND", "Маршрут заказов не найден."));
        }
        private void create(HttpExchange x) throws Exception {
            Map<String, Object> b = read(x); String key = x.getRequestHeaders().getFirst("Idempotency-Key");
            if (key == null || key.isBlank()) throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED", "Для создания заказа обязателен Idempotency-Key.");
            String fingerprint = hash(b); String previous = idempotency.get(key);
            if (previous != null) { Map<String, Object> old = orders.get(previous); if (!fingerprint.equals(old.get("requestHash"))) throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "Ключ уже использован с другим телом запроса."); respond(x, 202, publicOrder(old)); return; }
            for (String f : List.of("serviceId", "slotId", "zoneId", "address", "phone")) if (value(b, f) == null || value(b, f).isBlank()) throw new ApiException(400, "VALIDATION_ERROR", "Не заполнено поле " + f + ".");
            String quotePath = "/internal/v1/services/" + value(b, "serviceId") + "/quote?zoneId=" + value(b, "zoneId");
            Map<String, Object> quote = call(PORTS.get("catalog"), quotePath, "GET", null, null);
            String id = UUID.randomUUID().toString(), holdId = UUID.randomUUID().toString(); String expiresAt = Instant.now().plus(15, ChronoUnit.MINUTES).toString();
            Map<String, Object> holdBody = Map.of("holdId", holdId, "orderId", id, "slotId", value(b, "slotId"), "zoneId", value(b, "zoneId"), "expiresAt", expiresAt);
            call(PORTS.get("schedule"), "/internal/v1/holds", "POST", holdBody, "hold-" + id);
            String paymentId = UUID.randomUUID().toString();
            Map<String, Object> paymentBody = Map.of("orderId", id, "paymentId", paymentId, "amountMinor", quote.get("amountMinor"), "currency", quote.get("currency"), "expiresAt", expiresAt);
            call(PORTS.get("payment"), "/internal/v1/payments", "POST", paymentBody, "payment-" + id);
            Map<String, Object> order = new ConcurrentHashMap<>();
            order.put("id", id); order.put("serviceId", value(b, "serviceId")); order.put("slotId", value(b, "slotId")); order.put("zoneId", value(b, "zoneId")); order.put("address", value(b, "address")); order.put("phone", value(b, "phone"));
            order.put("status", "AWAITING_PAYMENT"); order.put("createdAt", Instant.now().toString()); order.put("expiresAt", expiresAt); order.put("holdId", holdId); order.put("paymentId", paymentId); order.put("amountMinor", quote.get("amountMinor")); order.put("currency", quote.get("currency")); order.put("requestHash", fingerprint);
            orders.put(id, order); idempotency.put(key, id); x.getResponseHeaders().set("Location", "/api/v1/orders/" + id); respond(x, 202, publicOrder(order));
        }
        private void onCaptured(HttpExchange x) throws Exception {
            Map<String, Object> event = read(x); Map<String, Object> o = orders.get(value(event, "orderId"));
            if (o == null) { respond(x, 202, Map.of("ignored", true)); return; }
            if (List.of("CONFIRMED", "REFUND_PENDING", "REFUNDED").contains(o.get("status"))) { respond(x, 200, Map.of("status", o.get("status"))); return; }
            o.put("status", "CONFIRMING");
            try {
                call(PORTS.get("schedule"), "/internal/v1/holds/" + o.get("holdId") + "/confirm", "POST", Map.of(), "confirm-" + o.get("id"));
                o.put("status", "CONFIRMED"); broker.publish("order.confirmed", Map.of("orderId", o.get("id"), "phone", o.get("phone")));
                respond(x, 200, Map.of("status", "CONFIRMED"));
            } catch (ApiException e) {
                o.put("status", "REFUND_PENDING"); broker.publish("payment.refund.requested", Map.of("orderId", o.get("id"), "paymentId", o.get("paymentId"), "amountMinor", o.get("amountMinor"), "currency", o.get("currency"), "reason", e.code));
                respond(x, 202, Map.of("status", "REFUND_PENDING"));
            }
        }
        private void onRefunded(HttpExchange x) throws Exception {
            Map<String, Object> e = read(x), o = orders.get(value(e, "orderId"));
            if (o != null) { o.put("status", "REFUNDED"); broker.publish("order.refunded", Map.of("orderId", o.get("id"), "phone", o.get("phone"))); }
            respond(x, 200, Map.of("status", "REFUNDED"));
        }
        private Map<String, Object> publicOrder(Map<String, Object> o) {
            Map<String, Object> result = new LinkedHashMap<>(); for (String f : List.of("id", "serviceId", "slotId", "zoneId", "address", "phone", "status", "createdAt", "expiresAt")) result.put(f, o.get(f)); return result;
        }
    }

    private static final class PaymentService {
        private final MockBroker broker;
        private final Map<String, Map<String, Object>> payments = new ConcurrentHashMap<>();
        private final Map<String, String> paymentByOrder = new ConcurrentHashMap<>();
        private final Map<String, String> handledEvents = new ConcurrentHashMap<>();
        PaymentService(MockBroker broker) {
            this.broker = broker;
            broker.subscribe("payment.refund.requested", e -> call(PORTS.get("payment"), "/internal/v1/payments/refund", "POST", e, "refund-" + e.get("paymentId")));
            broker.subscribe("payment.refunded", e -> call(PORTS.get("orders"), "/internal/v1/orders/payment-refunded", "POST", e, "event-" + e.get("eventId")));
        }
        void handle(HttpExchange x, String path) throws Exception {
            if (x.getRequestMethod().equals("POST") && path.equals("/internal/v1/payments")) {
                if (x.getRequestHeaders().getFirst("Idempotency-Key") == null) throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED", "Требуется Idempotency-Key.");
                Map<String, Object> b = read(x); String orderId = value(b, "orderId"), existingId = paymentByOrder.get(orderId);
                if (existingId != null) { respond(x, 200, payments.get(existingId)); return; }
                Map<String, Object> p = new ConcurrentHashMap<>(b); p.put("status", "PENDING"); p.put("checkoutUrl", "https://mock-payment.local/checkout/" + b.get("paymentId"));
                payments.put(value(p, "paymentId"), p); paymentByOrder.put(orderId, value(p, "paymentId")); respond(x, 201, p); return;
            }
            Matcher publicPayment = Pattern.compile("/api/v1/orders/([^/]+)/payment").matcher(path);
            if (x.getRequestMethod().equals("GET") && publicPayment.matches()) { String id = paymentByOrder.get(publicPayment.group(1)); if (id == null) throw new ApiException(404, "PAYMENT_NOT_FOUND", "Платёж не найден."); respond(x, 200, payments.get(id)); return; }
            Matcher internalPayment = Pattern.compile("/internal/v1/payments/([^/]+)").matcher(path);
            if (x.getRequestMethod().equals("GET") && internalPayment.matches()) {
                Map<String, Object> payment = payments.get(internalPayment.group(1));
                if (payment == null) throw new ApiException(404, "PAYMENT_NOT_FOUND", "Платёж не найден.");
                respond(x, 200, payment); return;
            }
            if (x.getRequestMethod().equals("POST") && path.equals("/webhooks/v1/payments")) { webhook(x); return; }
            if (x.getRequestMethod().equals("POST") && path.equals("/internal/v1/payments/refund")) { refund(x); return; }
            respond(x, 404, problem(404, "NOT_FOUND", "Маршрут оплаты не найден."));
        }
        private void webhook(HttpExchange x) throws Exception {
            if (x.getRequestHeaders().getFirst("X-Provider-Timestamp") == null) throw new ApiException(400, "INVALID_WEBHOOK", "Отсутствует X-Provider-Timestamp.");
            Map<String, Object> e = read(x); String eventId = value(e, "providerEventId");
            if (handledEvents.containsKey(eventId)) { respond(x, 202, Map.of("accepted", true, "deduplicated", true)); return; }
            Map<String, Object> p = payments.get(value(e, "merchantReference"));
            if (p == null) throw new ApiException(404, "PAYMENT_NOT_FOUND", "Платёж не найден.");
            if (!p.get("amountMinor").equals(e.get("amountMinor")) || !p.get("currency").equals(e.get("currency"))) throw new ApiException(422, "PAYMENT_AMOUNT_MISMATCH", "Сумма или валюта не совпадает с платежом.");
            handledEvents.put(eventId, value(e, "status")); p.put("status", "CAPTURED".equals(e.get("status")) ? "CAPTURED" : "DECLINED");
            if ("CAPTURED".equals(e.get("status"))) broker.publish("payment.captured", Map.of("orderId", p.get("orderId"), "paymentId", p.get("paymentId"), "amountMinor", p.get("amountMinor"), "currency", p.get("currency")));
            respond(x, 202, Map.of("accepted", true));
        }
        private void refund(HttpExchange x) throws Exception {
            Map<String, Object> e = read(x); Map<String, Object> p = payments.get(value(e, "paymentId"));
            if (p == null) throw new ApiException(404, "PAYMENT_NOT_FOUND", "Платёж не найден.");
            p.put("status", "REFUNDED"); broker.publish("payment.refunded", Map.of("orderId", p.get("orderId"), "paymentId", p.get("paymentId"), "reason", e.getOrDefault("reason", "COMPENSATION")));
            respond(x, 200, Map.of("paymentId", p.get("paymentId"), "status", "REFUNDED"));
        }
    }

    private static final class NotificationService {
        private final List<Map<String, Object>> notifications = new CopyOnWriteArrayList<>();
        private final Map<String, Boolean> seen = new ConcurrentHashMap<>();
        NotificationService(MockBroker broker) {
            broker.subscribe("order.confirmed", e -> record(e, "order.confirmed"));
            broker.subscribe("order.refunded", e -> record(e, "order.refunded"));
        }
        private void record(Map<String, Object> event, String type) {
            String id = value(event, "eventId"); if (seen.putIfAbsent(id, true) != null) return;
            notifications.add(Map.of("id", UUID.randomUUID().toString(), "orderId", event.get("orderId"), "eventId", id, "eventType", type, "status", "SUBMITTED", "attemptCount", 1, "updatedAt", Instant.now().toString()));
        }
        void handle(HttpExchange x, String path) throws Exception {
            if (!x.getRequestMethod().equals("GET") || !path.equals("/api/v1/notifications")) { respond(x, 404, problem(404, "NOT_FOUND", "Маршрут уведомлений не найден.")); return; }
            String orderId = query(x).get("orderId"); List<Map<String, Object>> rows = notifications.stream().filter(n -> orderId == null || orderId.equals(n.get("orderId"))).toList();
            respond(x, 200, Map.of("items", rows, "page", 1, "size", 20, "hasNext", false));
        }
    }
}
