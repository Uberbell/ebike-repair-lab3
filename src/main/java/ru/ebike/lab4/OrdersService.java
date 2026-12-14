package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static ru.ebike.lab4.MicroserviceRuntime.*;
import ru.ebike.lab4.MicroserviceRuntime.ApiException;

public final class OrdersService {
    private final MockBroker broker;
    private final Map<String, Map<String, Object>> orders = new ConcurrentHashMap<>();
    private final Map<String, String> idempotency = new ConcurrentHashMap<>();

    OrdersService(MockBroker broker) {
        this.broker = broker;
        broker.subscribe("payment.captured", e -> call(PORTS.get("orders"), "/internal/v1/orders/payment-captured", "POST", e, "event-" + e.get("eventId")));
    }

    void handle(HttpExchange x, String path) throws Exception {
        if (x.getRequestMethod().equals("POST") && path.equals("/api/v1/orders")) { create(x); return; }
        if (x.getRequestMethod().equals("GET") && path.equals("/api/v1/orders")) {
            List<Map<String, Object>> items = orders.values().stream().map(this::publicOrder).toList();
            respond(x, 200, Map.of("items", items, "page", 1, "size", items.size(), "hasNext", false)); return;
        }
        Matcher capture = Pattern.compile("/internal/v1/orders/payment-captured").matcher(path);
        if (x.getRequestMethod().equals("POST") && capture.matches()) { onCaptured(x); return; }
        if (x.getRequestMethod().equals("POST") && path.equals("/internal/v1/orders/payment-refunded")) { onRefunded(x); return; }
        Matcher decision = Pattern.compile("/internal/v1/orders/([^/]+)/master-decision").matcher(path);
        if (x.getRequestMethod().equals("POST") && decision.matches()) { onMasterDecision(x, decision.group(1)); return; }
        Matcher orderPath = Pattern.compile("/api/v1/orders/([^/]+)").matcher(path);
        if (x.getRequestMethod().equals("GET") && orderPath.matches()) {
            Map<String, Object> order = orders.get(orderPath.group(1));
            if (order == null) throw new ApiException(404, "ORDER_NOT_FOUND", "Заявка не найдена.");
            respond(x, 200, publicOrder(order)); return;
        }
        respond(x, 404, problem(404, "NOT_FOUND", "Маршрут заявок не найден."));
    }

