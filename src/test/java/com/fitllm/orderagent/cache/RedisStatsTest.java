package com.fitllm.orderagent.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisStatsTest {
    private static final String KEY="stats:m:1001:count:null:null:1:true";
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();

    private OrderCountResult value(int count) {
        var r=new OrderCountResult();
        r.setOrderCount(count);
        return r;
    }

    @Test void sharedCacheAndFailure() {
        var client=mock(RedisClient.class);
        StatefulRedisConnection<String,String> conn=mock(StatefulRedisConnection.class);
        RedisCommands<String,String> redis=mock(RedisCommands.class);
        when(client.connect()).thenReturn(conn);
        when(conn.sync()).thenReturn(redis);
        Map<String,String> data=new HashMap<>();
        when(redis.get(anyString())).thenAnswer(i->data.get(i.getArgument(0)));
        when(redis.setnx(anyString(),anyString())).thenAnswer(i->data.putIfAbsent(i.getArgument(0),i.getArgument(1))==null);
        when(redis.set(anyString(),anyString())).thenAnswer(i->data.put(i.getArgument(0),i.getArgument(1)));
        when(redis.psetex(anyString(),anyLong(),anyString())).thenAnswer(i->data.put(i.getArgument(0),i.getArgument(2)));
        var remote=new RedisStatsStore(json,"demo",client);
        check(remote,new RedisStatsStore(json,"demo",client));
        when(redis.get(anyString())).thenThrow(new io.lettuce.core.RedisException("offline"));
        when(redis.set(anyString(),anyString())).thenThrow(new io.lettuce.core.RedisException("offline"));
        var cache=new StatsCacheService(20);
        cache.enableRedis(remote);
        assertEquals(99,cache.getOrLoad(KEY,()->value(99),false).value().getOrderCount());
        cache.evictByMerchant(1001);
        assertTrue(remote.failures()>=2);
        assertTrue(remote.invalidationPending());
        remote.retryInvalidation();
        assertTrue(remote.invalidationPending());
        doAnswer(i->data.get(i.getArgument(0))).when(redis).get(anyString());
        doAnswer(i->data.put(i.getArgument(0),i.getArgument(1))).when(redis).set(anyString(),anyString());
        assertFalse(cache.getOrLoad(KEY,()->value(88),false).cacheHit());
        remote.retryInvalidation();
        assertFalse(remote.invalidationPending());
        var peer=new StatsCacheService(20);
        peer.enableRedis(new RedisStatsStore(json,"demo",client));
        assertEquals(77,peer.getOrLoad(KEY,()->value(77),false).value().getOrderCount());
    }

    @Test @EnabledIfEnvironmentVariable(named="TEST_REDIS_URI",matches=".+")
    void live() {
        String uri=System.getenv("TEST_REDIS_URI"), prefix="bench-"+UUID.randomUUID();
        var x=new RedisStatsStore(json,uri,prefix);
        var y=new RedisStatsStore(json,uri,prefix);
        try { check(x,y); } finally { x.close(); y.close(); }
    }

    private void check(RedisStatsStore x,RedisStatsStore y) {
        var a=new StatsCacheService(20);
        var b=new StatsCacheService(20);
        a.enableRedis(x);
        b.enableRedis(y);
        a.getOrLoad(KEY,()->value(1),false);
        b.evictByMerchant(1002);
        assertEquals(1,b.getOrLoad(KEY,()->value(2),false).value().getOrderCount());
        String old=x.versioned(KEY);
        b.evictByMerchant(1001);
        x.put(old,value(3),30000);
        assertEquals(4,a.getOrLoad(KEY,()->value(4),false).value().getOrderCount());
        assertEquals(4,b.getOrLoad(KEY,()->value(5),false).value().getOrderCount());
        assertEquals(0,x.failures()+y.failures());
    }
}
