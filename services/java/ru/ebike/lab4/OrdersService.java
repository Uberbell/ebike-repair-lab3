package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static ru.ebike.lab4.Http.*;

public final class OrdersService {
    private static final Pattern ORDER = Pattern.compile("/api/v1/orders/([^/]+)");
    private static final Pattern DECISION = Pattern.compile("/internal/v1/orders/([^/]+)/master-decision");
    private static final class Order {
        final String owner;
        final Map<String, Object> view;
        final Set<String> declinedBy = new HashSet<>();
        final String slotStartsAt;
        String holdId;
        String refundReason;
        final String paymentId = id();
        final String refundId = id();
        final String confirmKey = id();
        final String releaseKey = id();
        int version = 1;

        Order(String owner, Map<String, Object> view, String slotStartsAt) {
            this.owner = owner;
            this.view = view;
            this.slotStartsAt = slotStartsAt;
        }

        String status() { return String.valueOf(view.get("status")); }
        void status(String status) {
            if (!status.equals(status())) {
                view.put("status", status);
                version++;
            }
        }

        Map<String, Object> snapshot() {
            synchronized (this) { return Map.copyOf(view); }
        }
    }

    private final Map<String, Order> orders = new ConcurrentHashMap<>();
    private final Idempotency creates = new Idempotency();

    void handle(HttpExchange x, String path) throws IOException {
        String method = x.getRequestMethod();
        if (path.equals("/api/v1/orders") && method.equals("POST")) {
            String owner = Auth.require(x, "client");
            Map<String, Object> body = read(x);
            Reply result = creates.execute(owner, key(x), body, () -> new Reply(202, create(owner, body)));
            x.getResponseHeaders().set("Location", "/api/v1/orders/" + result.body().get("id"));
            send(x, result.status(), result.body());
            return;
        }
        if (path.equals("/api/v1/orders") && method.equals("GET")) {
            String owner = Auth.require(x, "client");
            var list = orders.values().stream().filter(order -> order.owner.equals(owner)).map(Order::snapshot)
                    .sorted(Comparator.comparing(order -> String.valueOf(order.get("createdAt")), Comparator.reverseOrder())).toList();
            send(x, 200, page(list, query(x)));
            return;
        }
        var orderPath = ORDER.matcher(path);
        if (method.equals("GET") && orderPath.matches()) {
            String owner = Auth.require(x, "client");
            Order order = order(uuid(orderPath.group(1), "orderId"));
            if (!order.owner.equals(owner)) throw missing("ORDER_NOT_FOUND", "Заявка не найдена.");
            send(x, 200, order.snapshot());
            return;
        }
        var decision = DECISION.matcher(path);
        if (method.equals("POST") && decision.matches()) {
            var body = read(x);
            String orderId = uuid(decision.group(1), "orderId");
            send(x, 200, decide(orderId, body));
            return;
        }
        if (method.equals("POST") && path.equals("/internal/v1/events")) {
            onEvent(read(x));
            send(x, 200, Map.of("accepted", true));
            return;
        }
        throw route();
    }

