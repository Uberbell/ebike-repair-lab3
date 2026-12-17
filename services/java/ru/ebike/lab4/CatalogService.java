package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

import static ru.ebike.lab4.Http.*;
import static ru.ebike.lab4.MicroserviceRuntime.*;

public final class CatalogService {
    private static final Pattern QUOTE = Pattern.compile("/internal/v1/services/([^/]+)/quote");
    private record Entry(String id, String name, String description, long amount) {
        Map<String, Object> publicData() {
            return Map.of("id", id, "name", name, "description", description, "durationMinutes", 60);
        }
    }

    private final List<Entry> services = List.of(
            new Entry(SERVICE_ID, "Диагностика электропривода", "Проверка двигателя, контроллера и датчиков.", 350_000),
            new Entry(BRAKES, "Регулировка тормозов", "Регулировка тормозной системы велосипеда.", 150_000));

    void handle(HttpExchange x, String path) throws IOException {
        if (!x.getRequestMethod().equals("GET")) throw route();
        var query = query(x);
        if (path.equals("/api/v1/services")) {
            Auth.require(x, "client");
            String zone = zone(query.getOrDefault("zoneId", ZONE));
            var items = ZONE.equals(zone) ? services.stream().map(Entry::publicData).toList() : List.of();
            send(x, 200, page(items, query));
            return;
        }
        var quote = QUOTE.matcher(path);
        if (quote.matches()) {
            String id = uuid(quote.group(1), "serviceId");
            if (!ZONE.equals(zone(query.get("zoneId")))) throw unknownService();
            Entry entry = services.stream().filter(service -> service.id().equals(id)).findFirst().orElseThrow(CatalogService::unknownService);
            send(x, 200, Map.of("serviceId", id, "zoneId", ZONE, "priceVersion", 7,
                    "amountMinor", entry.amount(), "currency", "RUB"));
            return;
        }
        throw route();
    }

    private static Http.Error unknownService() { return missing("SERVICE_NOT_FOUND", "Услуга в этой зоне не найдена."); }
}
