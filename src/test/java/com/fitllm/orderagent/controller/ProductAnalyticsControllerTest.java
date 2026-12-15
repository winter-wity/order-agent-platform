package com.fitllm.orderagent.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ProductAnalyticsControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void ranksDeclinesWithoutCountingDeletedOrdersOrTheNextMonth() throws Exception {
        mockMvc.perform(get("/api/analytics/products/declines")
                        .header("Authorization", "Bearer token-m1001")
                        .param("previousFrom", "2026-10-01").param("previousToExclusive", "2026-11-01")
                        .param("currentFrom", "2026-11-01").param("currentToExclusive", "2026-12-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].productId").value(101))
                .andExpect(jsonPath("$.data[0].previousQuantity").value(20))
                .andExpect(jsonPath("$.data[0].currentQuantity").value(8))
                .andExpect(jsonPath("$.data[0].declineQuantity").value(12))
                .andExpect(jsonPath("$.data[1].productId").value(102))
                .andExpect(jsonPath("$.data[2].productId").value(103));
    }

    @Test
    void includesProductsWithZeroCurrentQuantity() throws Exception {
        mockMvc.perform(get("/api/analytics/products/declines")
                        .header("Authorization", "Bearer token-m1001")
                        .param("previousFrom", "2026-10-01").param("previousToExclusive", "2026-11-01")
                        .param("currentFrom", "2026-11-01").param("currentToExclusive", "2026-12-01")
                        .param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[3].productId").value(105))
                .andExpect(jsonPath("$.data[3].currentQuantity").value(0));
    }

    @Test
    void countsEachOrderOncePerProductEvenWithRepeatedItems() throws Exception {
        mockMvc.perform(get("/api/analytics/products/order-statuses")
                        .header("Authorization", "Bearer token-m1001")
                        .param("productIds", "101", "102", "103")
                        .param("from", "2026-11-01").param("toExclusive", "2026-12-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].productId").value(101))
                .andExpect(jsonPath("$.data[0].statusName").value("待发货"))
                .andExpect(jsonPath("$.data[0].orderCount").value(2))
                .andExpect(jsonPath("$.data[1].status").value(2))
                .andExpect(jsonPath("$.data[1].orderCount").value(1))
                .andExpect(jsonPath("$.data[2].productId").value(102))
                .andExpect(jsonPath("$.data[3].productId").value(103));
    }

    @Test
    void rejectsOverlappingComparisonWindows() throws Exception {
        mockMvc.perform(get("/api/analytics/products/declines")
                        .header("Authorization", "Bearer token-m1001")
                        .param("previousFrom", "2026-10-01").param("previousToExclusive", "2026-11-02")
                        .param("currentFrom", "2026-11-01").param("currentToExclusive", "2026-12-01"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void returnsBadRequestWhenARequiredParameterIsMissing() throws Exception {
        mockMvc.perform(get("/api/analytics/products/order-statuses")
                        .header("Authorization", "Bearer token-m1001")
                        .param("from", "2026-11-01").param("toExclusive", "2026-12-01"))
                .andExpect(status().isBadRequest());
    }
}
