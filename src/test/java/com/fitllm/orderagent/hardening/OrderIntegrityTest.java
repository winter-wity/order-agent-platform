package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.agent.ChatBiAgentService;
import com.fitllm.orderagent.cache.StatsCacheService;
import com.fitllm.orderagent.common.ConflictException;
import com.fitllm.orderagent.domain.query.CategorySalesQuery;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.service.OrderStatsService;
import com.fitllm.orderagent.service.OrderWriteService;
import com.fitllm.orderagent.service.OrderWriteService.CreateOrderCommand;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class OrderIntegrityTest {
    @Autowired MockMvc mvc;
    @Autowired DataSource primary;
    @Autowired StatsCacheService cache;
    @Autowired OrderStatsService stats;
    @Autowired OrderWriteService orders;
    @Autowired ChatBiAgentService agent;
    private JdbcTemplate db;

    @BeforeEach
    void setup() {
        db = new JdbcTemplate(primary);
        MerchantContextHolder.setContext(1001L, "test");
        cache.evictByMerchant(1001L);
    }

    @AfterEach
    void cleanup() {
        cache.evictByMerchant(1001L);
        MerchantContextHolder.clear();
    }

    @Test
    void uniqueConflictRetainsItsCauseAndNeverDeductsStock() {
        var mapper = org.mockito.Mockito.mock(com.fitllm.orderagent.mapper.OrderWriteMapper.class);
        var product = new com.fitllm.orderagent.domain.vo.ProductSnapshot();
        product.setPrice(BigDecimal.ONE);
        org.mockito.Mockito.when(mapper.selectProductForOrder(1001L,101L)).thenReturn(product);
        var service = new OrderWriteService(mapper, cache);
        var command = new CreateOrderCommand("same-request",101L,1,"alice",null);
        java.util.Map.of("uk_order_sn","订单编号冲突","uk_order_merchant_idempotency","幂等键冲突",
                "other_constraint","订单唯一约束冲突").forEach((key,expected) -> {
            org.mockito.Mockito.doThrow(new org.springframework.dao.DuplicateKeyException("duplicate " + key))
                    .when(mapper).insertOrder(org.mockito.ArgumentMatchers.any());
            var conflict = assertThrows(ConflictException.class, () -> service.createOrder(command));
            assertTrue(conflict.getMessage().startsWith(expected));
        });
        org.mockito.Mockito.verify(mapper,org.mockito.Mockito.never()).deductStockAtomically(1001L,101L,1);
    }

    @Test
    void catalogChangesMustNotRepriceNovemberOrMoveItsSales() {
        LocalDate start = LocalDate.of(2026, 11, 1);
        LocalDate end = start.plusMonths(1).minusDays(1);
        var query = new CategorySalesQuery(start, end, true);
        // 不预查本月报表，避免同一事务的 MyBatis 一级缓存掩盖改价后的结果。
        assertEquals(1, db.update("UPDATE pms_product SET price = price + 10, name = '新名称', " +
                "category_name = '新分类' WHERE merchant_id = 1001 AND id = 101"));
        cache.evictByMerchant(1001L);
        var report = stats.getCategorySales(query);
        var top = stats.getTopProducts(start, end, 3).get(0);
        assertAll(
                () -> assertEquals(new BigDecimal("4378.00"), report.getTotalSalesAmount()),
                () -> assertEquals(1, report.getItems().size()),
                () -> assertEquals("数码外设", report.getItems().get(0).getCategoryName()),
                () -> assertEquals("通勤耳机", top.getProductName()),
                () -> assertEquals("数码外设", top.getProductCategory()),
                () -> assertEquals(new BigDecimal("1592.00"), top.getTotalSalesAmount()));
        for (String question : new String[]{"2026年11月各品类销售额", "2026年11月热销商品前3名"}) {
            var result = agent.ask(question);
            assertTrue(result.isSuccess());
            assertTrue(result.getExecutedSql().contains("i.product_price"));
            assertFalse(result.getExecutedSql().contains("p.price"));
            assertTrue(result.getMetricFormula().contains("i.product_price"));
            assertFalse(db.queryForList(result.getExecutedSql()).isEmpty());
        }
    }

    @Test
    void sameProductKeepsBothSnapshotPricesAndRanksOnlyOnce() {
        var start = LocalDate.of(2026, 9, 1);
        orders.createOrder(new CreateOrderCommand("before", 101L, 2, "alice", start.atStartOfDay()));
        db.update("UPDATE pms_product SET price=209, name='耳机二代', category_name='音频' " +
                "WHERE id=101 AND merchant_id=1001");
        orders.createOrder(new CreateOrderCommand("after", 101L, 1, "bob", start.plusDays(1).atStartOfDay()));
        var end = start.plusDays(1);
        var top = stats.getTopProducts(start, end, 5);
        assertEquals(1, top.size());
        assertEquals(3, top.get(0).getTotalQuantity());
        assertEquals("耳机二代", top.get(0).getProductName());
        assertEquals(new BigDecimal("607.00"), top.get(0).getTotalSalesAmount());
        var categories = stats.getCategorySales(new CategorySalesQuery(start, end, true)).getItems();
        assertEquals(2, categories.size());
        assertEquals("数码外设", categories.get(0).getCategoryName());
        assertEquals(new BigDecimal("398.00"), categories.get(0).getTotalSalesAmount());
        assertEquals("音频", categories.get(1).getCategoryName());
        assertEquals(new BigDecimal("209.00"), categories.get(1).getTotalSalesAmount());
    }

    @Test
    void sameKeyWithDifferentQuantityReturns409WithoutSecondDebit() throws Exception {
        int stock = orders.getProductStock(101L);
        String body = """
                {"idempotencyKey":"http-check","productId":101,"quantity":%d,"memberUsername":"alice"}
                """;
        for (boolean replay : new boolean[]{false, true}) {
            mvc.perform(post("/api/orders/create").header("Authorization", "Bearer token-m1001")
                    .contentType("application/json").content(body.formatted(1)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.idempotentReplay").value(replay));
        }
        mvc.perform(post("/api/orders/create").header("Authorization", "Bearer token-m1001")
                .contentType("application/json").content(body.formatted(2)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(409));
        assertEquals(stock - 1, db.queryForObject("SELECT stock FROM pms_product WHERE id=101 AND merchant_id=1001", Integer.class));
    }

    @Test
    void repeatedKeyMustIdentifyTheSamePurchase() {
        var when = LocalDateTime.of(2026, 9, 9, 10, 0);
        var cmd = new CreateOrderCommand("same-key", 101L, 1, "alice", when);
        int initial = orders.getProductStock(101L);
        var created = orders.createOrder(cmd);
        assertEquals(created.orderId(), orders.createOrder(cmd).orderId());
        for (var changed : new CreateOrderCommand[]{
                new CreateOrderCommand("same-key", 101L, 2, "alice", when),
                new CreateOrderCommand("same-key", 102L, 1, "alice", when),
                new CreateOrderCommand("same-key", 101L, 1, "bob", when),
                new CreateOrderCommand("same-key", 101L, 1, "alice", when.plusDays(1))}) {
            assertThrows(ConflictException.class, () -> orders.createOrder(changed));
        }
        assertEquals(initial - 1, orders.getProductStock(101L));
    }
}
