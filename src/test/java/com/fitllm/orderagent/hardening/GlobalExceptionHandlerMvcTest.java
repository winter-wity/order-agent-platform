package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.common.ConflictException;
import com.fitllm.orderagent.service.OrderWriteService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 真实 Spring MVC 异常解析链验证（走 DispatcherServlet + Interceptor + @RestControllerAdvice）：
 * 若删掉 GlobalExceptionHandler 中的 @ExceptionHandler(ConflictException.class) 或还原 500 报错拼接，
 * 本测试将立刻变红，杜绝“直接调用 handler 方法”的自证测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
class GlobalExceptionHandlerMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private OrderWriteService orderWriteService;

    @Test
    @DisplayName("MVC 异常链-1：POST /api/orders/create 抛出 ConflictException => 经 Spring MVC 返回真实 HTTP 409")
    void shouldMapConflictExceptionToHttp409ThroughMvcDispatcher() throws Exception {
        when(orderWriteService.createOrder(any()))
                .thenThrow(new ConflictException("检测到并发重复下单请求（幂等键冲突），请稍后重试：idem-dup"));

        mockMvc.perform(post("/api/orders/create")
                        .header("Authorization", "Bearer token-m1001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotencyKey\":\"idem-dup\",\"productId\":101,\"quantity\":1,\"memberUsername\":\"alice\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(containsString("幂等键冲突")));
    }

    @Test
    @DisplayName("MVC 异常链-2：底层抛出含 SQL 表名的未捕获异常 => 经 Spring MVC 返回脱敏 500，不泄露内部信息")
    void shouldSanitizeUnexpected500ThroughMvcDispatcher() throws Exception {
        when(orderWriteService.createOrder(any()))
                .thenThrow(new RuntimeException("SQLSyntaxErrorException: table secret_internal_ledger_tbl not found"));

        mockMvc.perform(post("/api/orders/create")
                        .header("Authorization", "Bearer token-m1001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotencyKey\":\"idem-err\",\"productId\":101,\"quantity\":1,\"memberUsername\":\"alice\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value(not(containsString("secret_internal_ledger_tbl"))))
                .andExpect(jsonPath("$.message").value(not(containsString("SQLSyntaxErrorException"))));
    }
}
