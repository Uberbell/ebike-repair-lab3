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

public final class ScheduleService {
        private final Map<String, Map<String, Object>> slots = new ConcurrentHashMap<>();
        private final Map<String, Map<String, Object>> holds = new ConcurrentHashMap<>();
        ScheduleService() {
            slots.put(SLOT_HAPPY, slot(SLOT_HAPPY, "2030-04-15T09:00:00Z"));
            slots.put(SLOT_SAGA, slot(SLOT_SAGA, "2030-04-15T11:00:00Z"));
            slots.put("1b594f0e-44ef-44c9-8762-251f7cbec113", slot("1b594f0e-44ef-44c9-8762-251f7cbec113", "2030-04-16T09:00:00Z"));
        }
        private Map<String, Object> slot(String id, String starts) { return new ConcurrentHashMap<>(Map.of("id", id, "startsAt", starts, "endsAt", Instant.parse(starts).plus(1, ChronoUnit.HOURS).toString(), "zoneId", ZONE, "status", "AVAILABLE")); }
        void handle(HttpExchange x, String path) throws Exception {
            if (x.getRequestMethod().equals("GET") && path.equals("/api/v1/slots")) {
                Map<String, String> q = query(x); List<Map<String, Object>> rows = slots.values().stream().filter(s -> "AVAILABLE".equals(s.get("status"))).filter(s -> q.getOrDefault("zoneId", ZONE).equals(s.get("zoneId"))).filter(s -> q.get("date") == null || String.valueOf(s.get("startsAt")).startsWith(q.get("date"))).sorted(Comparator.comparing(s -> String.valueOf(s.get("startsAt")))).toList();
                respond(x, 200, Map.of("items", rows, "page", Integer.parseInt(q.getOrDefault("page", "1")), "size", Integer.parseInt(q.getOrDefault("size", "20")), "hasNext", false)); return;
            }
            if (x.getRequestMethod().equals("POST") && path.equals("/internal/v1/holds")) {
                Map<String, Object> b = read(x); String orderId = value(b, "orderId"), slotId = value(b, "slotId"), holdId = value(b, "holdId");
                if (orderId == null || slotId == null || holdId == null || x.getRequestHeaders().getFirst("Idempotency-Key") == null) throw new ApiException(400, "INVALID_REQUEST", "Нужны holdId, orderId, slotId и Idempotency-Key.");
                Map<String, Object> existing = holds.values().stream().filter(h -> orderId.equals(h.get("orderId"))).findFirst().orElse(null);
                if (existing != null) { respond(x, 200, existing); return; }
                Map<String, Object> slot = slots.get(slotId);
                if (slot == null || !"AVAILABLE".equals(slot.get("status")) || !value(b, "zoneId").equals(slot.get("zoneId"))) throw new ApiException(409, "SLOT_UNAVAILABLE", "Выбранное окно занято или отсутствует.");
                String expiresAt = value(b, "expiresAt");
                Map<String, Object> hold = new ConcurrentHashMap<>(Map.of("holdId", holdId, "orderId", orderId, "slotId", slotId, "zoneId", ZONE, "expiresAt", expiresAt, "status", "ACTIVE"));
                holds.put(holdId, hold); slot.put("status", "HELD"); slot.put("holdId", holdId); slot.put("orderId", orderId); slot.put("deadline", expiresAt);
                respond(x, 201, hold); return;
            }
            Matcher byOrder = Pattern.compile("/internal/v1/demo/holds/by-order/([^/]+)").matcher(path);
            if (x.getRequestMethod().equals("GET") && byOrder.matches()) {
                Map<String, Object> h = holds.values().stream().filter(v -> byOrder.group(1).equals(v.get("orderId"))).findFirst().orElse(null);
                if (h == null) throw new ApiException(404, "HOLD_NOT_FOUND", "Удержание не найдено."); respond(x, 200, h); return;
            }
            Matcher expire = Pattern.compile("/internal/v1/demo/holds/([^/]+)/expire").matcher(path);
            if (x.getRequestMethod().equals("POST") && expire.matches()) {
                Map<String, Object> h = holds.get(expire.group(1)); if (h == null) throw new ApiException(404, "HOLD_NOT_FOUND", "Удержание не найдено.");
                h.put("status", "EXPIRED"); Map<String, Object> slot = slots.get(h.get("slotId")); slot.put("status", "AVAILABLE"); slot.remove("holdId"); slot.remove("orderId"); respond(x, 200, Map.of("holdId", h.get("holdId"), "status", "EXPIRED")); return;
            }
            Matcher holdPath = Pattern.compile("/internal/v1/holds/([^/]+)(?:/(confirm|release))?").matcher(path);
            if (holdPath.matches()) {
                Map<String, Object> h = holds.get(holdPath.group(1)); if (h == null) throw new ApiException(404, "HOLD_NOT_FOUND", "Удержание не найдено.");
                String operation = holdPath.group(2);
                if ("confirm".equals(operation)) {
                    if (!"ACTIVE".equals(h.get("status")) || Instant.parse(String.valueOf(h.get("expiresAt"))).isBefore(Instant.now())) throw new ApiException(409, "HOLD_EXPIRED", "Удержание истекло или снято.");
                    h.put("status", "CONFIRMED"); slots.get(h.get("slotId")).put("status", "BOOKED"); respond(x, 200, h); return;
                }
                if ("release".equals(operation)) { h.put("status", "RELEASED"); slots.get(h.get("slotId")).put("status", "AVAILABLE"); respond(x, 200, h); return; }
                respond(x, 200, h); return;
            }
            respond(x, 404, problem(404, "NOT_FOUND", "Маршрут расписания не найден."));
        }
}


