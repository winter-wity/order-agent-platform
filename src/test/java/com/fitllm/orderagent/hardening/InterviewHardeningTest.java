package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.cache.StatsCacheService;
import com.fitllm.orderagent.domain.query.OrderCountQuery;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.security.SqlSecurityException;
import com.fitllm.orderagent.security.SqlSecurityGuard;
import com.fitllm.orderagent.service.OrderStatsService;
import com.fitllm.orderagent.service.SafeSqlQueryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V3 + V4 银行科技岗与大厂面试官拷打专项实证测试（12 项硬核测试）：
 * - P1 服务端认证 401 拒访 & 越权切商户 403 拒访
 * - P1 旧商品分析接口（ProductAnalytics）统一租户隔离实证
 * - P1 数据库内核级最小权限只读账号（nl2sql_reader）绕过 AST 直接执行 DELETE / 查审计表被 DB 拒绝
 * - P1 JSqlParser 递归 AST 加固（JOIN 别名防歧义、UNION/子查询零泄露、禁高危函数）
 * - P2 规则列名纠错重试闭环
 * - P2 有界 LRU 缓存内存上界 + O(1) 256 槽 SingleFlight 并发防击穿
 * - P2 EXPLAIN 索引计划诊断
 */
@SpringBootTest
@AutoConfigureMockMvc
class InterviewHardeningTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SqlSecurityGuard sqlSecurityGuard;

    @Autowired
    private SafeSqlQueryService safeSqlQueryService;

    @Autowired
    private OrderStatsService orderStatsService;

    @Autowired
    private StatsCacheService statsCacheService;

    @Autowired
    @Qualifier("nl2sqlReadOnlyJdbcTemplate")
    private JdbcTemplate nl2sqlReadOnlyJdbcTemplate;

    @BeforeEach
    void setUp() {
        MerchantContextHolder.setContext(1001L, "test-m1001");
        statsCacheService.clearAll();
    }

    @AfterEach
    void tearDown() {
        MerchantContextHolder.clear();
    }

    @Test
    @DisplayName("V4-P1A：未携带服务端 Bearer Token 访问受保护接口 => 直接返回 401 Unauthorized")
    void shouldRejectMissingTokenWith401() throws Exception {
        mockMvc.perform(get("/api/orders/stats/count"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        mockMvc.perform(get("/api/analytics/products/declines")
                        .param("previousFrom", "2026-10-01").param("previousToExclusive", "2026-11-01")
                        .param("currentFrom", "2026-11-01").param("currentToExclusive", "2026-12-01"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("V4-P1B：持商户1001令牌伪造 X-Merchant-Id: 1002 => 服务端越权拦截返回 403 Forbidden")
    void shouldRejectCrossMerchantEscalationWith403() throws Exception {
        mockMvc.perform(get("/api/orders/stats/count")
                        .header("Authorization", "Bearer token-m1001")
                        .header("X-Merchant-Id", "1002"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    @DisplayName("V4-P1C：旧商品分析接口统一租户隔离 => 商户1002绝不能查出商户1001的商品101")
    void shouldIsolateLegacyProductAnalyticsByMerchant() throws Exception {
        mockMvc.perform(get("/api/analytics/products/declines")
                        .header("Authorization", "Bearer token-m1002")
                        .param("previousFrom", "2026-10-01").param("previousToExclusive", "2026-11-01")
                        .param("currentFrom", "2026-11-01").param("currentToExclusive", "2026-12-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        mockMvc.perform(get("/api/analytics/products/order-statuses")
                        .header("Authorization", "Bearer token-m1002")
                        .param("productIds", "101")
                        .param("from", "2026-11-01").param("toExclusive", "2026-12-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("V4-P1D：数据库内核级纵深防御 => 绕过 AST 直接用只读账号删表或查审计表，数据库引擎本身拒绝")
    void shouldEnforceReadOnlyAndTableGrantsAtDatabaseLayer() {
        // 1. 只读账号可读白名单业务表
        Integer cnt = nl2sqlReadOnlyJdbcTemplate.queryForObject("SELECT COUNT(*) FROM oms_order", Integer.class);
        assertNotNull(cnt);
        assertTrue(cnt > 0);

        // 2. 即使绕过应用层 AST，数据库内核直接拒绝 DELETE 写操作
        assertThrows(DataAccessException.class,
                () -> nl2sqlReadOnlyJdbcTemplate.execute("DELETE FROM oms_order WHERE id = 1"));

        // 3. 即使绕过应用层 AST，数据库内核直接拒绝查询未授权的审计表 ai_tool_call_log
        assertThrows(DataAccessException.class,
                () -> nl2sqlReadOnlyJdbcTemplate.queryForList("SELECT * FROM ai_tool_call_log"));
    }

    @Test
    @DisplayName("V4-P2：有界 LRU 缓存与 Per-Key SingleFlight 内存验证 => 写入海量不同Key严格受 maxEntries 上限约束")
    void shouldBoundCacheMemoryAndEvictLruEntries() {
        int maxEntries = statsCacheService.getMaxEntries();
        for (int i = 0; i < maxEntries + 500; i++) {
            int val = i;
            statsCacheService.getOrLoad("stats:m:1001:stress:" + i, () -> "V" + val, false);
        }

        assertTrue(statsCacheService.currentSize() <= maxEntries,
                "缓存条目数不应超过上限 " + maxEntries + "，实际=" + statsCacheService.currentSize());
        Map<String, Object> metrics = statsCacheService.getMetricsSnapshot();
        assertEquals(StatsCacheService.SINGLE_FLIGHT_MODE, metrics.get("singleFlightMode"));
        assertEquals(0, metrics.get("inFlightKeys"));
        assertTrue(((Long) metrics.get("evictionCount")) >= 500L);
    }

    @Test
    @DisplayName("拷打1A：JOIN 联表自动带别名注入 merchant_id 与 delete_status，彻底解决列歧义")
    void shouldRewriteJoinWithTableAliasesWithoutAmbiguity() {
        String joinSql = "SELECT o.order_sn, i.product_quantity " +
                "FROM oms_order o JOIN oms_order_item i ON o.id = i.order_id";

        SafeSqlQueryService.SafeSqlExecutionResult res = safeSqlQueryService.executeSafeSql(joinSql);

        assertTrue(res.rewrittenSql().contains("o.merchant_id = 1001"));
        assertTrue(res.rewrittenSql().contains("o.delete_status = 0"));
        assertTrue(res.rewrittenSql().contains("i.merchant_id = 1001"));
        assertFalse(res.rows().isEmpty());
        assertTrue(res.rows().stream().noneMatch(r -> String.valueOf(r).contains("ORD202611200004")));
        assertTrue(res.rows().stream().noneMatch(r -> String.valueOf(r).contains("ORD202611050012")));
    }

    @Test
    @DisplayName("拷打1B：UNION 与嵌套子查询跨租户越权攻击 => 全部层级强制隔离，0 泄露")
    void shouldIsolateUnionAndSubqueryAcrossTenants() {
        String unionSql = "SELECT order_sn FROM oms_order UNION SELECT order_sn FROM oms_order";
        SafeSqlQueryService.SafeSqlExecutionResult unionRes = safeSqlQueryService.executeSafeSql(unionSql);
        assertTrue(unionRes.rows().stream().noneMatch(r -> String.valueOf(r).contains("0012")));
        assertTrue(unionRes.rows().stream().noneMatch(r -> String.valueOf(r).contains("0013")));

        String subQuerySql = "SELECT order_sn FROM oms_order WHERE id IN " +
                "(SELECT order_id FROM oms_order_item WHERE product_id = 201)";
        SafeSqlQueryService.SafeSqlExecutionResult subRes = safeSqlQueryService.executeSafeSql(subQuerySql);
        assertTrue(subRes.rows().isEmpty());
    }

    @Test
    @DisplayName("拷打1C：高危阻塞函数 SLEEP() => AST 直接拦截")
    void shouldBlockForbiddenFunctions() {
        SqlSecurityException ex = assertThrows(SqlSecurityException.class,
                () -> sqlSecurityGuard.validateAndRewrite("SELECT SLEEP(5) FROM oms_order", 1001L));
        assertEquals("FORBIDDEN_FUNCTION", ex.getViolationCode());
    }

    @Test
    @DisplayName("拷打2：规则列名纠错重试（product_name -> name）成功返回 5 条记录")
    void shouldSelfCorrectHallucinatedColumnName() {
        String wrongColSql = "SELECT product_name, stock FROM pms_product";

        SafeSqlQueryService.SafeSqlExecutionResult res = safeSqlQueryService.executeSafeSql(wrongColSql);

        assertEquals(2, res.attemptCount());
        assertEquals("RULE_COLUMN_RETRY", res.retryStrategy());
        assertEquals(5, res.rows().size());
        assertFalse(res.correctionNotes().isEmpty());
    }

    @Test
    @DisplayName("拷打3：20 线程并发击穿同一热点统计 Key => SingleFlight 分段锁仅回源 1 次 DB")
    void shouldPreventCacheBreakdownUnderHighConcurrency() throws Exception {
        AtomicInteger realDbCalls = new AtomicInteger(0);
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<StatsCacheService.CacheFetchResult<String>>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                startGate.await();
                return statsCacheService.getOrLoad("stats:m:1001:hot-key", () -> {
                    realDbCalls.incrementAndGet();
                    try {
                        Thread.sleep(60);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return "HOT_RESULT";
                }, false);
            }));
        }

        startGate.countDown();
        int cacheHits = 0;
        for (Future<StatsCacheService.CacheFetchResult<String>> f : futures) {
            StatsCacheService.CacheFetchResult<String> r = f.get(5, TimeUnit.SECONDS);
            assertEquals("HOT_RESULT", r.value());
            if (r.cacheHit()) cacheHits++;
        }
        pool.shutdown();

        assertEquals(1, realDbCalls.get());
        assertEquals(threads - 1, cacheHits);
    }

    @Test
    @DisplayName("拷打3B：租户缓存隔离验证 => 商户 1001 与 1002 绝不串缓存")
    void shouldIsolateCacheBetweenMerchants() {
        OrderCountQuery q = new OrderCountQuery(
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), 1, true);

        MerchantContextHolder.setContext(1001L, "m1001");
        OrderCountResult r1First = orderStatsService.countOrders(q);
        OrderCountResult r1Second = orderStatsService.countOrders(q);
        assertFalse(r1First.isCacheHit());
        assertTrue(r1Second.isCacheHit());
        assertEquals(3L, r1Second.getOrderCount());

        MerchantContextHolder.setContext(1002L, "m1002");
        OrderCountResult r2First = orderStatsService.countOrders(q);
        assertFalse(r2First.isCacheHit());
        assertEquals(2L, r2First.getOrderCount());
    }

    @Test
    @DisplayName("拷打4：EXPLAIN 执行计划诊断确认联合索引命中（H2 示意）")
    void shouldConfirmCompositeIndexUsageViaExplain() {
        String sql = "SELECT COUNT(*) FROM oms_order WHERE status = 1 AND create_time >= '2026-11-01 00:00:00'";
        Map<String, Object> explain = safeSqlQueryService.explainSafeSql(sql);
        assertEquals(true, explain.get("indexUsed"), "实际计划：\n" + explain.get("plan"));
    }
}