    private Map<String, Object> create(String owner, Map<String, Object> body) {
        fields(body, "serviceId", "slotId", "zoneId", "address", "phone", "description");
        String serviceId = uuid(body.get("serviceId"), "serviceId");
        String slotId = uuid(body.get("slotId"), "slotId");
        String zone = zone(text(body, "zoneId", 1, 40));
        String address = text(body, "address", 5, 300);
        String phone = text(body, "phone", 9, 16);
        if (!phone.matches("\\+[1-9][0-9]{7,14}")) throw bad("phone");
        String description = body.containsKey("description") ? text(body, "description", 0, 1000) : "Ремонт по выбранной услуге";

        var quote = call("catalog", "/internal/v1/services/" + serviceId + "/quote?zoneId=" + zone, "GET", null, null);
        var slot = call("schedule", "/internal/v1/slots/" + slotId, "GET", null, null);
        if (!zone.equals(slot.get("zoneId"))) throw missing("SLOT_NOT_FOUND", "Окно находится в другой зоне.");
        String id = id();
        String createdAt = Instant.now().toString();
        Map<String, Object> view = new LinkedHashMap<>(Map.ofEntries(Map.entry("id", id), Map.entry("serviceId", serviceId),
                Map.entry("slotId", slotId), Map.entry("zoneId", zone), Map.entry("address", address), Map.entry("phone", phone),
                Map.entry("description", description), Map.entry("status", "WAITING_FOR_MASTER"), Map.entry("createdAt", createdAt),
                Map.entry("amountMinor", quote.get("amountMinor")), Map.entry("currency", quote.get("currency"))));
        Order order = new Order(owner, view, String.valueOf(slot.get("startsAt")));
        Map<String, Object> initialResponse = Map.copyOf(view);
        orders.put(id, order);
        try {
            Events.publish("repair.requested", Map.of("orderId", id, "serviceId", serviceId, "slotId", slotId,
                    "zoneId", zone, "address", address, "description", description, "createdAt", createdAt,
                    "amountMinor", quote.get("amountMinor"), "currency", quote.get("currency")));
            return initialResponse;
        } catch (Http.Error e) {
            orders.remove(id);
            throw e;
        }
    }

    private Map<String, Object> decide(String orderId, Map<String, Object> body) {
        String master = text(body, "masterId", 1, 64);
        String choice = text(body, "decision", 1, 10);
        Order order = order(orderId);
        synchronized (order) {
            if (!"WAITING_FOR_MASTER".equals(order.status())) throw conflict("ORDER_ALREADY_ASSIGNED", "У заявки уже есть мастер.");
            if (order.declinedBy.contains(master)) throw conflict("MASTER_ALREADY_DECLINED", "Этот мастер уже отказался.");
            if (choice.equals("DECLINE")) {
                order.declinedBy.add(master);
                return Map.of("orderId", orderId, "decision", "DECLINED", "status", order.status());
            }
            if (!choice.equals("ACCEPT")) throw bad("decision");
            accept(orderId, order, master);
            return Map.copyOf(order.view);
        }
    }

    private void accept(String orderId, Order order, String master) {
        String expiresAt = Instant.now().plusSeconds(900).toString();
        // Each attempt has new reservation identifiers. A released hold stays in the schedule's history.
        String activeHoldId = id();
        var hold = call("schedule", "/internal/v1/holds", "POST", Map.of("holdId", activeHoldId, "orderId", orderId,
                "slotId", order.view.get("slotId"), "zoneId", order.view.get("zoneId"), "expiresAt", expiresAt), id());
        Map<String, Object> payment;
        try {
            payment = call("payment", "/internal/v1/payments", "POST", Map.of("orderId", orderId,
                    "paymentId", order.paymentId, "amountMinor", order.view.get("amountMinor"),
                    "currency", order.view.get("currency"), "expiresAt", expiresAt), id());
        } catch (Http.Error e) {
            if (e.status >= 500) {
                try { payment = call("payment", "/internal/v1/payments/" + order.paymentId, "GET", null, null); }
                catch (Http.Error readFailure) {
                    release(activeHoldId, id());
                    throw e;
                }
            } else {
                release(activeHoldId, id());
                throw e;
            }
        }
        order.holdId = String.valueOf(hold.get("holdId"));
        order.view.put("masterId", master);
        order.view.put("expiresAt", expiresAt);
        order.view.put("checkoutUrl", payment.get("checkoutUrl"));
        order.status("AWAITING_PAYMENT");
    }

