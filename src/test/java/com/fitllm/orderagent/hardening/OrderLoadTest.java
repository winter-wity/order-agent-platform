package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.common.ConflictException;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.service.OrderWriteService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import javax.sql.DataSource;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@EnabledIfEnvironmentVariable(named="RUN_ISOLATED_MYSQL",matches="true")
class OrderLoadTest {
    @Autowired DataSource ds;
    @Autowired OrderWriteService orders;
    private JdbcTemplate db;
    private final List<String> report = new ArrayList<>();

    @Test void load() throws Exception {
        db = new JdbcTemplate(ds);
        try(var c = ds.getConnection()) {
            assertTrue(c.getMetaData().getURL().startsWith("jdbc:mysql://127.0.0.1:"));
            assertTrue(db.queryForObject("SELECT @@datadir",String.class).replace('\\','/').contains("/target/mysql-"));
            report.add(c.getMetaData().getDatabaseProductVersion());
        }
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM oms_order",Integer.class));
        db.execute("""
            INSERT INTO oms_order(merchant_id,order_sn,member_username,total_amount,pay_amount,status,delete_status,create_time)
            WITH digits AS (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
              UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9),
            nums AS (SELECT a.d+10*b.d+100*c.d+1000*e.d+10000*f.d i FROM digits a,digits b,digits c,digits e,digits f)
            SELECT 1001+MOD(i,10),CONCAT('BM',i),'bench',50+MOD(i,950),50+MOD(i,950),MOD(i DIV 10,6),
              MOD(i DIV 13,20)=0,DATE_ADD('2026-01-01',INTERVAL MOD(i*7919,31536000) SECOND) FROM nums
            """);
        assertEquals(100000,db.queryForObject("SELECT COUNT(*) FROM oms_order",Integer.class));
        db.execute("CREATE INDEX idx_original ON oms_order(merchant_id,delete_status,status,create_time)");
        db.execute("ANALYZE TABLE oms_order");
        Map<String,Object> expected = null;
        for (String index : List.of("USE INDEX ()","FORCE INDEX (idx_original)","FORCE INDEX (idx_order_merchant_del_status_time)", "")) {
            String query="SELECT COUNT(*) n,SUM(pay_amount) amount FROM oms_order "+index+
                    " WHERE merchant_id=1001 AND delete_status=0 AND status=1 AND create_time>='2026-11-01' AND create_time<'2026-12-01'";
            var row=db.queryForMap(query);
            if(expected==null) expected=row;
            assertEquals(expected,row);
            assertTrue(((Number)row.get("n")).intValue()>0);
            report.add(index+" "+row+" "+db.queryForObject("EXPLAIN ANALYZE "+query,String.class));
            long[] times=new long[21];
            for(int i=0;i<times.length;i++){
                long start=System.nanoTime();
                assertEquals(expected,db.queryForMap(query));
                times[i]=System.nanoTime()-start;
            }
            Arrays.sort(times);
            report.add(index+" ms median="+times[10]/1e6+" p95="+times[19]/1e6);
        }
        race(5001,false);
        race(5002,true);
        if ("true".equalsIgnoreCase(System.getenv("CACHE_STATS_REDIS_ENABLED"))) {
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM stats_invalidation WHERE merchant_id IN (5001,5002)",Integer.class));
            for(int i=0;i<100 && db.queryForObject("SELECT SUM(pending) FROM stats_invalidation",Integer.class)>0;i++)
                Thread.sleep(100);
            assertEquals(0,db.queryForObject("SELECT SUM(pending) FROM stats_invalidation",Integer.class));
            report.add("Redis enabled: 2 merchant tickets committed, 0 pending after background delivery");
        }
        Files.write(Path.of("target/mysql-results.txt"),report);
    }

    private void race(long id,boolean repeat) throws Exception {
        db.update("INSERT INTO pms_product(id,merchant_id,name,category_name,price,stock) VALUES (?,?, 'A','test',10,12)",id,id);
        var pool=Executors.newFixedThreadPool(16);
        var start=new CountDownLatch(1);
        List<Future<String>> jobs=new ArrayList<>();
        try {
            for(int i=0;i<100;i++){
                String key=repeat?"same":"k"+i;
                jobs.add(pool.submit(()->{
                    start.await();
                    MerchantContextHolder.setContext(id,"load");
                    try {
                        var r=orders.createOrder(new OrderWriteService.CreateOrderCommand(key,id,repeat?12:1,"buyer",null));
                        return r.idempotentReplay()?"replay":"created";
                    } catch(ConflictException e){
                        if(!repeat) throw e;
                        return "conflict";
                    } catch(IllegalArgumentException e){
                        if(repeat || !e.getMessage().contains("库存不足")) throw e;
                        return "soldOut";
                    } finally { MerchantContextHolder.clear(); }
                }));
            }
            start.countDown();
            Map<String,Integer> results=new TreeMap<>();
            for(var job:jobs) results.merge(job.get(30,TimeUnit.SECONDS),1,Integer::sum);
            int n=repeat?1:12;
            assertEquals(n,results.get("created"));
            assertEquals(n,db.queryForObject("SELECT COUNT(*) FROM oms_order WHERE merchant_id=?",Integer.class,id));
            assertEquals(12,db.queryForObject("SELECT SUM(product_quantity) FROM oms_order_item WHERE merchant_id=?",Integer.class,id));
            assertEquals(0,db.queryForObject("SELECT stock FROM pms_product WHERE id=?",Integer.class,id));
            report.add("16 workers 100 requests repeat="+repeat+" qty="+(repeat?12:1)+" "+results+" stock=0");
        } finally {pool.shutdownNow();}
    }
}
