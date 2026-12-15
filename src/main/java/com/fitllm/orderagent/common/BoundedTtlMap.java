package com.fitllm.orderagent.common;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 通用线程安全有界 LRU + TTL 淘汰容器。
 *
 * 统一沉淀项目中所有 JVM 进程内状态容器的内存治理原则：
 * 1. 【严格有界容量】基于 accessOrder=true 的 LinkedHashMap + removeEldestEntry，防止任意无界增长导致 OOM；
 * 2. 【惰性 + 主动 TTL 淘汰】读取命中过期项立即移除；写入触及容量上限前先扫描清理已过期项，尽量保留活跃热键；
 * 3. 【可观测淘汰计数】提供 evictionCount / size / maxEntries 便于监控与自动化测试验收。
 *
 * 注：本容器仅作用于单 JVM 进程内；多副本集群部署时应切换为 Redis（TTL + maxmemory-policy）统一存储。
 */
public class BoundedTtlMap<K, V> {

    private record Entry<V>(V value, long expireAtMs) {
        boolean isExpired(long nowMs) {
            return expireAtMs != Long.MAX_VALUE && nowMs >= expireAtMs;
        }
    }

    private final int maxEntries;
    private final Object lock = new Object();
    private final LinkedHashMap<K, Entry<V>> store;
    private final AtomicLong evictionCount = new AtomicLong(0);

    public BoundedTtlMap(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        int initialCapacity = Math.min(this.maxEntries, 256);
        this.store = new LinkedHashMap<>(initialCapacity, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, Entry<V>> eldest) {
                boolean evict = size() > BoundedTtlMap.this.maxEntries;
                if (evict) {
                    evictionCount.incrementAndGet();
                }
                return evict;
            }
        };
    }

    /** 读取未过期的缓存项；若已过期则立即移除并返回 null */
    public V get(K key) {
        Objects.requireNonNull(key, "key must not be null");
        long now = System.currentTimeMillis();
        synchronized (lock) {
            Entry<V> entry = store.get(key);
            if (entry == null) {
                return null;
            }
            if (entry.isExpired(now)) {
                store.remove(key);
                return null;
            }
            return entry.value();
        }
    }

    /**
     * 写入条目并指定 TTL（毫秒）。
     * ttlMs <= 0 表示永不过期（仍受 maxEntries LRU 容量约束）。
     */
    public void put(K key, V value, long ttlMs) {
        Objects.requireNonNull(key, "key must not be null");
        long now = System.currentTimeMillis();
        long expireAt = toExpireAt(now, ttlMs);
        synchronized (lock) {
            if (store.size() >= maxEntries && !store.containsKey(key)) {
                purgeExpiredLocked(now);
            }
            store.put(key, new Entry<>(value, expireAt));
        }
    }

    /** 原子获取或创建条目（适用于轻量对象初始化，不要在 factory 内执行阻塞 IO） */
    public V computeIfAbsent(K key, long ttlMs, Supplier<V> factory) {
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(factory, "factory must not be null");
        long now = System.currentTimeMillis();
        synchronized (lock) {
            Entry<V> existing = store.get(key);
            if (existing != null && !existing.isExpired(now)) {
                return existing.value();
            }
            if (existing != null) {
                store.remove(key);
            }
            if (store.size() >= maxEntries) {
                purgeExpiredLocked(now);
            }
            V created = factory.get();
            store.put(key, new Entry<>(created, toExpireAt(now, ttlMs)));
            return created;
        }
    }

    public V remove(K key) {
        synchronized (lock) {
            Entry<V> removed = store.remove(key);
            return removed == null ? null : removed.value();
        }
    }

    public int removeIfKey(Predicate<K> keyPredicate) {
        Objects.requireNonNull(keyPredicate, "keyPredicate must not be null");
        int removed = 0;
        synchronized (lock) {
            Iterator<K> it = store.keySet().iterator();
            while (it.hasNext()) {
                if (keyPredicate.test(it.next())) {
                    it.remove();
                    removed++;
                }
            }
        }
        return removed;
    }

    /** 主动清理全部已过期条目 */
    public int purgeExpired() {
        synchronized (lock) {
            return purgeExpiredLocked(System.currentTimeMillis());
        }
    }

    public void clear() {
        synchronized (lock) {
            store.clear();
        }
    }

    public int size() {
        synchronized (lock) {
            return store.size();
        }
    }

    public int getMaxEntries() {
        return maxEntries;
    }

    public long getEvictionCount() {
        return evictionCount.get();
    }

    private int purgeExpiredLocked(long nowMs) {
        int removed = 0;
        Iterator<Map.Entry<K, Entry<V>>> it = store.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().isExpired(nowMs)) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    private long toExpireAt(long nowMs, long ttlMs) {
        if (ttlMs <= 0L) {
            return Long.MAX_VALUE;
        }
        long sum = nowMs + ttlMs;
        return sum < nowMs ? Long.MAX_VALUE : sum;
    }
}
