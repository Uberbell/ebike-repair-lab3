package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static ru.ebike.lab4.MicroserviceRuntime.*;
import ru.ebike.lab4.MicroserviceRuntime.ApiException;

public final class PaymentService {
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


