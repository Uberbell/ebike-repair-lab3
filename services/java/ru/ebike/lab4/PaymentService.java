package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

import static ru.ebike.lab4.Http.*;

public final class PaymentService {
    private static final Pattern AUDIT = Pattern.compile("/api/v1/orders/([^/]+)/payment");
    private static final Pattern PAYMENT = Pattern.compile("/internal/v1/payments/([^/]+)");
    private final Map<String, Map<String, Object>> payments = new HashMap<>();
    private final Map<String, String> byOrder = new HashMap<>();
    private final Map<String, String> providerEvents = new HashMap<>();
    private final Idempotency idempotency = new Idempotency();

    synchronized void handle(HttpExchange x, String path) throws IOException {
        String method = x.getRequestMethod();
        if (method.equals("POST") && path.equals("/internal/v1/payments")) {
            Map<String, Object> input = read(x);
            var result = idempotency.execute("create", key(x), input, () -> new Reply(202, create(input)));
            send(x, result.status(), result.body());
            return;
        }
        var audit = AUDIT.matcher(path);
        if (method.equals("GET") && audit.matches()) {
            Auth.require(x, "operator");
            Map<String, Object> payment = new LinkedHashMap<>(payment(byOrder.get(uuid(audit.group(1), "orderId"))));
            payment.remove("checkoutUrl");
            send(x, 200, payment);
            return;
        }
        var payment = PAYMENT.matcher(path);
        if (method.equals("GET") && payment.matches()) {
            send(x, 200, payment(uuid(payment.group(1), "paymentId")));
            return;
        }
        if (method.equals("POST") && path.equals("/webhooks/v1/payments")) {
            byte[] raw = x.getRequestBody().readAllBytes();
            MockPaymentProvider.verify(x, raw);
            webhook(parse(raw));
            send(x, 202, Map.of("accepted", true));
            return;
        }
        if (method.equals("POST") && path.equals("/internal/v1/events")) {
            var event = read(x);
            if (!"payment.refund.requested".equals(event.get("eventType"))) throw bad("eventType");
            refund(payload(event));
            send(x, 200, Map.of("accepted", true));
            return;
        }
        throw route();
    }

    private Map<String, Object> create(Map<String, Object> input) {
        fields(input, "orderId", "paymentId", "amountMinor", "currency", "expiresAt");
        String paymentId = uuid(input.get("paymentId"), "paymentId");
        String orderId = uuid(input.get("orderId"), "orderId");
        Map<String, Object> data = new LinkedHashMap<>(Map.of("paymentId", paymentId, "orderId", orderId,
                "amountMinor", amount(input), "currency", rub(input), "expiresAt", instant(input.get("expiresAt"), "expiresAt").toString(),
                "status", "PENDING", "checkoutUrl", MockPaymentProvider.checkout(paymentId)));
        if (payments.containsKey(paymentId) || byOrder.containsKey(orderId)) {
            throw conflict("PAYMENT_ALREADY_EXISTS", "Для заявки уже создан платёж.");
        }
        payments.put(paymentId, data);
        byOrder.put(orderId, paymentId);
        return data;
    }

    private void webhook(Map<String, Object> input) {
        fields(input, "providerEventId", "providerPaymentId", "merchantReference", "status",
                "occurredAt", "amountMinor", "currency", "merchantRefundReference");
        String eventId = text(input, "providerEventId", 1, 128);
        text(input, "providerPaymentId", 1, 128);
        String status = text(input, "status", 1, 16);
        String at = instant(input.get("occurredAt"), "occurredAt").toString();
        Map<String, Object> payment = payment(uuid(input.get("merchantReference"), "merchantReference"));
        checkAmount(input, payment);
        String fingerprint = RequestFingerprint.hash(input);
        if (providerEvents.containsKey(eventId)) {
            if (!fingerprint.equals(providerEvents.get(eventId))) throw conflict("PROVIDER_EVENT_CONFLICT", "Событие уже принято с другим телом.");
            return;
        }
        switch (status) {
            case "CAPTURED" -> {
                if (Set.of("PENDING", "FAILED").contains(payment.get("status"))) {
                    var data = paymentEvent(payment);
                    data.put("capturedAt", at);
                    Events.publish("payment.captured", data);
                    payment.put("status", "CAPTURED");
                    payment.put("capturedAt", at);
                    payment.remove("failureReason");
                }
            }
            case "DECLINED", "EXPIRED" -> {
                if ("PENDING".equals(payment.get("status"))) {
                    String reason = status.equals("DECLINED") ? "DECLINED" : "SESSION_EXPIRED";
                    Events.publish("payment.failed", Map.of("orderId", payment.get("orderId"), "paymentId", payment.get("paymentId"), "reason", reason));
                    payment.put("status", "FAILED");
                    payment.put("failureReason", reason);
                }
            }
            case "REFUNDED" -> {
                String refundId = uuid(input.get("merchantRefundReference"), "merchantRefundReference");
                if (!refundId.equals(payment.get("refundId"))) throw conflict("REFUND_MISMATCH", "Номер возврата не совпадает.");
                completeRefund(payment, refundId, at);
            }
            default -> throw bad("status");
        }
        providerEvents.put(eventId, fingerprint);
    }

    private void refund(Map<String, Object> command) {
        var payment = payment(uuid(command.get("paymentId"), "paymentId"));
        String refundId = uuid(command.get("refundId"), "refundId");
        if (!Objects.equals(payment.get("orderId"), command.get("orderId"))) throw conflict("PAYMENT_ORDER_MISMATCH", "Платёж другого заказа.");
        checkAmount(command, payment);
        if (refundId.equals(payment.get("refundId")) && "REFUNDED".equals(payment.get("status"))) return;
        if (!"CAPTURED".equals(payment.get("status"))) throw conflict("PAYMENT_NOT_REFUNDABLE", "Возврат возможен после списания.");
        completeRefund(payment, refundId, MockPaymentProvider.refund().toString());
    }

    private void completeRefund(Map<String, Object> payment, String refundId, String at) {
        if ("REFUNDED".equals(payment.get("status"))) return;
        var data = paymentEvent(payment);
        data.put("refundId", refundId);
        data.put("refundedAt", at);
        Events.publish("payment.refunded", data);
        payment.put("status", "REFUNDED");
        payment.put("refundId", refundId);
        payment.put("refundedAt", at);
    }

    private static Map<String, Object> paymentEvent(Map<String, Object> payment) {
        return new LinkedHashMap<>(Map.of("orderId", payment.get("orderId"), "paymentId", payment.get("paymentId"),
                "amountMinor", payment.get("amountMinor"), "currency", payment.get("currency")));
    }

    private static void checkAmount(Map<String, Object> input, Map<String, Object> payment) {
        if (amount(input) != ((Number) payment.get("amountMinor")).longValue() || !rub(input).equals(payment.get("currency"))) {
            throw conflict("PAYMENT_AMOUNT_MISMATCH", "Сумма или валюта не совпадает.");
        }
    }

    private Map<String, Object> payment(String paymentId) {
        Map<String, Object> payment = payments.get(paymentId);
        if (payment == null) throw missing("PAYMENT_NOT_FOUND", "Платёж не найден.");
        return payment;
    }
}
