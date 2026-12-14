package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static ru.ebike.lab4.MicroserviceRuntime.*;
import ru.ebike.lab4.MicroserviceRuntime.ApiException;

public final class MasterService {
    private final MockBroker broker;
    private final Map<String, Map<String, Object>> offers = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> declinedBy = new ConcurrentHashMap<>();

    MasterService(MockBroker broker) {
        this.broker = broker;
        broker.subscribe("repair.requested", event -> offers.put(String.valueOf(event.get("orderId")), event));
        broker.subscribe("master.accepted", event -> offers.remove(String.valueOf(event.get("orderId"))));
    }

    void handle(HttpExchange x, String path) throws Exception {
        Matcher decision = Pattern.compile("/api/v1/master/orders/([^/]+)/(accept|decline)").matcher(path);
        if (x.getRequestMethod().equals("GET") && path.equals("/api/v1/master/orders")) {
            String masterId = query(x).get("masterId");
            if (masterId == null || masterId.isBlank()) throw new ApiException(400, "VALIDATION_ERROR", "Нужен параметр masterId.");
            List<Map<String, Object>> visible = offers.values().stream()
                    .filter(order -> !declinedBy.getOrDefault(String.valueOf(order.get("orderId")), Set.of()).contains(masterId))
                    .sorted(Comparator.comparing(order -> String.valueOf(order.get("createdAt")))).toList();
            respond(x, 200, Map.of("items", visible, "page", 1, "size", visible.size(), "hasNext", false)); return;
        }
        if (x.getRequestMethod().equals("POST") && decision.matches()) {
            Map<String, Object> body = read(x);
            String masterId = value(body, "masterId");
            if (masterId == null || masterId.isBlank()) throw new ApiException(400, "VALIDATION_ERROR", "Нужно указать masterId.");
            String orderId = decision.group(1), choice = decision.group(2).equals("accept") ? "ACCEPT" : "DECLINE";
            if (!offers.containsKey(orderId)) throw new ApiException(404, "ORDER_NOT_AVAILABLE", "Заявка не найдена в списке мастера.");
            if (declinedBy.getOrDefault(orderId, Set.of()).contains(masterId)) throw new ApiException(409, "MASTER_ALREADY_DECLINED", "Этот мастер уже отказался от заявки.");
            Map<String, Object> result = call(PORTS.get("orders"), "/internal/v1/orders/" + orderId + "/master-decision", "POST",
                    Map.of("masterId", masterId, "decision", choice), "master-decision-" + orderId + "-" + masterId);
            if (choice.equals("DECLINE")) {
                declinedBy.computeIfAbsent(orderId, ignored -> ConcurrentHashMap.newKeySet()).add(masterId);
                broker.publish("master.declined", Map.of("orderId", orderId, "masterId", masterId));
                respond(x, 200, result); return;
            }
            broker.publish("master.accepted", Map.of("orderId", orderId, "masterId", masterId));
            respond(x, 200, result); return;
        }
        respond(x, 404, problem(404, "NOT_FOUND", "Маршрут мастеров не найден."));
    }
}
