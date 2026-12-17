package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

final class MockBroker implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(MockBroker.class.getName());
    private static final Map<String, List<String>> SUBSCRIPTIONS = Map.of(
            "repair.requested", List.of("masters"),
            "payment.captured", List.of("orders"),
            "payment.failed", List.of("orders"),
            "payment.refund.requested", List.of("payment"),
            "payment.refunded", List.of("orders"),
            "order.confirmed", List.of("notification"),
            "order.cancelled", List.of("notification"),
            "order.refunded", List.of("notification"));
    private final ScheduledExecutorService queue = Executors.newSingleThreadScheduledExecutor();

    void handle(HttpExchange x, String path) throws IOException {
        if (!x.getRequestMethod().equals("POST") || !path.equals("/internal/v1/messages")) throw Http.route();
        Map<String, Object> message = Http.read(x);
        List<String> subscribers = SUBSCRIPTIONS.get(String.valueOf(message.get("eventType")));
        if (subscribers == null || !Integer.valueOf(1).equals(message.get("schemaVersion"))) throw Http.bad("eventType/schemaVersion");
        Http.uuid(message.get("eventId"), "eventId");
        String correlationId = Http.uuid(message.get("correlationId"), "correlationId");
        Http.instant(message.get("occurredAt"), "occurredAt");
        if (!(message.get("payload") instanceof Map<?, ?> payload) || !correlationId.equals(payload.get("orderId"))) {
            throw Http.bad("payload.orderId");
        }
        for (String subscriber : subscribers) queue.execute(() -> deliver(subscriber, message, 1));
        Http.send(x, 202, Map.of("accepted", true));
    }

    private void deliver(String subscriber, Map<String, Object> message, int attempt) {
        try {
            Http.call(subscriber, "/internal/v1/events", "POST", message, null);
        } catch (Http.Error error) {
            if (error.status >= 500 && attempt < 3) {
                queue.schedule(() -> deliver(subscriber, message, attempt + 1), attempt * 250L, TimeUnit.MILLISECONDS);
            } else {
                LOG.warning(() -> "Delivery failed: " + message.get("eventId") + " to " + subscriber + " (" + error.code + ")");
            }
        }
    }

    @Override public void close() { queue.shutdownNow(); }
}
