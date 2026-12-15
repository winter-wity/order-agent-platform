package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.cache.StatsCacheService;
import com.fitllm.orderagent.domain.query.OrderCountQuery;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.security.SqlSecurityException;
import com.fitllm.orderagent.security.SqlSecurityGuard;
import com.fitllm.orderagent.service.OrderStatsService;
import com.fitllm.orderagent.service.OrderWriteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V6 封版专项实证测试：
 * 1. 下单写链路：事务 + 原子扣库存 + 幂等防重 + 事务提交后精准失效当前商户缓存
 * 2. 防超卖与跨租户下单拦截
 * 3. SqlSecurityGuard 严格拦截非数字 LIMIT 表达式与超大 OFFSET 深分页
 * 4. 20 线程多租户并发请求隔离实证（验证 ThreadLocal 绝不串租户）
 */
@SpringBootTest
@AutoConfigureMockMvc
class V6FinalSealTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderWriteService orderWriteService;

    @Autowired
    private OrderStatsService orderStatsService;

    @Autowired
    private StatsCacheService statsCacheService;

    @Autowired
    private SqlSecurityGuard sqlSecurityGuard;

    @Autowired
    private DataSource primaryDataSource;

    private JdbcTemplate primaryJdbcTemplate;
    private int originalProduct101Stock;

    @BeforeEach
    void setUp() {
        primaryJdbcTemplate = new JdbcTemplate(primaryDataSource);
        MerchantContextHolder.setContext(1001L, "m1001");
        statsCacheService.clearAll();
        Integer stock = primaryJdbcTemplate.queryForObject(
                "SELECT stock FROM pms_product WHERE id = 101 AND merchant_id = 1001", Integer.class);
        originalProduct101Stock = stock != null ? stock : 50;
    }

    @AfterEach
    void tearDown() {
        // 使用主读写数据源清理 2026-09 测试订单并恢复库存，避免影响其他测试类基准数据
        primaryJdbcTemplate.update("DELETE FROM oms_order_item WHERE order_id IN (SELECT id FROM oms_order WHERE idempotency_key LIKE 'v6-test-%')");
        primaryJdbcTemplate.update("DELETE FROM oms_order WHERE idempotency_key LIKE 'v6-test-%'");
        primaryJdbcTemplate.update("UPDATE pms_product SET stock = ? WHERE id = 101 AND merchant_id = 1001", originalProduct101Stock);
        statsCacheService.clearAll();
        MerchantContextHolder.clear();
    }

    @Test
    @DisplayName("V6-1：下单写链路闭环 => 扣库存 + 幂等防重 + 事务提交后精准失效缓存使统计立刻更新")
    void shouldCreateOrderDeductStockReplayIdempotentlyAndEvictCacheAfterCommit() {
        OrderCountQuery sepQuery = new OrderCountQuery(
                LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30), 1, true);

        // 1. 下单前连查两次 2026-09 统计，确认缓存已预热并命中
        OrderCountResult before1 = orderStatsService.countOrders(sepQuery);
        OrderCountResult before2 = orderStatsService.countOrders(sepQuery);
        assertEquals(0L, before1.getOrderCount());
        assertFalse(before1.isCacheHit());
        assertTrue(before2.isCacheHit(), "第二次查询应命中缓存");

        // 2. 下单 2 件商品 101
        OrderWriteService.CreateOrderCommand cmd = new OrderWriteService.CreateOrderCommand(
                "v6-test-idem-001", 101L, 2, "alice", LocalDateTime.of(2026, 9, 15, 10, 0, 0));
        OrderWriteService.CreateOrderResult created = orderWriteService.createOrder(cmd);
        assertFalse(created.idempotentReplay());
        assertEquals(originalProduct101Stock - 2, orderWriteService.getProductStock(101L));

        // 3. 验证 afterCommit 精准失效了商户 1001 缓存，重新查统计立刻看到 1 笔新订单（cacheHit=false）
        OrderCountResult afterCreate = orderStatsService.countOrders(sepQuery);
        assertFalse(afterCreate.isCacheHit(), "下单事务提交后缓存必须失效，重新回源查到最新数据");
        assertEquals(1L, afterCreate.getOrderCount());

        // 4. 幂等重放：相同 idempotencyKey 再次提交，返回同一订单且不再扣库存、不再插单
        OrderWriteService.CreateOrderResult replayed = orderWriteService.createOrder(cmd);
        assertTrue(replayed.idempotentReplay());
        assertEquals(created.orderSn(), replayed.orderSn());
        assertEquals(originalProduct101Stock - 2, orderWriteService.getProductStock(101L));
    }

    @Test
    @DisplayName("V6-2：防超卖与跨租户下单拦截 => 库存不足或非本商户商品均拒绝且不改数据")
    void shouldRejectOversellingAndCrossMerchantProductOrder() {
        int stockBefore = orderWriteService.getProductStock(101L);

        // 超过库存（99 > 50）=> 拒绝下单，库存保持不变
        assertThrows(IllegalArgumentException.class, () -> orderWriteService.createOrder(
                new OrderWriteService.CreateOrderCommand(
                        "v6-test-oversell", 101L, 99, "bob", LocalDateTime.of(2026, 9, 16, 10, 0, 0))));
        assertEquals(stockBefore, orderWriteService.getProductStock(101L));

        // 商户 1001 试图下单商户 1002 的商品 201 => 拒绝
        assertThrows(IllegalArgumentException.class, () -> orderWriteService.createOrder(
                new OrderWriteService.CreateOrderCommand(
                        "v6-test-cross-tenant", 201L, 1, "bob", LocalDateTime.of(2026, 9, 16, 10, 0, 0))));
    }

    @Test
    @DisplayName("V6-3：SqlSecurityGuard 严格拦截非数字 LIMIT 表达式与超大 OFFSET 深分页")
    void shouldRejectNonConstantLimitAndExcessiveOffset() {
        SqlSecurityException ex1 = assertThrows(SqlSecurityException.class,
                () -> sqlSecurityGuard.validateAndRewrite("SELECT id FROM oms_order LIMIT ?", 1001L));
        assertEquals("INVALID_LIMIT", ex1.getViolationCode());

        SqlSecurityException ex2 = assertThrows(SqlSecurityException.class,
                () -> sqlSecurityGuard.validateAndRewrite("SELECT id FROM oms_order LIMIT 1 + 500", 1001L));
        assertEquals("INVALID_LIMIT", ex2.getViolationCode());

        SqlSecurityException ex3 = assertThrows(SqlSecurityException.class,
                () -> sqlSecurityGuard.validateAndRewrite("SELECT id FROM oms_order LIMIT 10 OFFSET 50000", 1001L));
        assertEquals("EXCESSIVE_OFFSET", ex3.getViolationCode());
    }

    @Test
    @DisplayName("V6-4：20 线程多租户并发请求隔离 => 商户 1001 与 1002 并发查询 0 次串租户")
    void shouldMaintainStrictTenantIsolationUnder20ConcurrentThreads() throws Exception {
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final boolean isM1001 = (i % 2 == 0);
            final String token = isM1001 ? "Bearer token-m1001" : "Bearer token-m1002";
            final int expectedCount = isM1001 ? 3 : 2;
            final long expectedMerchant = isM1001 ? 1001L : 1002L;

            futures.add(pool.submit(() -> {
                gate.await();
                mockMvc.perform(get("/api/orders/stats/count")
                                .header("Authorization", token)
                                .param("startDate", "2026-11-01")
                                .param("endDate", "2026-11-30")
                                .param("status", "1"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.merchantId").value(expectedMerchant))
                        .andExpect(jsonPath("$.data.orderCount").value(expectedCount));
                return true;
            }));
        }

        gate.countDown();
        for (Future<Boolean> f : futures) {
            assertTrue(f.get(10, TimeUnit.SECONDS));
        }
        pool.shutdown();
    }
}
