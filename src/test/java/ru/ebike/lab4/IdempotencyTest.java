package ru.ebike.lab4;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class IdempotencyTest {
    @Test void sameKeyReturnsOriginalSnapshotWithoutRepeatingAction() {
        var store = new Idempotency();
        var requests = new AtomicInteger();
        var mutableOrder = new HashMap<String, Object>(Map.of("status", "WAITING_FOR_MASTER"));
        var first = store.execute("alice", "key", Map.of("slot", 1), () -> {
            requests.incrementAndGet();
            return new Http.Reply(202, mutableOrder);
        });
        mutableOrder.put("status", "CONFIRMED");
        var replay = store.execute("alice", "key", Map.of("slot", 1), () -> {
            fail("Replay must not create another order");
            return null;
        });
        assertEquals(first, replay);
        assertEquals("WAITING_FOR_MASTER", replay.body().get("status"));
        assertEquals(1, requests.get());
    }

    @Test void changedInputConflictsWithinOneClientButDifferentClientsCanReuseKeys() {
        var store = new Idempotency();
        var response = new Http.Reply(202, Map.of("id", "example"));
        store.execute("alice", "key", Map.of("slot", 1), () -> response);
        var conflict = assertThrows(Http.Error.class,
                () -> store.execute("alice", "key", Map.of("slot", 2), () -> response));
        assertEquals(409, conflict.status);
        assertEquals(response, store.execute("bob", "key", Map.of("slot", 2), () -> response));
    }
}
