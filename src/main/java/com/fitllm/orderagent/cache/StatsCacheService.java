package com.fitllm.orderagent.cache;

import com.fitllm.orderagent.common.BoundedTtlMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 商户隔离有界 LRU 统计缓存 + Per-Key CompletableFuture SingleFlight（V7 并发升级版）。
 *
 * 相比 V4 分段锁（synchronized 内做 DB IO）的核心升级：
 * 1. 【真正无锁 IO 的 SingleFlight】使用 ConcurrentHashMap<String, CompletableFuture<Object>> 追踪在途回源，
 *    只有同一 Key 的并发请求合并等待同一个 Future；不同 Key 的慢查询完全并发执行，互不阻塞；
 * 2. 【统一有界 LRU + TTL】底层直接复用通用 BoundedTtlMap，彻底消除重复 LRU 逻辑与无界内存风险；
 * 3. 【异常透传与泄漏防护】Leader 异常通过 completeExceptionally 通知 Follower，finally 严格移除 inFlight 条目，
 *    防止失败请求永久挂死后续查询。
 */
@Service
public class StatsCacheService {

    public static final String SINGLE_FLIGHT_MODE = "PER_KEY_COMPLETABLE_FUTURE";
    private static final long DEFAULT_TTL_MS = 120_000L;
    private static final long EMPTY_TTL_MS = 30_000L;

    public record CacheFetchResult<T>(T value, boolean cacheHit) {}

    private final BoundedTtlMap<String, Object> cacheStore;
    private final ConcurrentHashMap<String, CompletableFuture<Object>> inFlight = new ConcurrentHashMap<>();
    // 只协调缓存发布与失效。数据库查询和等待 Future 都在锁外。
    private final Object publicationLock = new Object();
    private RedisStatsStore redis;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void enableRedis(RedisStatsStore store) { this.redis = store; }

    private final AtomicLong hitCount = new AtomicLong(0);
    private final AtomicLong missCount = new AtomicLong(0);
    private final AtomicLong dbLoadCount = new AtomicLong(0);
    private final AtomicLong coalescedCount = new AtomicLong(0);

    public StatsCacheService(@Value("${cache.stats.max-entries:1000}") int maxEntries) {
        this.cacheStore = new BoundedTtlMap<>(Math.max(16, maxEntries));
    }

    @SuppressWarnings("unchecked")
    public <T> CacheFetchResult<T> getOrLoad(String key, Supplier<T> dbLoader, boolean isEmptyCheck) {
        if (redis != null) {
            key = redis.versioned(key);
            if (key == null) {
                missCount.incrementAndGet();
                dbLoadCount.incrementAndGet();
                return new CacheFetchResult<>(dbLoader.get(), false);
            }
        }
        T fastHit = getIfPresent(key);
        if (fastHit != null) {
            hitCount.incrementAndGet();
            return new CacheFetchResult<>(fastHit, true);
        }

        // Per-key CompletableFuture SingleFlight：不持有任何锁执行数据库 IO
        CompletableFuture<Object> myFuture = new CompletableFuture<>();
        CompletableFuture<Object> existing = inFlight.putIfAbsent(key, myFuture);
        if (existing != null) {
            // Follower：等待同 Key Leader 的回源结果（不阻塞其他 Key）
            T sharedValue = (T) awaitFuture(existing);
            hitCount.incrementAndGet();
            coalescedCount.incrementAndGet();
            return new CacheFetchResult<>(sharedValue, true);
        }

        // Leader：二次检查缓存，随后在无锁状态下执行 dbLoader
        try {
            T doubleCheckHit = getIfPresent(key);
            if (doubleCheckHit != null) {
                myFuture.complete(doubleCheckHit);
                hitCount.incrementAndGet();
                return new CacheFetchResult<>(doubleCheckHit, true);
            }

            missCount.incrementAndGet();
            dbLoadCount.incrementAndGet();
            T loaded = dbLoader.get();
            if (loaded != null) {
                long ttl = isEmptyCheck ? EMPTY_TTL_MS : DEFAULT_TTL_MS;
                if (redis != null) {
                    redis.put(key, loaded, ttl);
                } else synchronized (publicationLock) {
                    // 失效操作会摘除旧 Future。旧读者可以完成，但不能覆盖更新后的数据。
                    if (inFlight.get(key) == myFuture) {
                        cacheStore.put(key, loaded, ttl);
                    }
                }
            }
            myFuture.complete(loaded);
            return new CacheFetchResult<>(loaded, false);
        } catch (Throwable ex) {
            myFuture.completeExceptionally(ex);
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("SingleFlight 回源加载失败: " + key, ex);
        } finally {
            inFlight.remove(key, myFuture);
        }
    }

    private Object awaitFuture(CompletableFuture<Object> future) {
        try {
            return future.join();
        } catch (CompletionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("等待 SingleFlight 回源结果失败", cause != null ? cause : ex);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T getIfPresent(String key) {
        return (T) (redis == null ? cacheStore.get(key) : redis.get(key));
    }

    /** 主动清理全部已过期条目，释放内存 */
    public int purgeExpired() {
        return cacheStore.purgeExpired();
    }

    public void recordOrderChange(long merchantId) {
        if (redis != null) redis.recordChange(merchantId);
    }

    public void evictByMerchant(long merchantId) {
        if (redis != null) redis.invalidate(merchantId);
        String prefix = "stats:m:" + merchantId + ":";
        synchronized (publicationLock) {
            cacheStore.removeIfKey(k -> k.startsWith(prefix));
            inFlight.keySet().removeIf(k -> k.startsWith(prefix));
        }
    }

    public void clearAll() {
        if (redis != null) redis.invalidate(null);
        synchronized (publicationLock) {
            cacheStore.clear();
            inFlight.clear();
        }
    }

    public int currentSize() {
        return cacheStore.size();
    }

    public int getMaxEntries() {
        return cacheStore.getMaxEntries();
    }

    public int getInFlightCount() {
        return inFlight.size();
    }

    public Map<String, Object> getMetricsSnapshot() {
        long hits = hitCount.get();
        long misses = missCount.get();
        long total = hits + misses;
        double rate = total == 0 ? 0.0 : Math.round((hits * 1000.0) / total) / 10.0;
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("backend", redis == null ? "LOCAL" : "REDIS");
        map.put("redisErrors", redis == null ? 0L : redis.failures());
        map.put("invalidationPending", redis != null && redis.invalidationPending());
        map.put("cachedKeys", currentSize());
        map.put("maxEntries", getMaxEntries());
        map.put("singleFlightMode", SINGLE_FLIGHT_MODE);
        map.put("inFlightKeys", inFlight.size());
        map.put("coalescedRequests", coalescedCount.get());
        map.put("evictionCount", cacheStore.getEvictionCount());
        map.put("hitCount", hits);
        map.put("missCount", misses);
        map.put("dbLoadCount", dbLoadCount.get());
        map.put("hitRatePercent", rate);
        return map;
    }
}
