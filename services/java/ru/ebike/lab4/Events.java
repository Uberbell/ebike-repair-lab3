package ru.ebike.lab4;

import java.time.Instant;
import java.util.Map;

final class Events {
    static void publish(String type, Map<String, Object> payload) {
        Http.call("broker", "/internal/v1/messages", "POST", Map.of(
                "eventId", Http.id(), "eventType", type, "occurredAt", Instant.now().toString(),
                "schemaVersion", 1, "correlationId", payload.get("orderId"), "payload", payload), null);
    }
}
