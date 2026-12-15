package com.fitllm.orderagent.service;

import com.fitllm.orderagent.domain.query.OrderCountQuery;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.security.MerchantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class OrderStatsServiceTest {

    @Autowired
    private OrderStatsService orderStatsService;

    @BeforeEach
    void setUp() {
        MerchantContextHolder.setMerchantId(1001L);
    }

    @AfterEach
    void tearDown() {
        MerchantContextHolder.clear();
    }

    @Test
    @DisplayName("1. 商户1001查11月待发货(默认排除已删除) => 3笔，实付GMV=877.00")
    void shouldCountNovPendingShipmentExcludeDeleted() {
        OrderCountQuery query = new OrderCountQuery(
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), 1, null);

        OrderCountResult result = orderStatsService.countOrders(query);

        assertEquals(3L, result.getOrderCount());
        assertEquals(new BigDecimal("877.00"), result.getTotalPayAmount());
        assertEquals("待发货", result.getStatusDesc());
        assertTrue(result.isExcludeDeleted());
    }

    @Test
    @DisplayName("2. 商户1001查11月待发货(包含已删除) => 4笔")
    void shouldCountNovPendingShipmentIncludeDeleted() {
        OrderCountQuery query = new OrderCountQuery(
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), 1, false);

        OrderCountResult result = orderStatsService.countOrders(query);

        assertEquals(4L, result.getOrderCount());
        assertFalse(result.isExcludeDeleted());
    }

    @Test
    @DisplayName("3. 商户1001查11月全部状态(排除已删除) => 5笔")
    void shouldCountNovAllStatusesExcludeDeleted() {
        OrderCountQuery query = new OrderCountQuery(
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), null, true);

        OrderCountResult result = orderStatsService.countOrders(query);

        assertEquals(5L, result.getOrderCount());
    }

    @Test
    @DisplayName("4. 租户隔离验证：切换到商户1002查11月待发货 => 仅看到2笔，绝不串商户1001数据")
    void shouldIsolateMerchant1002() {
        MerchantContextHolder.setMerchantId(1002L);
        OrderCountQuery query = new OrderCountQuery(
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), 1, true);

        OrderCountResult result = orderStatsService.countOrders(query);

        assertEquals(1002L, result.getMerchantId());
        assertEquals(2L, result.getOrderCount());
        assertEquals(new BigDecimal("760.00"), result.getTotalPayAmount());
    }

    @Test
    @DisplayName("5. 参数校验：开始日期晚于结束日期 => 抛 IllegalArgumentException")
    void shouldThrowWhenStartDateAfterEndDate() {
        OrderCountQuery query = new OrderCountQuery(
                LocalDate.of(2026, 11, 30), LocalDate.of(2026, 11, 1), 1, true);
        assertThrows(IllegalArgumentException.class, () -> orderStatsService.countOrders(query));
    }

    @Test
    @DisplayName("6. 参数校验：非法订单状态码 99 => 抛 IllegalArgumentException")
    void shouldThrowWhenStatusInvalid() {
        OrderCountQuery query = new OrderCountQuery(
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), 99, true);
        assertThrows(IllegalArgumentException.class, () -> orderStatsService.countOrders(query));
    }
}
