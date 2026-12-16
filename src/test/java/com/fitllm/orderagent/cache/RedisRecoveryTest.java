package com.fitllm.orderagent.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class RedisRecoveryTest {
    private static final String KEY="stats:m:1001:count:null:null:1:true";
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();

    private DriverManagerDataSource database() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        new JdbcTemplate(ds).execute(Files.readString(Path.of("src/main/resources/sql/migrate-stats-invalidation.sql")));
        return ds;
    }

    @Test void rollbackAndCoalescing() throws Exception {
        var ds=database();
        var db=new JdbcTemplate(ds);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var store=new RedisStatsStore(JSON,"test",(io.lettuce.core.RedisClient)null);
        store.attachDatabase(ds);
        tx.executeWithoutResult(s->{ store.recordChange(1001); s.setRollbackOnly(); });
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM stats_invalidation",Integer.class));
        store.recordChange(1001);
        String old=db.queryForObject("SELECT ticket FROM stats_invalidation",String.class);
        store.recordChange(1001);
        assertEquals(0,db.update("UPDATE stats_invalidation SET pending=0 WHERE ticket=?",old));
        assertEquals(1,db.queryForObject("SELECT pending FROM stats_invalidation",Integer.class));
        store.close();
    }

    private Process start(Path dir,int port) throws Exception {
        var p=new ProcessBuilder(System.getenv("TEST_REDIS_EXE"),"--bind","127.0.0.1","--port",""+port,
                "--dbfilename","test.rdb").directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve("server.log").toFile())).start();
        for(int i=0;i<100 && p.isAlive();i++) {
            try(var connection=new Socket("127.0.0.1",port)){return p;}
            catch(java.io.IOException waiting){Thread.sleep(50);}
        }
        p.destroyForcibly();
        throw new IllegalStateException(Files.readString(dir.resolve("server.log")));
    }

    @Test @EnabledIfEnvironmentVariable(named="TEST_REDIS_EXE",matches=".+")
    void recovery(@TempDir Path dir) throws Exception {
        int port;
        try(var listener=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){port=listener.getLocalPort();}
        var ds=database();
        var db=new JdbcTemplate(ds);
        String uri="redis://127.0.0.1:"+port, ns="test-"+UUID.randomUUID();
        Process server=start(dir,port);
        var store=new RedisStatsStore(JSON,uri,ns);
        try {
            store.attachDatabase(ds);
            store.drainChanges();
            var stale=store.versioned(KEY);
            var value=new OrderCountResult();
            value.setOrderCount(7);
            store.put(stale,value,120000);
            assertNotNull(store.get(stale));
            var client=io.lettuce.core.RedisClient.create(uri);
            try(var con=client.connect()){con.sync().save();} finally {client.shutdown();}
            server.destroyForcibly();
            assertTrue(server.waitFor(5,TimeUnit.SECONDS));
            store.recordChange(1001);
            store.invalidate(1001L);
            assertTrue(store.invalidationPending());
            assertNull(store.versioned(KEY));
            store.close();
            // 重建缓存组件，丢弃全部内存状态，数据库和 RDB 快照保留。
            store=new RedisStatsStore(JSON,uri,ns);
            store.attachDatabase(ds);
            store.drainChanges();
            assertTrue(store.invalidationPending());
            assertEquals(1,db.queryForObject("SELECT pending FROM stats_invalidation",Integer.class));
            server=start(dir,port);
            assertNotNull(store.get(stale),"快照应保留故障前的缓存");
            store.scheduleRetry();
            for(int i=0;i<100 && store.invalidationPending();i++) Thread.sleep(100);
            assertFalse(store.invalidationPending());
            assertEquals(0,db.queryForObject("SELECT pending FROM stats_invalidation",Integer.class));
            store.put(stale,value,120000);
            String fresh=store.versioned(KEY);
            assertNotNull(fresh);
            assertNotEquals(stale,fresh);
            assertNull(store.get(fresh));
        } finally {
            server.destroyForcibly().waitFor(5,TimeUnit.SECONDS);
            store.close();
        }
    }
}