    private void onEvent(Map<String, Object> message) {
        Map<String, Object> event = payload(message);
        String id = uuid(event.get("orderId"), "orderId");
        Order order = order(id);
        synchronized (order) {
            if (!order.paymentId.equals(event.get("paymentId"))) throw conflict("PAYMENT_ORDER_MISMATCH", "Неверный платёж.");
            String type = String.valueOf(message.get("eventType"));
            if (!type.equals("payment.failed") && (amount(event) != amount(order.view) || !rub(event).equals(order.view.get("currency")))) {
                throw conflict("PAYMENT_AMOUNT_MISMATCH", "Сумма или валюта не совпадает.");
            }
            switch (type) {
                case "payment.captured" -> captured(id, order);
                case "payment.failed" -> failed(id, order, String.valueOf(event.get("reason")));
                case "payment.refunded" -> refunded(id, order, event);
                default -> throw bad("eventType");
            }
        }
    }

    private void captured(String id, Order order) {
        if (Set.of("CONFIRMED", "REFUNDED").contains(order.status())) return;
        if (Set.of("CANCELLED", "CANCELLING").contains(order.status())) {
            refund(id, order, "LATE_PAYMENT");
            return;
        }
        if (order.status().equals("REFUND_PENDING")) {
            refund(id, order, order.refundReason);
            return;
        }
        if (!Set.of("AWAITING_PAYMENT", "CONFIRMING").contains(order.status())) throw conflict("ORDER_NOT_PAYABLE", "Мастер ещё не принял заявку.");
        order.status("CONFIRMING");
        order.view.remove("checkoutUrl");
        try {
            call("schedule", "/internal/v1/holds/" + order.holdId + "/confirm", "POST", Map.of(), order.confirmKey);
        } catch (Http.Error e) {
            if (e.status >= 500) throw e;
            order.view.put("failureReason", "HOLD_UNAVAILABLE");
            refund(id, order, "HOLD_UNAVAILABLE");
            return;
        }
        Events.publish("order.confirmed", Map.of("orderId", id, "orderVersion", order.version + 1,
                "phone", order.view.get("phone"), "slotStartsAt", order.slotStartsAt));
        order.status("CONFIRMED");
    }

    private void failed(String id, Order order, String providerReason) {
        if (!Set.of("AWAITING_PAYMENT", "CANCELLING").contains(order.status())) return;
        order.status("CANCELLING");
        order.view.remove("checkoutUrl");
        release(order.holdId, order.releaseKey);
        String reason = providerReason.equals("SESSION_EXPIRED") ? "CHECKOUT_EXPIRED" : "PAYMENT_FAILED";
        Events.publish("order.cancelled", Map.of("orderId", id, "orderVersion", order.version + 1,
                "phone", order.view.get("phone"), "reason", reason));
        order.view.put("failureReason", reason);
        order.status("CANCELLED");
    }

    private void refund(String id, Order order, String reason) {
        order.refundReason = reason;
        order.status("REFUND_PENDING");
        Events.publish("payment.refund.requested", Map.of("orderId", id, "paymentId", order.paymentId,
                "refundId", order.refundId, "reason", reason, "amountMinor", order.view.get("amountMinor"),
                "currency", order.view.get("currency")));
    }

    private void refunded(String id, Order order, Map<String, Object> event) {
        if (!"REFUND_PENDING".equals(order.status())) return;
        if (!order.refundId.equals(event.get("refundId"))) throw conflict("REFUND_MISMATCH", "Неверный номер возврата.");
        Events.publish("order.refunded", Map.of("orderId", id, "orderVersion", order.version + 1,
                "phone", order.view.get("phone"), "amountMinor", order.view.get("amountMinor"), "currency", order.view.get("currency")));
        order.status("REFUNDED");
    }

    private static void release(String holdId, String releaseKey) {
        call("schedule", "/internal/v1/holds/" + holdId + "/release", "POST", Map.of(), releaseKey);
    }

    private Order order(String id) {
        Order order = orders.get(id);
        if (order == null) throw missing("ORDER_NOT_FOUND", "Заявка не найдена.");
        return order;
    }
}
