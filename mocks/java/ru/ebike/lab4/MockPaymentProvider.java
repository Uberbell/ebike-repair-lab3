package ru.ebike.lab4;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static ru.ebike.lab4.Http.*;

final class MockPaymentProvider {
    private static final byte[] SECRET = "lab4-only-provider-key".getBytes(StandardCharsets.UTF_8);

    static String checkout(String paymentId) { return "https://mock-payment.local/checkout/" + paymentId; }

    static Instant refund() { return Instant.now(); }

    static void sendResult(HttpExchange x, String rawPaymentId) throws IOException {
        String paymentId = uuid(rawPaymentId, "paymentId");
        var input = read(x);
        fields(input, "status", "providerEventId");
        String status = text(input, "status", 1, 16);
        if (!Set.of("CAPTURED", "DECLINED", "EXPIRED").contains(status)) throw bad("status");
        String eventId = text(input, "providerEventId", 1, 128);
        var payment = call("payment", "/internal/v1/payments/" + paymentId, "GET", null, null);
        String time = Instant.now().toString();
        byte[] body = bytes(Map.of("providerEventId", eventId, "providerPaymentId", "mock-" + paymentId,
                "merchantReference", paymentId, "status", status, "occurredAt", time,
                "amountMinor", payment.get("amountMinor"), "currency", payment.get("currency")));
        var response = request(MicroserviceRuntime.PORTS.get("gateway"), "/webhooks/v1/payments", "POST", body,
                Map.of("Content-Type", "application/json", "X-Provider-Timestamp", time,
                        "X-Provider-Signature", HexFormat.of().formatHex(signature(time, body))));
        send(x, response.statusCode(), expect(response));
    }

    static void verify(HttpExchange x, byte[] raw) {
        String time = x.getRequestHeaders().getFirst("X-Provider-Timestamp");
        if (time == null) throw bad("X-Provider-Timestamp");
        Instant timestamp = instant(time, "X-Provider-Timestamp");
        String provided = x.getRequestHeaders().getFirst("X-Provider-Signature");
        if (provided == null || !provided.matches("[a-fA-F0-9]{64}") ||
                Duration.between(timestamp, Instant.now()).abs().compareTo(Duration.ofSeconds(300)) > 0 ||
                !MessageDigest.isEqual(HexFormat.of().parseHex(provided), signature(time, raw))) {
            throw new Http.Error(401, "INVALID_WEBHOOK_SIGNATURE", "Подпись или время webhook не прошли проверку.");
        }
    }

    private static byte[] signature(String time, byte[] raw) {
        byte[] prefix = (time + ".").getBytes(StandardCharsets.UTF_8);
        byte[] data = Arrays.copyOf(prefix, prefix.length + raw.length);
        System.arraycopy(raw, 0, data, prefix.length, raw.length);
        return Auth.mac(SECRET, data);
    }
}
