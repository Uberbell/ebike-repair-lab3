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

public final class CatalogService {
        private final List<Map<String, Object>> services = List.of(
                Map.of("id", SERVICE_ID, "name", "Диагностика электропривода", "description", "Диагностика двигателя, контроллера и датчиков.", "durationMinutes", 60),
                Map.of("id", "1b594f0e-44ef-44c9-8762-251f7cbec110", "name", "Регулировка тормозов", "description", "Регулировка тормозной системы велосипеда.", "durationMinutes", 60));
        void handle(HttpExchange x, String path) throws Exception {
            if (x.getRequestMethod().equals("GET") && path.equals("/api/v1/services")) {
                Map<String, String> q = query(x); respond(x, 200, Map.of("items", services, "page", Integer.parseInt(q.getOrDefault("page", "1")), "size", Integer.parseInt(q.getOrDefault("size", "20")), "hasNext", false)); return;
            }
            Matcher m = Pattern.compile("/internal/v1/services/([^/]+)/quote").matcher(path);
            if (x.getRequestMethod().equals("GET") && m.matches()) {
                Map<String, String> q = query(x);
                if (!SERVICE_ID.equals(m.group(1)) || !ZONE.equals(q.get("zoneId"))) throw new ApiException(404, "SERVICE_NOT_FOUND", "Услуга или зона не найдена.");
                respond(x, 200, Map.of("serviceId", SERVICE_ID, "zoneId", ZONE, "priceVersion", 7, "amountMinor", 350000, "currency", "RUB")); return;
            }
            respond(x, 404, problem(404, "NOT_FOUND", "Маршрут каталога не найден."));
        }
}


