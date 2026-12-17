package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

import static ru.ebike.lab4.Http.*;

public final class MicroserviceRuntime implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(MicroserviceRuntime.class.getName());
    static final Map<String, Integer> PORTS = Map.of("gateway", 3000, "catalog", 3101, "schedule", 3102,
            "orders", 3103, "payment", 3104, "notification", 3105, "masters", 3106, "broker", 3107);
    static final String ZONE = "msk-center";
    static final String SERVICE_ID = "1b594f0e-44ef-44c9-8762-251f7cbec101";
    static final String BRAKES = "1b594f0e-44ef-44c9-8762-251f7cbec110";
    static final String SLOT_HAPPY = "1b594f0e-44ef-44c9-8762-251f7cbec102";
    static final String SLOT_SAGA = "1b594f0e-44ef-44c9-8762-251f7cbec112";
    static final String SLOT_DECLINED = "1b594f0e-44ef-44c9-8762-251f7cbec113";
    private final Map<HttpServer, ExecutorService> servers = new LinkedHashMap<>();
    private MockBroker broker;

    public static void main(String[] args) throws IOException {
        var runtime = new MicroserviceRuntime();
        Runtime.getRuntime().addShutdownHook(new Thread(runtime::close));
        if (args.length == 0) runtime.start();
        else if (args.length == 1) runtime.start(args[0]);
        else throw new IllegalArgumentException("Expected zero arguments or a component name: " + PORTS.keySet());
    }

    void start() throws IOException {
        for (String service : List.of("broker", "catalog", "schedule", "orders", "payment", "notification", "masters", "gateway")) {
            start(service);
        }
    }

    private void start(String name) throws IOException {
        Endpoint endpoint = switch (name) {
            case "gateway" -> this::gateway;
            case "catalog" -> new CatalogService()::handle;
            case "schedule" -> new ScheduleService()::handle;
            case "orders" -> new OrdersService()::handle;
            case "payment" -> new PaymentService()::handle;
            case "notification" -> new NotificationService()::handle;
            case "masters" -> new MasterService()::handle;
            case "broker" -> {
                broker = new MockBroker();
                yield broker::handle;
            }
            default -> throw new IllegalArgumentException("Unknown service: " + name);
        };
        int port = PORTS.get(name);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            long started = System.nanoTime();
            try {
                if (path.startsWith("/internal/") && !name.equals("gateway")) Auth.require(exchange, "service");
                endpoint.handle(exchange, path);
            } catch (Http.Error e) {
                problem(exchange, e);
            } catch (Exception e) {
                LOG.log(Level.SEVERE, name + " failed to handle " + path, e);
                problem(exchange, new Http.Error(500, "INTERNAL_ERROR", "Внутренняя ошибка сервиса."));
            } finally {
                LOG.info(() -> name + " " + exchange.getRequestMethod() + " " + path + " "
                        + exchange.getResponseCode() + " (" + Duration.ofNanos(System.nanoTime() - started).toMillis() + " ms)");
                exchange.close();
            }
        });
        servers.put(server, executor);
        server.start();
        LOG.info(() -> name + " listens on http://127.0.0.1:" + port);
    }

    private void gateway(HttpExchange x, String path) throws Exception {
        String method = x.getRequestMethod();
        if (method.equals("GET") && path.equals("/health")) {
            send(x, 200, Map.of("status", "UP"));
            return;
        }
        if (method.equals("POST") && path.equals("/demo/v1/token")) {
            Map<String, Object> input = read(x);
            String role = text(input, "role", 1, 16);
            if (!Set.of("client", "master", "operator").contains(role)) throw bad("role");
            String subject = text(input, "subject", 1, 64);
            send(x, 200, Map.of("access_token", Auth.issue(role, subject), "token_type", "Bearer"));
            return;
        }
        if (method.equals("POST") && path.matches("/demo/v1/payments/[^/]+/result")) {
            Auth.require(x, "operator");
            MockPaymentProvider.sendResult(x, path.split("/")[4]);
            return;
        }
        if (method.equals("POST") && path.matches("/demo/v1/holds/[^/]+/expire")) {
            Auth.require(x, "operator");
            String orderId = uuid(path.split("/")[4], "orderId");
            send(x, 200, call("schedule", "/internal/v1/demo/holds/" + orderId + "/expire", "POST", null, null));
            return;
        }

        String target;
        if (path.equals("/api/v1/services")) target = "catalog";
        else if (path.equals("/api/v1/slots")) target = "schedule";
        else if (path.matches("/api/v1/orders/[^/]+/payment") || path.equals("/webhooks/v1/payments")) target = "payment";
        else if (path.startsWith("/api/v1/master/orders")) target = "masters";
        else if (path.equals("/api/v1/orders") || path.matches("/api/v1/orders/[^/]+")) target = "orders";
        else if (path.equals("/api/v1/notifications")) target = "notification";
        else throw route();

        Map<String, String> headers = new HashMap<>();
        for (String name : List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Provider-Timestamp", "X-Provider-Signature")) {
            String value = x.getRequestHeaders().getFirst(name);
            if (value != null) headers.put(name, value);
        }
        var response = request(PORTS.get(target), x.getRequestURI().toASCIIString(), method,
                x.getRequestBody().readAllBytes(), headers);
        for (String name : List.of("Content-Type", "Location")) {
            response.headers().firstValue(name).ifPresent(value -> x.getResponseHeaders().set(name, value));
        }
        x.sendResponseHeaders(response.statusCode(), response.body().length);
        x.getResponseBody().write(response.body());
    }

    @Override public void close() {
        if (broker != null) broker.close();
        servers.forEach((server, executor) -> {
            server.stop(0);
            executor.shutdownNow();
        });
        servers.clear();
    }

    @FunctionalInterface
    private interface Endpoint { void handle(HttpExchange exchange, String path) throws Exception; }
}