    private void create(HttpExchange x) throws Exception {
        Map<String, Object> body = read(x);
        String key = x.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null || key.isBlank()) throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED", "Для создания заявки обязателен Idempotency-Key.");
        String fingerprint = hash(body);
        String previousId = idempotency.get(key);
        if (previousId != null) {
            Map<String, Object> old = orders.get(previousId);
            if (!fingerprint.equals(old.get("requestHash"))) throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "Ключ уже использован с другим телом запроса.");
            respond(x, 202, publicOrder(old)); return;
        }
        for (String field : List.of("serviceId", "slotId", "zoneId", "address", "phone")) {
            if (value(body, field) == null || value(body, field).isBlank()) throw new ApiException(400, "VALIDATION_ERROR", "Не заполнено поле " + field + ".");
        }
        String quotePath = "/internal/v1/services/" + value(body, "serviceId") + "/quote?zoneId=" + value(body, "zoneId");
        Map<String, Object> quote = call(PORTS.get("catalog"), quotePath, "GET", null, null);
        String id = UUID.randomUUID().toString();
        Map<String, Object> order = new ConcurrentHashMap<>();
        order.put("id", id);
        for (String field : List.of("serviceId", "slotId", "zoneId", "address", "phone")) order.put(field, value(body, field));
        order.put("description", value(body, "description") == null ? "Ремонт по выбранной услуге" : value(body, "description"));
        order.put("status", "WAITING_FOR_MASTER");
        order.put("createdAt", Instant.now().toString());
        order.put("amountMinor", quote.get("amountMinor"));
        order.put("currency", quote.get("currency"));
        order.put("declinedBy", new CopyOnWriteArrayList<String>());
        order.put("requestHash", fingerprint);
        orders.put(id, order);
        idempotency.put(key, id);
        broker.publish("repair.requested", Map.of("orderId", id, "serviceId", order.get("serviceId"), "slotId", order.get("slotId"),
                "zoneId", order.get("zoneId"), "address", order.get("address"), "description", order.get("description"),
                "amountMinor", order.get("amountMinor"), "currency", order.get("currency"), "createdAt", order.get("createdAt")));
        x.getResponseHeaders().set("Location", "/api/v1/orders/" + id);
        respond(x, 202, publicOrder(order));
    }

    private void onMasterDecision(HttpExchange x, String orderId) throws Exception {
        Map<String, Object> body = read(x);
        String masterId = value(body, "masterId"), choice = value(body, "decision");
        if (masterId == null || masterId.isBlank() || choice == null) throw new ApiException(400, "VALIDATION_ERROR", "Укажите masterId и decision.");
        Map<String, Object> order = orders.get(orderId);
        if (order == null) throw new ApiException(404, "ORDER_NOT_FOUND", "Заявка не найдена.");
        synchronized (order) {
            if (!"WAITING_FOR_MASTER".equals(order.get("status"))) throw new ApiException(409, "ORDER_ALREADY_ASSIGNED", "Заявка уже принята мастером или завершена.");
            @SuppressWarnings("unchecked") List<String> declinedBy = (List<String>) order.get("declinedBy");
            if (declinedBy.contains(masterId)) throw new ApiException(409, "MASTER_ALREADY_DECLINED", "Этот мастер уже отказался от заявки.");
            if ("DECLINE".equals(choice)) {
                declinedBy.add(masterId);
                respond(x, 200, Map.of("orderId", orderId, "decision", "DECLINED", "status", "WAITING_FOR_MASTER"));
                return;
            }
            if (!"ACCEPT".equals(choice)) throw new ApiException(400, "VALIDATION_ERROR", "decision должен быть ACCEPT или DECLINE.");
            String holdId = UUID.randomUUID().toString();
            String expiresAt = Instant.now().plus(15, ChronoUnit.MINUTES).toString();
            Map<String, Object> hold = Map.of("holdId", holdId, "orderId", orderId, "slotId", order.get("slotId"),
                    "zoneId", order.get("zoneId"), "expiresAt", expiresAt);
            call(PORTS.get("schedule"), "/internal/v1/holds", "POST", hold, "hold-" + orderId);
            String paymentId = UUID.randomUUID().toString();
            try {
                call(PORTS.get("payment"), "/internal/v1/payments", "POST", Map.of("orderId", orderId, "paymentId", paymentId,
                        "amountMinor", order.get("amountMinor"), "currency", order.get("currency"), "expiresAt", expiresAt), "payment-" + orderId);
            } catch (ApiException error) {
                call(PORTS.get("schedule"), "/internal/v1/holds/" + holdId + "/release", "POST", Map.of(), "release-" + orderId);
                throw error;
            }
            order.put("masterId", masterId);
            order.put("holdId", holdId);
            order.put("paymentId", paymentId);
            order.put("expiresAt", expiresAt);
            order.put("status", "AWAITING_PAYMENT");
            respond(x, 200, publicOrder(order));
        }
    }

    private void onCaptured(HttpExchange x) throws Exception {
        Map<String, Object> event = read(x);
        Map<String, Object> order = orders.get(value(event, "orderId"));
        if (order == null) { respond(x, 202, Map.of("ignored", true)); return; }
        if (List.of("CONFIRMED", "REFUND_PENDING", "REFUNDED").contains(order.get("status"))) { respond(x, 200, Map.of("status", order.get("status"))); return; }
        if (!"AWAITING_PAYMENT".equals(order.get("status"))) throw new ApiException(409, "ORDER_NOT_PAYABLE", "Оплатить можно только принятую мастером заявку.");
        order.put("status", "CONFIRMING");
        try {
            call(PORTS.get("schedule"), "/internal/v1/holds/" + order.get("holdId") + "/confirm", "POST", Map.of(), "confirm-" + order.get("id"));
            order.put("status", "CONFIRMED");
            broker.publish("order.confirmed", Map.of("orderId", order.get("id"), "phone", order.get("phone")));
            respond(x, 200, Map.of("status", "CONFIRMED"));
        } catch (ApiException e) {
            order.put("status", "REFUND_PENDING");
            broker.publish("payment.refund.requested", Map.of("orderId", order.get("id"), "paymentId", order.get("paymentId"),
                    "amountMinor", order.get("amountMinor"), "currency", order.get("currency"), "reason", e.code));
            respond(x, 202, Map.of("status", "REFUND_PENDING"));
        }
    }

    private void onRefunded(HttpExchange x) throws Exception {
        Map<String, Object> event = read(x), order = orders.get(value(event, "orderId"));
        if (order != null) { order.put("status", "REFUNDED"); broker.publish("order.refunded", Map.of("orderId", order.get("id"), "phone", order.get("phone"))); }
        respond(x, 200, Map.of("status", "REFUNDED"));
    }

    private Map<String, Object> publicOrder(Map<String, Object> order) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String field : List.of("id", "serviceId", "slotId", "zoneId", "address", "phone", "description", "status", "createdAt", "expiresAt", "masterId", "amountMinor", "currency")) {
            if (order.containsKey(field)) result.put(field, order.get(field));
        }
        return result;
    }
}
