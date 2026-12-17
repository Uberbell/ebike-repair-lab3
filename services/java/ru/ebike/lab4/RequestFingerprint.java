package ru.ebike.lab4;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Stable SHA-256 fingerprint for idempotent request bodies. */
final class RequestFingerprint {
    private static final ObjectMapper JSON = new ObjectMapper();

    private RequestFingerprint() {}

    static String hash(Object body) {
        try {
            byte[] canonicalJson = JSON.writeValueAsBytes(canonical(body));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalJson));
        } catch (Exception e) {
            throw new IllegalStateException("Could not fingerprint request", e);
        }
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, nested) -> sorted.put(String.valueOf(key), canonical(nested)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(RequestFingerprint::canonical).toList();
        return value;
    }
}
