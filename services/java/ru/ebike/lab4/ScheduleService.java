package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

import static ru.ebike.lab4.Http.*;
import static ru.ebike.lab4.MicroserviceRuntime.*;

public final class ScheduleService {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final Pattern HOLD = Pattern.compile("/internal/v1/holds/([^/]+)(?:/(confirm|release))?");
    private static final Pattern SLOT = Pattern.compile("/internal/v1/slots/([^/]+)");
    private static final Pattern EXPIRE = Pattern.compile("/internal/v1/demo/holds/([^/]+)/expire");

    private record Slot(String id, ZonedDateTime startsAt) {
        Map<String, Object> publicData() {
            return Map.of("id", id, "zoneId", ZONE, "startsAt", startsAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    "endsAt", startsAt.plusHours(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        }
    }

    private static final class Hold {
        final String id;
        final String orderId;
        final Slot slot;
        final Instant expiresAt;
        String status = "ACTIVE";

        Hold(String id, String orderId, Slot slot, Instant expiresAt) {
            this.id = id;
            this.orderId = orderId;
            this.slot = slot;
            this.expiresAt = expiresAt;
        }

        void expireIfDue(Instant now) {
            if (status.equals("ACTIVE") && !expiresAt.isAfter(now)) status = "EXPIRED";
        }

        Map<String, Object> publicData() {
            return Map.of("holdId", id, "orderId", orderId, "slotId", slot.id(), "zoneId", ZONE,
                    "expiresAt", expiresAt.toString(), "status", status);
        }
    }

    private final List<Slot> slots = List.of(
            new Slot(SLOT_HAPPY, ZonedDateTime.of(2030, 4, 15, 12, 0, 0, 0, MOSCOW)),
            new Slot(SLOT_SAGA, ZonedDateTime.of(2030, 4, 15, 14, 0, 0, 0, MOSCOW)),
            new Slot(SLOT_DECLINED, ZonedDateTime.of(2030, 4, 16, 12, 0, 0, 0, MOSCOW)));
    private final Map<String, Hold> holds = new HashMap<>();
    private final Idempotency idempotency = new Idempotency();
    private final Clock clock;

    ScheduleService() { this(Clock.systemUTC()); }
    ScheduleService(Clock clock) { this.clock = clock; }

    synchronized void handle(HttpExchange x, String path) throws IOException {
        String method = x.getRequestMethod();
        holds.values().forEach(hold -> hold.expireIfDue(clock.instant()));
        if (method.equals("GET") && path.equals("/api/v1/slots")) {
            Auth.require(x, "client");
            var query = query(x);
            String zone = zone(query.get("zoneId"));
            LocalDate day;
            try { day = LocalDate.parse(query.getOrDefault("date", "")); }
            catch (DateTimeParseException e) { throw bad("date"); }
            var items = slots.stream().filter(slot -> ZONE.equals(zone) && slot.startsAt().toLocalDate().equals(day))
                    .filter(slot -> !occupied(slot)).map(Slot::publicData).toList();
            send(x, 200, page(items, query));
            return;
        }
        var slotPath = SLOT.matcher(path);
        if (method.equals("GET") && slotPath.matches()) {
            send(x, 200, slot(uuid(slotPath.group(1), "slotId")).publicData());
            return;
        }
        if (method.equals("POST") && path.equals("/internal/v1/holds")) {
            var body = read(x);
            var result = idempotency.execute("create", key(x), body, () -> new Reply(201, create(body)));
            send(x, result.status(), result.body());
            return;
        }
        var holdPath = HOLD.matcher(path);
        if (holdPath.matches()) {
            String holdId = uuid(holdPath.group(1), "holdId");
            String action = holdPath.group(2);
            if (action == null && method.equals("GET")) {
                send(x, 200, hold(holdId).publicData());
                return;
            }
            if (action != null && method.equals("POST")) {
                var response = idempotency.execute(action, key(x), holdId,
                        () -> new Reply(200, update(hold(holdId), action)));
                send(x, response.status(), response.body());
                return;
            }
        }
        var expire = EXPIRE.matcher(path);
        if (method.equals("POST") && expire.matches()) {
            String orderId = uuid(expire.group(1), "orderId");
            Hold hold = holds.values().stream().filter(entry -> entry.orderId.equals(orderId)
                            && Set.of("ACTIVE", "EXPIRED").contains(entry.status)).findFirst()
                    .orElseThrow(() -> missing("HOLD_NOT_FOUND", "Временное удержание не найдено."));
            hold.status = "EXPIRED";
            send(x, 200, hold.publicData());
            return;
        }
        throw route();
    }

    private Map<String, Object> create(Map<String, Object> body) {
        fields(body, "holdId", "orderId", "slotId", "zoneId", "expiresAt");
        String holdId = uuid(body.get("holdId"), "holdId");
        String orderId = uuid(body.get("orderId"), "orderId");
        Slot slot = slot(uuid(body.get("slotId"), "slotId"));
        if (!ZONE.equals(zone(String.valueOf(body.get("zoneId"))))) throw missing("SLOT_NOT_FOUND", "Слот в зоне не найден.");
        Instant deadline = instant(body.get("expiresAt"), "expiresAt");
        if (!deadline.isAfter(clock.instant())) throw conflict("HOLD_EXPIRED", "Дедлайн удержания уже истёк.");
        if (occupied(slot) || holds.containsKey(holdId)) throw conflict("SLOT_UNAVAILABLE", "Это окно уже занято.");
        Hold hold = new Hold(holdId, orderId, slot, deadline);
        holds.put(holdId, hold);
        return hold.publicData();
    }

    private Map<String, Object> update(Hold hold, String action) {
        hold.expireIfDue(clock.instant());
        if (action.equals("confirm")) {
            if (hold.status.equals("CONFIRMED")) return hold.publicData();
            if (!hold.status.equals("ACTIVE")) throw conflict("HOLD_EXPIRED", "Удержание больше не действует.");
            hold.status = "CONFIRMED";
        } else {
            if (hold.status.equals("CONFIRMED")) throw conflict("HOLD_ALREADY_CONFIRMED", "Визит уже подтверждён.");
            if (hold.status.equals("ACTIVE")) hold.status = "RELEASED";
        }
        return hold.publicData();
    }

    private boolean occupied(Slot slot) {
        return holds.values().stream().anyMatch(hold -> hold.slot.equals(slot)
                && Set.of("ACTIVE", "CONFIRMED").contains(hold.status));
    }

    private Slot slot(String id) {
        return slots.stream().filter(slot -> slot.id().equals(id)).findFirst()
                .orElseThrow(() -> missing("SLOT_NOT_FOUND", "Временное окно не найдено."));
    }

    private Hold hold(String id) {
        Hold hold = holds.get(id);
        if (hold == null) throw missing("HOLD_NOT_FOUND", "Удержание не найдено.");
        return hold;
    }
}
