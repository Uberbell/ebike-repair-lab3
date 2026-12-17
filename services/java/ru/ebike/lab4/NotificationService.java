package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static ru.ebike.lab4.Http.*;

public final class NotificationService {
    private static final Set<String> TOPICS = Set.of("order.confirmed", "order.cancelled", "order.refunded");
    private final Map<String, Map<String, Object>> byEvent = new ConcurrentHashMap<>();

    void handle(HttpExchange x, String path) throws IOException {
        String method = x.getRequestMethod();
        if (method.equals("POST") && path.equals("/internal/v1/events")) {
            var event = read(x);
            String type = text(event, "eventType", 1, 64);
            if (!TOPICS.contains(type)) throw bad("eventType");
            String id = uuid(event.get("eventId"), "eventId");
            String order = uuid(payload(event).get("orderId"), "orderId");
            byEvent.computeIfAbsent(id, ignored -> Map.of("id", id(), "orderId", order, "eventId", id,
                    "eventType", type, "status", "SUBMITTED", "attemptCount", 1, "updatedAt", Instant.now().toString()));
            send(x, 200, Map.of("accepted", true));
            return;
        }
        if (method.equals("GET") && path.equals("/api/v1/notifications")) {
            Auth.require(x, "operator");
            var query = query(x);
            String orderId = query.containsKey("orderId") ? uuid(query.get("orderId"), "orderId") : null;
            var rows = byEvent.values().stream().filter(row -> orderId == null || orderId.equals(row.get("orderId")))
                    .sorted(Comparator.comparing(row -> String.valueOf(row.get("updatedAt")))).toList();
            send(x, 200, page(rows, query));
            return;
        }
        throw route();
    }
}
