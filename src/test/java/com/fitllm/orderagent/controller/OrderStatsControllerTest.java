package com.fitllm.orderagent.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class OrderStatsControllerTest {

    private static final String AUTH_M1001 = "Bearer token-m1001";

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("HTTP 查11月待发货订单（持商户1001 Token）=> 3笔，GMV=877.00")
    void shouldReturnOrderCountViaHttp() throws Exception {
        mockMvc.perform(get("/api/orders/stats/count")
                        .header("Authorization", AUTH_M1001)
                        .param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-30")
                        .param("status", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.orderCount").value(3))
                .andExpect(jsonPath("$.data.totalPayAmount").value(877.0));
    }

    @Test
    @DisplayName("HTTP ChatBI 强断言回归评测集全部通过")
    void shouldRunChatBiEvalSuite() throws Exception {
        mockMvc.perform(post("/api/chatbi/eval/run")
                        .header("Authorization", "Bearer token-group")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.evalScope").value("LOCAL_RULE_REGRESSION_H2"))
                .andExpect(jsonPath("$.data.overallPassRate").value(100.0))
                .andExpect(jsonPath("$.data.securityInterceptRate").value(100.0));
    }

    @Test
    @DisplayName("HTTP 传入非法日期范围 => 返回 400")
    void shouldReturn400WhenDateRangeInvalid() throws Exception {
        mockMvc.perform(get("/api/orders/stats/count")
                        .header("Authorization", AUTH_M1001)
                        .param("startDate", "2026-11-30")
                        .param("endDate", "2026-11-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }
}
