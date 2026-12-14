package ru.ebike.lab4;

import java.time.Instant;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class MockBroker {
        private final Map<String, List<Consumer<Map<String, Object>>>> subscriptions = new ConcurrentHashMap<>();
        private final ExecutorService dispatcher = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "mock-amqp-dispatcher"); t.setDaemon(true); return t; });
        void subscribe(String topic, Consumer<Map<String, Object>> consumer) { subscriptions.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>()).add(consumer); }
        void publish(String topic, Map<String, Object> payload) {
            Map<String, Object> event = new LinkedHashMap<>(payload);
            event.put("eventId", UUID.randomUUID().toString()); event.put("occurredAt", Instant.now().toString()); event.put("eventType", topic);
            CompletableFuture.runAsync(() -> subscriptions.getOrDefault(topic, List.of()).forEach(c -> c.accept(event)), dispatcher).join();
        }
        void close() { dispatcher.shutdownNow(); }
}

