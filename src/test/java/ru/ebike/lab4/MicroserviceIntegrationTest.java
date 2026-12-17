package ru.ebike.lab4;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static ru.ebike.lab4.MicroserviceRuntime.*;

class MicroserviceIntegrationTest {
    private static MicroserviceRuntime runtime;

    @BeforeAll static void start() throws Exception {
        runtime = new MicroserviceRuntime();
        runtime.start();
    }

    @AfterAll static void stop() { if (runtime != null) runtime.close(); }

    @Test void catalogAndScheduleReturnOnlyContractFieldsAndSupportPagination() {
        var catalog = ok("GET", "/api/v1/services?zoneId=msk-center&page=1&size=1", "client", "alice", null);
        assertEquals(true, catalog.get("hasNext"));
        assertEquals(SERVICE_ID, items(catalog).getFirst().get("id"));
        var slots = ok("GET", "/api/v1/slots?zoneId=msk-center&date=2030-04-15", "client", "alice", null);
        items(slots).forEach(item -> {
            assertEquals(Set.of("id", "zoneId", "startsAt", "endsAt"), item.keySet());
            assertTrue(String.valueOf(item.get("startsAt")).matches("2030-04-15T[0-9]{2}:00:00\\+03:00"));
        });
        assertEquals(400, send("GET", "/api/v1/slots?zoneId=msk-center", "client", "alice", null, Map.of()).status());
    }

    @Test void masterDeclinesThenAnotherAcceptsAndPaymentConfirms() throws Exception {
        String key = Http.id();
        var body = orderBody(SLOT_HAPPY);
        var created = send("POST", "/api/v1/orders", "client", "alice", body, Map.of("Idempotency-Key", key));
        assertEquals(202, created.status());
        assertEquals("WAITING_FOR_MASTER", created.body().get("status"));
        String orderId = String.valueOf(created.body().get("id"));
        assertEquals("/api/v1/orders/" + orderId, created.location());

        awaitOffer(orderId, "master-1");
        var decline = ok("POST", decision(orderId, "decline"), "master", "master-1", Map.of("masterId", "master-1"));
        assertEquals("DECLINED", decline.get("decision"));
        assertFalse(sees(orderId, "master-1"));
        assertTrue(sees(orderId, "master-2"));
        var accepted = ok("POST", decision(orderId, "accept"), "master", "master-2", Map.of("masterId", "master-2"));
        assertEquals("AWAITING_PAYMENT", accepted.get("status"));
        assertEquals("master-2", accepted.get("masterId"));
        assertTrue(String.valueOf(accepted.get("checkoutUrl")).contains("mock-payment.local"));
        assertEquals(404, send("POST", decision(orderId, "accept"), "master", "master-3", Map.of("masterId", "master-3"), Map.of()).status());

        var replay = send("POST", "/api/v1/orders", "client", "alice", body, Map.of("Idempotency-Key", key));
        assertEquals(created, replay);
        var other = new LinkedHashMap<>(body);
        other.put("address", "Москва, другой адрес, 99");
        var conflict = send("POST", "/api/v1/orders", "client", "alice", other, Map.of("Idempotency-Key", key));
        assertEquals(409, conflict.status());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.body().get("code"));
        assertEquals("application/problem+json", conflict.contentType());
        assertEquals(404, send("GET", "/api/v1/orders/" + orderId, "client", "bob", null, Map.of()).status());

