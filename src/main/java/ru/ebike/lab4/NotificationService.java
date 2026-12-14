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

public final class NotificationService {
        private final List<Map<String, Object>> notifications = new CopyOnWriteArrayList<>();
        private final Map<String, Boolean> seen = new ConcurrentHashMap<>();
        NotificationService(MockBroker broker) {
            broker.subscribe("master.accepted", e -> record(e, "master.accepted"));
            broker.subscribe("master.declined", e -> record(e, "master.declined"));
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


