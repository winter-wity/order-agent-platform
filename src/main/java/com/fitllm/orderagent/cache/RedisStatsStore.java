package com.fitllm.orderagent.cache;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitllm.orderagent.domain.vo.*;
import io.lettuce.core.*;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 租户代次隔离旧查询。失效后，旧请求即使写回也只会写到旧代次。 */
@Component
@ConditionalOnProperty(name="cache.stats.redis.enabled",havingValue="true")
class RedisStatsStore {
    private final String prefix;
    private final RedisClient client;
    private final ObjectMapper json;
    private volatile StatefulRedisConnection<String,String> connection;
    private final LongAdder failures = new LongAdder();
    private org.springframework.jdbc.core.JdbcTemplate primary;
    private volatile boolean recovering;

    @Autowired
    void attachDatabase(javax.sql.DataSource source) {
        primary = new org.springframework.jdbc.core.JdbcTemplate(source);
        recovering = true;
    }

    void recordChange(long merchantId) {
        if (primary == null) return;
        String ticket = UUID.randomUUID().toString();
        primary.update("""
            INSERT INTO stats_invalidation (merchant_id,ticket,pending) VALUES (?,?,1)
            ON DUPLICATE KEY UPDATE ticket=?, pending=1
            """, merchantId,ticket,ticket);
    }

    private record Change(long merchant,String ticket) {}

    void drainChanges() {
        if (primary == null) return;
        try {
            var changes = primary.query(
                    "SELECT merchant_id,ticket FROM stats_invalidation WHERE pending=1 ORDER BY merchant_id LIMIT 100",
                    (row,n) -> new Change(row.getLong(1),row.getString(2)));
            for (Change c : changes) {
                commands().set(prefix+"m:"+c.merchant(), UUID.randomUUID().toString());
                // 读取待办后发生的新提交必须由下一轮处理。
                primary.update("UPDATE stats_invalidation SET pending=0 WHERE merchant_id=? AND ticket=? AND pending=1",
                        c.merchant(), c.ticket());
            }
            recovering = changes.size() == 100;
        } catch (RuntimeException unavailable) {
            recovering = true;
            failures.increment();
        }
    }
    // 失效失败时合并为一次全局换代。用不同标记避免清掉并发到达的新失败。
    private final AtomicReference<Object> pending = new AtomicReference<>();
    private final java.util.concurrent.ScheduledExecutorService retry = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread worker = new Thread(r,"stats-invalidation-retry");
        worker.setDaemon(true);
        return worker;
    });

    @jakarta.annotation.PostConstruct
    void scheduleRetry() {
        retry.scheduleWithFixedDelay(() -> {
            retryInvalidation();
            drainChanges();
        }, 0, 2, TimeUnit.SECONDS);
    }

    void retryInvalidation() {
        Object ticket = pending.get();
        if (ticket == null) return;
        try {
            commands().set(prefix+"all", UUID.randomUUID().toString());
            pending.compareAndSet(ticket,null);
        } catch (RuntimeException unavailable) { failures.increment(); }
    }

    boolean invalidationPending() { return recovering || pending.get()!=null; }

    @Autowired
    RedisStatsStore(ObjectMapper json, @Value("${cache.stats.redis.uri:redis://localhost:6379}") String uri,
                    @Value("${cache.stats.redis.namespace:order-agent}") String namespace) {
        this(json, namespace, RedisClient.create(RedisURI.create(uri)));
        client.setDefaultTimeout(Duration.ofMillis(400));
        client.setOptions(ClientOptions.builder().socketOptions(SocketOptions.builder()
                .connectTimeout(Duration.ofMillis(500)).build()).build());
    }

    RedisStatsStore(ObjectMapper json, String namespace, RedisClient client) {
        this.json=json;
        this.prefix=namespace+":stats:v1:";
        this.client=client;
    }

    private RedisCommands<String,String> commands() {
        if(connection==null) synchronized(this) {
            if(connection==null) connection=client.connect();
        }
        return connection.sync();
    }

    private String generation(String key) {
        var redis=commands();
        String generation=redis.get(key);
        if(generation!=null) return generation;
        String fresh=UUID.randomUUID().toString();
        if(redis.setnx(key,fresh)) return fresh;
        return java.util.Objects.requireNonNull(redis.get(key));
    }

    String versioned(String key) {
        if (invalidationPending()) return null;
        try {
            String tenant=key.split(":",5)[2];
            return key+":"+generation(prefix+"all")+":"+generation(prefix+"m:"+tenant);
        } catch(RuntimeException e) { failures.increment(); return null; }
    }

    void invalidate(Long tenant) {
        try {
            commands().set(prefix+(tenant==null?"all":"m:"+tenant), UUID.randomUUID().toString());
        } catch(RuntimeException e) { pending.set(new Object()); failures.increment(); }
    }

    Object get(String key) {
        try {
            String raw=commands().get(prefix+key);
            if(raw==null) return null;
            var types=json.getTypeFactory();
            JavaType type=switch(key.split(":",5)[3]) {
                case "count" -> types.constructType(OrderCountResult.class);
                case "cat" -> types.constructType(CategorySalesResult.class);
                case "trend" -> types.constructCollectionType(List.class,DailyOrderTrendItem.class);
                case "top" -> types.constructCollectionType(List.class,TopProductStatItem.class);
                default -> throw new IllegalArgumentException("未知统计类型");
            };
            return json.readValue(raw,type);
        } catch(Exception e) { failures.increment(); return null; }
    }

    void put(String key,Object value,long ttl) {
        try { commands().psetex(prefix+key,ttl,json.writeValueAsString(value)); }
        catch(Exception e) { failures.increment(); }
    }

    long failures() { return failures.sum(); }

    @PreDestroy void close() {
        retry.shutdownNow();
        if(connection!=null) connection.close();
        if(client!=null) client.shutdown();
    }
}
