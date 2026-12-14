package ru.ebike.lab4;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class MicroserviceIntegrationTest {
    private static final String BASE = "http://127.0.0.1:3000";
    private static final String SERVICE = "1b594f0e-44ef-44c9-8762-251f7cbec101";
    private static final String HAPPY_SLOT = "1b594f0e-44ef-44c9-8762-251f7cbec102";
    private static final String SAGA_SLOT = "1b594f0e-44ef-44c9-8762-251f7cbec112";
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static MicroserviceRuntime runtime;

    @BeforeAll
    static void startServices() throws Exception {
        runtime = new MicroserviceRuntime();
        runtime.start();
    }

    @AfterAll
    static void stopServices() {
        if (runtime != null) runtime.close();
    }

    @Test
    void masterDispatchesRequestThenPaymentFlowAndCompensation() throws Exception {
        ApiResponse catalog = request("GET", "/api/v1/services?zoneId=msk-center", null, Map.of());
        assertEquals(200, catalog.statusCode());
        assertTrue(items(catalog.body()).stream().anyMatch(row -> SERVICE.equals(row.get("id"))));

        ApiResponse slots = request("GET", "/api/v1/slots?zoneId=msk-center&date=2030-04-15", null, Map.of());
        assertEquals(200, slots.statusCode());
        assertTrue(items(slots.body()).stream().anyMatch(row -> HAPPY_SLOT.equals(row.get("id"))));

        Map<String, Object> happyBody = orderBody(HAPPY_SLOT);
        Map<String, String> happyHeaders = Map.of("Idempotency-Key", "junit-happy-001");
        ApiResponse created = request("POST", "/api/v1/orders", happyBody, happyHeaders);
        assertEquals(202, created.statusCode());
        assertEquals("WAITING_FOR_MASTER", created.body().get("status"));
        String orderId = String.valueOf(created.body().get("id"));

        assertTrue(items(request("GET", "/api/v1/master/orders?masterId=master-001", null, Map.of()).body())
                .stream().anyMatch(row -> orderId.equals(row.get("orderId"))));
        ApiResponse decline = request("POST", "/api/v1/master/orders/" + orderId + "/decline",
                Map.of("masterId", "master-001"), Map.of());
        assertEquals("DECLINED", decline.body().get("decision"));
        assertTrue(items(request("GET", "/api/v1/master/orders?masterId=master-001", null, Map.of()).body())
                .stream().noneMatch(row -> orderId.equals(row.get("orderId"))));
        assertTrue(items(request("GET", "/api/v1/master/orders?masterId=master-002", null, Map.of()).body())
                .stream().anyMatch(row -> orderId.equals(row.get("orderId"))));
        ApiResponse accepted = request("POST", "/api/v1/master/orders/" + orderId + "/accept",
                Map.of("masterId", "master-002"), Map.of());
        assertEquals("AWAITING_PAYMENT", accepted.body().get("status"));

        ApiResponse replay = request("POST", "/api/v1/orders", happyBody, happyHeaders);
        assertEquals(202, replay.statusCode());
        assertEquals(orderId, replay.body().get("id"));
        assertEquals("AWAITING_PAYMENT", replay.body().get("status"));
        Map<String, Object> conflictingBody = orderBody(HAPPY_SLOT);
        conflictingBody.put("address", "Москва, другой адрес, 99");
        ApiResponse conflict = request("POST", "/api/v1/orders", conflictingBody, happyHeaders);
        assertEquals(409, conflict.statusCode());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.body().get("code"));

        Map<String, Object> payment = request("GET", "/api/v1/orders/" + orderId + "/payment", null, Map.of()).body();
        assertEquals(350000, ((Number) payment.get("amountMinor")).intValue());
        assertEquals(200, request("GET", "/internal/v1/payments/" + payment.get("paymentId"), null, Map.of()).statusCode());
        assertEquals(202, request("POST", "/webhooks/v1/payments", webhook("junit-capture-happy", payment),
                Map.of("X-Provider-Timestamp", Instant.now().toString())).statusCode());
        assertEquals("CONFIRMED", request("GET", "/api/v1/orders/" + orderId, null, Map.of()).body().get("status"));
        assertTrue(eventTypes(orderId).contains("order.confirmed"));
        assertTrue(eventTypes(orderId).contains("master.declined"));
        assertTrue(eventTypes(orderId).contains("master.accepted"));

        Map<String, Object> sagaRequest = orderBody(SAGA_SLOT);
        Map<String, Object> saga = request("POST", "/api/v1/orders", sagaRequest,
                Map.of("Idempotency-Key", "junit-saga-001")).body();
        String sagaOrderId = String.valueOf(saga.get("id"));
        assertEquals("WAITING_FOR_MASTER", saga.get("status"));
        assertEquals("AWAITING_PAYMENT", request("POST", "/api/v1/master/orders/" + sagaOrderId + "/accept",
                Map.of("masterId", "master-003"), Map.of()).body().get("status"));
        Map<String, Object> sagaPayment = request("GET", "/api/v1/orders/" + sagaOrderId + "/payment", null, Map.of()).body();
        Map<String, Object> hold = request("GET", "/internal/v1/demo/holds/by-order/" + sagaOrderId, null, Map.of()).body();
        assertEquals(200, request("POST", "/internal/v1/demo/holds/" + hold.get("holdId") + "/expire", Map.of(), Map.of()).statusCode());
        assertEquals(202, request("POST", "/webhooks/v1/payments", webhook("junit-capture-saga", sagaPayment),
                Map.of("X-Provider-Timestamp", Instant.now().toString())).statusCode());
        assertEquals("REFUNDED", request("GET", "/api/v1/orders/" + sagaOrderId, null, Map.of()).body().get("status"));
        assertEquals("REFUNDED", request("GET", "/api/v1/orders/" + sagaOrderId + "/payment", null, Map.of()).body().get("status"));
        assertTrue(eventTypes(sagaOrderId).contains("order.refunded"));
    }

    private static Map<String, Object> orderBody(String slotId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serviceId", SERVICE);
        body.put("slotId", slotId);
        body.put("zoneId", "msk-center");
        body.put("address", "Москва, ул. Примерная, д. 10");
        body.put("phone", "+79990000001");
        body.put("description", "Диагностика двигателя и контроллера");
        return body;
    }

    private static Map<String, Object> webhook(String eventId, Map<String, Object> payment) {
        return Map.of("providerEventId", eventId, "providerPaymentId", "junit-provider-" + eventId,
                "merchantReference", payment.get("paymentId"), "status", "CAPTURED",
                "occurredAt", Instant.now().toString(), "amountMinor", payment.get("amountMinor"),
                "currency", payment.get("currency"));
    }

    private static List<Map<String, Object>> items(Map<String, Object> response) {
        return JSON.convertValue(response.get("items"), new TypeReference<>() {});
    }

    private static List<String> eventTypes(String orderId) throws Exception {
        Map<String, Object> response = request("GET", "/api/v1/notifications?orderId=" + orderId, null, Map.of()).body();
        return items(response).stream().map(row -> String.valueOf(row.get("eventType"))).toList();
    }

    private static ApiResponse request(String method, String path, Object body,
                                       Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(BASE + path));
        headers.forEach(request::header);
        if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8));
        HttpResponse<String> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        Map<String, Object> parsed = response.body().isBlank() ? Map.of()
                : JSON.readValue(response.body(), new TypeReference<>() {});
        return new ApiResponse(response.statusCode(), parsed);
    }

    private record ApiResponse(int statusCode, Map<String, Object> body) {}
}
