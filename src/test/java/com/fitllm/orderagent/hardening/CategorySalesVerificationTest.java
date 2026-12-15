package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.agent.ChatBiAgentService;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.security.MerchantContextHolder;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayDeque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 「按月份、按品类统计销售额」三类验收测试 + 真实 LangChain4j 工具链路测试（5 项）：
 * 1. 同问法换月份（11月 vs 10月 vs 12月）结果随数据精确变化，且预览 SQL 含完整日期条件可复算
 * 2. 模糊时间（「去年双十一」）主动返回 CLARIFY 请用户澄清，绝不输出全时段错数
 * 3. 换授权商户（商户 1002）只查该商户的品类数据（家居照明 / 家纺床品），绝不串商户 1001
 * 4. HTTP REST 接口权限与数据核对
 * 5. LangChain4j AiServices 反射调用 categorySales @Tool 闭环验证
 */
@SpringBootTest
@AutoConfigureMockMvc
class CategorySalesVerificationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ChatBiAgentService chatBiAgentService;

    @BeforeEach
    void setUp() {
        MerchantContextHolder.setContext(1001L, "m1001");
    }

    @AfterEach
    void tearDown() {
        MerchantContextHolder.clear();
    }

    @Test
    @DisplayName("品类验收-1：同问法切换 11月 / 10月 / 12月 => 结果随月份精确变化，预览 SQL 含完整日期范围可复算")
    void shouldChangeCategorySalesAccuratelyAcrossMonthsAndExposeReproducibleSql() {
        // 2026年11月（商户 1001 有效订单 ID 1,2,3,5,6 => 22件，4378.00元；排除已删除 ID 4 的 100 件与 12 月 ID 7 的 100 件）
        ChatBiResponse nov = chatBiAgentService.ask("2026年11月各品类销售额是多少？");
        assertTrue(nov.isSuccess());
        assertEquals("TOOL", nov.getRouteType());
        assertEquals("categorySales", nov.getToolName());
        assertEquals("OmsOrderMapper.selectCategorySales", nov.getMapperId());
        assertTrue(nov.isSqlIsPreview());
        assertTrue(nov.getToolArgs().contains("2026-11-01"));
        assertTrue(nov.getToolArgs().contains("2026-11-30"));
        assertTrue(nov.getExecutedSql().contains("o.create_time >= '2026-11-01T00:00'"));
        assertTrue(nov.getExecutedSql().contains("o.create_time < '2026-12-01T00:00'"));
        assertTrue(nov.getAnswer().contains("22 件"));
        assertTrue(nov.getAnswer().contains("4378.00"));

        // 2026年10月（商户 1001 有效订单 ID 8 => 20+12+10+4 = 46件，9154.00元）
        ChatBiResponse oct = chatBiAgentService.ask("2026年10月各品类销售额是多少？");
        assertTrue(oct.isSuccess());
        assertTrue(oct.getToolArgs().contains("2026-10-01"));
        assertTrue(oct.getToolArgs().contains("2026-10-31"));
        assertTrue(oct.getExecutedSql().contains("o.create_time >= '2026-10-01T00:00'"));
        assertTrue(oct.getExecutedSql().contains("o.create_time < '2026-11-01T00:00'"));
        assertTrue(oct.getAnswer().contains("46 件"));
        assertTrue(oct.getAnswer().contains("9154.00"));

        // 2026年12月（商户 1001 有效订单 ID 7 => 100件，19900.00元）
        ChatBiResponse dec = chatBiAgentService.ask("2026年12月各品类销售额是多少？");
        assertTrue(dec.isSuccess());
        assertTrue(dec.getAnswer().contains("100 件"));
        assertTrue(dec.getAnswer().contains("19900.00"));
    }

    @Test
    @DisplayName("品类验收-2：模糊时间「去年双十一各品类销售额」=> 必须返回 CLARIFY 请用户澄清，绝不瞎算")
    void shouldClarifyWhenCategorySalesUsesFuzzyDateExpression() {
        ChatBiResponse fuzzy = chatBiAgentService.ask("去年双十一各品类销售额是多少？");
        assertFalse(fuzzy.isSuccess());
        assertEquals("CLARIFY", fuzzy.getRouteType());
        assertEquals("none", fuzzy.getToolName());
    }

    @Test
    @DisplayName("品类验收-3：切换到商户 1002 问同一问题 => 仅查到家居照明(840.00)与家纺床品(720.00)，10月返回0件")
    void shouldIsolateCategorySalesForMerchant1002() {
        MerchantContextHolder.setContext(1002L, "m1002");

        ChatBiResponse nov1002 = chatBiAgentService.ask("2026年11月各品类销售额是多少？");
        assertTrue(nov1002.isSuccess());
        assertEquals(1002L, nov1002.getMerchantId());
        assertEquals(2, nov1002.getTableRows().size());
        assertEquals("家居照明", nov1002.getTableRows().get(0).get("categoryName"));
        assertEquals("840.00", String.valueOf(nov1002.getTableRows().get(0).get("totalSalesAmount")));
        assertEquals("家纺床品", nov1002.getTableRows().get(1).get("categoryName"));
        assertEquals("720.00", String.valueOf(nov1002.getTableRows().get(1).get("totalSalesAmount")));
        assertTrue(nov1002.getAnswer().contains("1560.00"));

        // 商户 1002 在 2026 年 10 月无订单，绝不串商户 1001 的 10 月数据
        ChatBiResponse oct1002 = chatBiAgentService.ask("2026年10月各品类销售额是多少？");
        assertTrue(oct1002.isSuccess());
        assertTrue(oct1002.getTableRows().isEmpty());
        assertTrue(oct1002.getAnswer().contains("0 件"));
    }

    @Test
    @DisplayName("品类验收-4：HTTP GET /api/orders/stats/category-sales 权限校验与精确口径返回")
    void shouldExposeAuthorizedCategorySalesEndpoint() throws Exception {
        mockMvc.perform(get("/api/orders/stats/category-sales")
                        .param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-30"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/orders/stats/category-sales")
                        .header("Authorization", "Bearer token-m1002")
                        .param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.merchantId").value(1002))
                .andExpect(jsonPath("$.data.totalQuantity").value(4))
                .andExpect(jsonPath("$.data.totalSalesAmount").value(1560.0))
                .andExpect(jsonPath("$.data.items.length()").value(2));
    }

    @Test
    @DisplayName("品类验收-5：LangChain4j AiServices 反射调用 categorySales @Tool => 完整传递日期参数并回传真实金额")
    void shouldInvokeCategorySalesToolViaLangChain4jWithExactDateParameters() {
        ToolExecutionRequest req = ToolExecutionRequest.builder()
                .id("cat_1")
                .name("categorySales")
                .arguments("{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\",\"excludeDeleted\":true}")
                .build();
        StubModel model = new StubModel(
                ChatResponse.builder().aiMessage(AiMessage.from(req)).tokenUsage(new TokenUsage(280, 40)).build(),
                ChatResponse.builder().aiMessage(AiMessage.from("2026年11月数码外设品类共售出22件，估算销售额4378.00元。"))
                        .tokenUsage(new TokenUsage(420, 60)).build()
        );

        ChatBiResponse resp = chatBiAgentService.askWithChatModel("2026年11月各品类销售额是多少？", model);

        assertTrue(resp.isSuccess());
        assertEquals("LLM_TOOL_CALLED", resp.getRouteType());
        assertEquals("categorySales", resp.getToolName());
        assertEquals("OmsOrderMapper.selectCategorySales", resp.getMapperId());
        assertTrue(resp.getToolArgs().contains("2026-11-01"));
        assertTrue(resp.getToolArgs().contains("2026-11-30"));
        assertTrue(model.lastRequestContains("4378.00"));
        assertEquals(800, resp.getTotalTokens());
    }

    static class StubModel implements ChatLanguageModel {
        private final ArrayDeque<ChatResponse> queue = new ArrayDeque<>();
        private String lastRequest = "";

        StubModel(ChatResponse... responses) {
            queue.addAll(List.of(responses));
        }

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            lastRequest = chatRequest.messages().toString();
            return queue.removeFirst();
        }

        @Override
        @SuppressWarnings("deprecation")
        public Response<AiMessage> generate(List<ChatMessage> messages) {
            lastRequest = messages.toString();
            ChatResponse next = queue.removeFirst();
            return Response.from(next.aiMessage(), next.tokenUsage());
        }

        boolean lastRequestContains(String text) {
            return lastRequest.contains(text);
        }
    }
}
