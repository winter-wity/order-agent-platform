package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.cache.StatsCacheService;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class CacheInvalidationTest {
    @Test
    void committedWriteDetachesOldLoadAndPreventsStaleRefill() throws Exception {
        var cache = new StatsCacheService(20);
        String key = "stats:m:1001:count:nov";
        String other = "stats:m:1002:count:nov";
        cache.getOrLoad(other, () -> 12, false);
        var captured = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            var old = workers.submit(() -> cache.getOrLoad(key, () -> {
                captured.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("reader timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return 3;
            }, false));
            assertTrue(captured.await(3, TimeUnit.SECONDS));
            cache.evictByMerchant(1001L);
            var fresh = workers.submit(() -> cache.getOrLoad(key, () -> 4, false));
            assertEquals(4, fresh.get(3, TimeUnit.SECONDS).value());
            release.countDown();
            assertEquals(3, old.get(3, TimeUnit.SECONDS).value());
            assertEquals(4, cache.getOrLoad(key, () -> -1, false).value());
            assertEquals(12, cache.getOrLoad(other, () -> -1, false).value());
            assertEquals(0, cache.getInFlightCount());
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }
}
