package ru.ebike.lab4;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

public class RequestFingerprintTest {
    @Test
    void ignoresJsonObjectPropertyOrder() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("serviceId", "service-1");
        first.put("zoneId", "center");
        Map<String, Object> reordered = new LinkedHashMap<>();
        reordered.put("zoneId", "center");
        reordered.put("serviceId", "service-1");

        assertEquals(RequestFingerprint.hash(first), RequestFingerprint.hash(reordered));
    }

    @Test
    void distinguishesDifferentRequestBodies() {
        assertNotEquals(RequestFingerprint.hash(Map.of("address", "First")),
                RequestFingerprint.hash(Map.of("address", "Second")));
    }
}