        assertEquals(350000, audit(orderId).get("amountMinor"));
        assertFalse(audit(orderId).containsKey("checkoutUrl"));
        signal(orderId, "CAPTURED");
        awaitOrder(orderId, "CONFIRMED");
        awaitNotification(orderId, "order.confirmed");
    }

    @Test void successfulChargeAfterHoldExpiresIsFullyRefunded() throws Exception {
        String orderId = createAndAccept(SLOT_SAGA);
        assertEquals("EXPIRED", ok("POST", "/demo/v1/holds/" + orderId + "/expire", "operator", "support", null).get("status"));
        signal(orderId, "CAPTURED");

        awaitOrder(orderId, "REFUNDED");
        var payment = audit(orderId);
        assertEquals("REFUNDED", payment.get("status"));
        assertNotNull(payment.get("refundId"));
        assertNotNull(payment.get("refundedAt"));
        awaitNotification(orderId, "order.refunded");
    }

    @Test void declinedPaymentCancelsTheOrderAndReleasesItsSlot() throws Exception {
        String orderId = createAndAccept(SLOT_DECLINED);
        signal(orderId, "DECLINED");
        awaitOrder(orderId, "CANCELLED");
        assertEquals("FAILED", audit(orderId).get("status"));
        assertEquals("PAYMENT_FAILED", order(orderId).get("failureReason"));
        awaitNotification(orderId, "order.cancelled");
        var slots = ok("GET", "/api/v1/slots?zoneId=msk-center&date=2030-04-16", "client", "alice", null);
        assertTrue(items(slots).stream().anyMatch(slot -> SLOT_DECLINED.equals(slot.get("id"))));
    }

    @Test void gatewayRejectsInternalRoutesAndUnsignedWebhook() {
        assertEquals(404, send("GET", "/internal/v1/holds/" + Http.id(), "operator", "support", null, Map.of()).status());
        var unsigned = send("POST", "/webhooks/v1/payments", null, null, Map.of(), Map.of("X-Provider-Timestamp", Instant.now().toString()));
        assertEquals(401, unsigned.status());
        assertEquals("INVALID_WEBHOOK_SIGNATURE", unsigned.body().get("code"));
        assertEquals(401, send("GET", "/api/v1/services", null, null, null, Map.of()).status());
        assertEquals(403, send("GET", "/api/v1/notifications", "client", "alice", null, Map.of()).status());
    }

    private static Map<String, Object> orderBody(String slot) {
        return Map.of("serviceId", SERVICE_ID, "slotId", slot, "zoneId", ZONE, "address", "Москва, ул. Примерная, д. 10",
                "phone", "+79990000001", "description", "Диагностика двигателя и контроллера");
    }

    private static String createAndAccept(String slot) throws Exception {
        var created = send("POST", "/api/v1/orders", "client", "alice", orderBody(slot), Map.of("Idempotency-Key", Http.id()));
        assertEquals(202, created.status());
        String id = String.valueOf(created.body().get("id"));
        awaitOffer(id, "master-1");
        assertEquals("AWAITING_PAYMENT", ok("POST", decision(id, "accept"), "master", "master-1", Map.of("masterId", "master-1")).get("status"));
        return id;
    }

    private static String decision(String orderId, String operation) { return "/api/v1/master/orders/" + orderId + "/" + operation; }

    private static boolean sees(String id, String master) {
        return items(ok("GET", "/api/v1/master/orders?masterId=" + master, "master", master, null))
                .stream().anyMatch(item -> id.equals(item.get("orderId")));
    }

    private static void awaitOffer(String id, String master) throws Exception {
        await("Заявка видна мастеру", () -> sees(id, master));
    }

    private static Map<String, Object> order(String id) { return ok("GET", "/api/v1/orders/" + id, "client", "alice", null); }

    private static Map<String, Object> audit(String id) {
        return ok("GET", "/api/v1/orders/" + id + "/payment", "operator", "support", null);
    }

    private static void signal(String orderId, String status) {
        String paymentId = String.valueOf(audit(orderId).get("paymentId"));
        var receipt = send("POST", "/demo/v1/payments/" + paymentId + "/result", "operator", "support",
                Map.of("status", status, "providerEventId", Http.id()), Map.of());
        assertEquals(202, receipt.status(), receipt.body().toString());
        assertEquals(Map.of("accepted", true), receipt.body());
    }

    private static void awaitOrder(String orderId, String status) throws Exception {
        await("Статус " + status, () -> status.equals(order(orderId).get("status")));
    }

    private static void awaitNotification(String orderId, String event) throws Exception {
        await("Уведомление " + event, () -> items(ok("GET", "/api/v1/notifications?orderId=" + orderId, "operator", "support", null))
                .stream().anyMatch(row -> event.equals(row.get("eventType")) && "SUBMITTED".equals(row.get("status"))));
    }

    private static void await(String message, java.util.function.BooleanSupplier condition) throws Exception {
        Instant until = Instant.now().plus(Duration.ofSeconds(6));
        while (Instant.now().isBefore(until)) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(25);
        }
        fail(message + " не появился вовремя.");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("items");
    }

    private static Map<String, Object> ok(String method, String path, String role, String subject, Object body) {
        var response = send(method, path, role, subject, body, Map.of());
        assertEquals(200, response.status(), response.body().toString());
        return response.body();
    }

    private static Response send(String method, String path, String role, String subject, Object body, Map<String, String> extra) {
        var headers = new HashMap<>(extra);
        if (role != null) headers.put("Authorization", "Bearer " + Auth.issue(role, subject));
        if (body != null) headers.put("Content-Type", "application/json");
        var response = Http.request(3000, path, method, Http.bytes(body), headers);
        return new Response(response.statusCode(), Http.parse(response.body()), response.headers().firstValue("location").orElse(null),
                response.headers().firstValue("content-type").orElse(null));
    }

    private record Response(int status, Map<String, Object> body, String location, String contentType) {}
}
