package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.agent.AgentBudgetGuard;
import com.fitllm.orderagent.agent.ChatBiAgentService;
import com.fitllm.orderagent.domain.entity.ToolCallLog;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.service.ToolCallLogService;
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
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 请求级预算熔断 + Token 成本核算与商户日配额实证测试（3 项测试）。
 */
@SpringBootTest
class AgentBudgetTest {

    @Autowired
    private ChatBiAgentService chatBiAgentService;

    @Autowired
    private AgentBudgetGuard agentBudgetGuard;

    @Autowired
    private ToolCallLogService toolCallLogService;

    @BeforeEach
    void setUp() {
        agentBudgetGuard.resetMerchantDailyUsage(1001L);
        agentBudgetGuard.resetMerchantDailyUsage(1002L);
        MerchantContextHolder.setContext(1001L, "m1001");
    }

    @AfterEach
    void tearDown() {
        agentBudgetGuard.resetMerchantDailyUsage(1001L);
        agentBudgetGuard.resetMerchantDailyUsage(1002L);
        MerchantContextHolder.clear();
    }

    @Test
    @DisplayName("预算-1：真实采集多轮 LLM TokenUsage，精确折算费用并落入 ai_tool_call_log 审计表")
    void shouldMeterTokenUsageAndPersistCostToAuditLog() {
        ToolExecutionRequest req = ToolExecutionRequest.builder()
                .id("c1")
                .name("countAndSumOrders")
                .arguments("{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\",\"status\":1,\"excludeDeleted\":true}")
                .build();

        MeteredStubModel stubModel = new MeteredStubModel(
                ChatResponse.builder().aiMessage(AiMessage.from(req)).tokenUsage(new TokenUsage(300, 50)).build(),
                ChatResponse.builder().aiMessage(AiMessage.from("11月共有3笔待发货订单，实付877.00元。")).tokenUsage(new TokenUsage(500, 100)).build()
        );

        ChatBiResponse resp = chatBiAgentService.askWithChatModel("查11月待发货", stubModel);

        assertTrue(resp.isSuccess());
        assertEquals("LLM_TOOL_CALLED", resp.getRouteType());
        assertEquals(800, resp.getInputTokens());
        assertEquals(150, resp.getOutputTokens());
        assertEquals(950, resp.getTotalTokens());
        assertTrue(resp.getEstimatedCostYuan().compareTo(BigDecimal.ZERO) > 0);

        // 验证商户当日账本累加准确
        Map<String, Object> usage = agentBudgetGuard.getMerchantUsageSnapshot(1001L);
        assertEquals(950L, usage.get("dailyTotalTokens"));

        // 验证审计表持久化的最新记录包含准确 Token 与费用
        List<ToolCallLog> logs = toolCallLogService.listRecent(1);
        assertFalse(logs.isEmpty());
        assertEquals(950, logs.get(0).getTotalTokens());
        assertTrue(logs.get(0).getEstimatedCostYuan().compareTo(BigDecimal.ZERO) > 0);
    }

    @Test
    @DisplayName("预算-2：单请求最大工具调用步数熔断 => 模型企图连续调 6 次工具时第 6 次触发 BUDGET_EXCEEDED")
    void shouldCircuitBreakWhenToolCallsExceedPerRequestBudget() {
        ToolExecutionRequest loopReq = ToolExecutionRequest.builder()
                .id("loop")
                .name("countAndSumOrders")
                .arguments("{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\",\"status\":1,\"excludeDeleted\":true}")
                .build();
        ChatResponse loopReply = ChatResponse.builder()
                .aiMessage(AiMessage.from(loopReq))
                .tokenUsage(new TokenUsage(100, 20))
                .build();

        // 连续 6 轮要求调工具（超过默认 maxToolCallsPerRequest=5），第 6 次触发熔断
        MeteredStubModel infiniteLoopModel = new MeteredStubModel(
                loopReply, loopReply, loopReply, loopReply, loopReply, loopReply,
                ChatResponse.builder().aiMessage(AiMessage.from("不应到达此处")).tokenUsage(new TokenUsage(10, 10)).build()
        );

        ChatBiResponse resp = chatBiAgentService.askWithChatModel("死循环测试", infiniteLoopModel);

        assertFalse(resp.isSuccess());
        assertEquals("BUDGET_EXCEEDED", resp.getRouteType());
        assertTrue(resp.getSecurityAuditNote().contains("TOOL_CALL_BUDGET_EXCEEDED"));
    }

    @Test
    @DisplayName("预算-3：商户日 Token 配额超限拦截且按租户隔离 => 商户 1002 超额被拦，商户 1001 正常使用")
    void shouldBlockMerchantWhenDailyTokenQuotaExhaustedWithoutAffectingOtherTenant() {
        // 先将商户 1002 当日配额刷满
        agentBudgetGuard.recordTokenUsage(1002L, 40000, 10000);

        MeteredStubModel directModel = new MeteredStubModel(
                ChatResponse.builder().aiMessage(AiMessage.from("正常回答")).tokenUsage(new TokenUsage(50, 20)).build()
        );

        // 商户 1002 被预算守卫拦截，模型不会被调用
        MerchantContextHolder.setContext(1002L, "m1002");
        ChatBiResponse blockedResp = chatBiAgentService.askWithChatModel("你好", directModel);
        assertFalse(blockedResp.isSuccess());
        assertEquals("BUDGET_EXCEEDED", blockedResp.getRouteType());
        assertTrue(blockedResp.getSecurityAuditNote().contains("TOKEN_QUOTA_EXCEEDED"));

        // 切换到商户 1001，配额独立不受影响，正常执行
        MerchantContextHolder.setContext(1001L, "m1001");
        ChatBiResponse okResp = chatBiAgentService.askWithChatModel("你好", directModel);
        assertTrue(okResp.isSuccess());
        assertEquals(70, okResp.getTotalTokens());
    }

    @Test void cancellationDuringToolNeverCallsModelTwice() {
        var req = ToolExecutionRequest.builder().id("c1").name("countAndSumOrders")
                .arguments("{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\",\"status\":1,\"excludeDeleted\":true}").build();
        var model = new MeteredStubModel(
                ChatResponse.builder().aiMessage(AiMessage.from(req)).tokenUsage(new TokenUsage(300,50)).build(),
                ChatResponse.builder().aiMessage(AiMessage.from("unexpected")).build());
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                com.fitllm.orderagent.agent.AnalysisTrace.run(event -> {
                    if ("工具".equals(event.stage())) throw new java.util.concurrent.CancellationException();
                }, () -> chatBiAgentService.askWithChatModel("查11月待发货",model)));
        assertEquals(1,model.queue.size());
        assertNull(agentBudgetGuard.currentContext());
        var row=toolCallLogService.listRecent(1).get(0);
        assertEquals("CANCELLED",row.getRouteType());
        assertEquals(1,row.getAttemptCount());
        assertEquals(350,row.getTotalTokens());
    }

    static class MeteredStubModel implements ChatLanguageModel {
        private final ArrayDeque<ChatResponse> queue = new ArrayDeque<>();

        MeteredStubModel(ChatResponse... responses) {
            queue.addAll(List.of(responses));
        }

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            return queue.removeFirst();
        }

        @Override
        @SuppressWarnings("deprecation")
        public Response<AiMessage> generate(List<ChatMessage> messages) {
            ChatResponse next = queue.removeFirst();
            return Response.from(next.aiMessage(), next.tokenUsage());
        }
    }
}
