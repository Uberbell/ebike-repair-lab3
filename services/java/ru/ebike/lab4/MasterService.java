package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static ru.ebike.lab4.Http.*;

public final class MasterService {
    private static final Pattern DECISION = Pattern.compile("/api/v1/master/orders/([^/]+)/(accept|decline)");
    private final Map<String, Map<String, Object>> offers = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> declinedBy = new ConcurrentHashMap<>();
    private final Set<String> seenEvents = ConcurrentHashMap.newKeySet();
    private final Idempotency decisions = new Idempotency();

    void handle(HttpExchange x, String path) throws IOException {
        String method = x.getRequestMethod();
        if (method.equals("POST") && path.equals("/internal/v1/events")) {
            Map<String, Object> event = read(x);
            if (!"repair.requested".equals(event.get("eventType"))) throw bad("eventType");
            Map<String, Object> offer = payload(event);
            if (seenEvents.add(String.valueOf(event.get("eventId")))) offers.put(String.valueOf(offer.get("orderId")), offer);
            send(x, 200, Map.of("accepted", true));
            return;
        }
        if (method.equals("GET") && path.equals("/api/v1/master/orders")) {
            var query = query(x);
            String master = requireMaster(x, query.get("masterId"));
            var items = offers.values().stream()
                    .filter(offer -> !declinedBy.getOrDefault(String.valueOf(offer.get("orderId")), Set.of()).contains(master))
                    .sorted(Comparator.comparing(offer -> String.valueOf(offer.get("createdAt")))).toList();
            send(x, 200, page(items, query));
            return;
        }
        var decision = DECISION.matcher(path);
        if (method.equals("POST") && decision.matches()) {
            var body = read(x);
            fields(body, "masterId");
            String master = requireMaster(x, text(body, "masterId", 1, 64));
            String orderId = uuid(decision.group(1), "orderId");
            String action = decision.group(2);
            String key = x.getRequestHeaders().getFirst("Idempotency-Key") == null
                    ? UUID.nameUUIDFromBytes((orderId + "/" + action).getBytes(StandardCharsets.UTF_8)).toString() : key(x);
            Reply result = decisions.execute(master, key, Map.of("orderId", orderId, "action", action),
                    () -> new Reply(200, decide(orderId, master, action)));
            send(x, result.status(), result.body());
            return;
        }
        throw route();
    }

    private String requireMaster(HttpExchange exchange, String masterId) {
        String subject = Auth.require(exchange, "master");
        if (masterId == null || masterId.isBlank()) throw bad("masterId");
        if (!subject.equals(masterId)) throw new Http.Error(403, "ACCESS_DENIED", "Запрос сделан от имени другого мастера.");
        return subject;
    }

    private Map<String, Object> decide(String orderId, String master, String action) {
        if (!offers.containsKey(orderId)) throw missing("ORDER_NOT_AVAILABLE", "Заявка недоступна мастеру.");
        Map<String, Object> result = call("orders", "/internal/v1/orders/" + orderId + "/master-decision", "POST",
                Map.of("masterId", master, "decision", action.toUpperCase(Locale.ROOT)), null);
        if (action.equals("accept")) {
            offers.remove(orderId);
            declinedBy.remove(orderId);
        } else {
            declinedBy.computeIfAbsent(orderId, ignored -> ConcurrentHashMap.newKeySet()).add(master);
        }
        return result;
    }
}
