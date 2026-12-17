package ru.ebike.lab4;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

final class Idempotency {
    private record Entry(String fingerprint, Http.Reply reply) {}
    private final Map<String, Entry> entries = new HashMap<>();

    synchronized Http.Reply execute(String scope, String key, Object input, Supplier<Http.Reply> action) {
        String index = scope + "/" + key;
        String fingerprint = RequestFingerprint.hash(input);
        Entry saved = entries.get(index);
        if (saved != null) {
            if (!saved.fingerprint().equals(fingerprint)) {
                throw Http.conflict("IDEMPOTENCY_CONFLICT", "Этот ключ уже использован с другими данными.");
            }
            return saved.reply();
        }
        Http.Reply result = action.get();
        Http.Reply snapshot = new Http.Reply(result.status(), Map.copyOf(result.body()));
        entries.put(index, new Entry(fingerprint, snapshot));
        return snapshot;
    }
}
