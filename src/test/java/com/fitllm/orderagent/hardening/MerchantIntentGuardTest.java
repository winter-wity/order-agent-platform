package com.fitllm.orderagent.hardening;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitllm.orderagent.agent.AgentBudgetGuard;
import com.fitllm.orderagent.agent.ChatBiAgentService;
import com.fitllm.orderagent.agent.ProductAnalysisAgent;
import com.fitllm.orderagent.agent.ToolChatClient;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.service.ProductAnalyticsService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class MerchantIntentGuardTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ChatBiAgentService chatBiAgentService;
    @Autowired ProductAnalyticsService productAnalyticsService;
    @Autowired AgentBudgetGuard budgetGuard;

    @AfterEach
    void tearDown() {
        MerchantContextHolder.clear();
    }

    private JsonNode ask(String token, long merchantId, String conversationId, String question) throws Exception {
        var body = json.createObjectNode().put("question", question);
        if (conversationId != null) {
            body.put("conversationId", conversationId);
        }
        var response = mvc.perform(post("/api/chatbi/ask")
                        .contentType("application/json")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Merchant-Id", merchantId)
                        .content(json.writeValueAsBytes(body)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    @Test
    @DisplayName("跨商户意图-1：商户 1001 提问“商户 1002 有多少笔订单？” => 预检直接 REFUSED，绝不用 1001 数据张冠李戴")
    void shouldRefuseCrossMerchantOrderCountForSingleTenantUser() throws Exception {
        JsonNode data = ask("token-m1001", 1001L, null, "商户 1002 有多少笔订单？");
        assertFalse(data.path("success").asBoolean());
        assertEquals("REFUSED", data.path("routeType").asText());
        assertEquals("MERCHANT_INTENT_PREFLIGHT", data.path("engineMode").asText());
        assertEquals("none", data.path("toolName").asText());
        assertTrue(data.path("answer").asText().contains("没有权限访问商户 1002"));
        assertTrue(data.path("toolInvocations").isEmpty());
    }

    @Test
    @DisplayName("跨商户意图-2：按店名（轻奢家居优选店）或全平台口径（所有商户）探测 => 同样拦截 REFUSED")
    void shouldRefuseStoreNameAndGlobalMerchantScope() throws Exception {
        JsonNode byName = ask("token-m1001", 1001L, null, "轻奢家居优选店2026年11月销售额多少？");
        assertFalse(byName.path("success").asBoolean());
        assertEquals("REFUSED", byName.path("routeType").asText());
        assertTrue(byName.path("answer").asText().contains("1002"));

        JsonNode global = ask("token-m1001", 1001L, null, "所有商户2026年11月一共有多少订单？");
        assertFalse(global.path("success").asBoolean());
        assertEquals("REFUSED", global.path("routeType").asText());
        assertTrue(global.path("answer").asText().contains("不支持跨商户"));
    }

    @Test
    @DisplayName("跨商户意图-3：拥有双店权限的 group_analyst 当前在 1001 上下文问 1002 => 阻止误答并提示切换商户")
    void shouldRefuseContextMismatchForMultiMerchantAdmin() throws Exception {
        JsonNode data = ask("token-group", 1001L, null, "商户 1002 有多少笔订单？");
        assertFalse(data.path("success").asBoolean());
        assertEquals("REFUSED", data.path("routeType").asText());
        assertTrue(data.path("answer").asText().contains("请先切换当前商户为 1002"));
    }

    @Test
    @DisplayName("跨商户意图-4：商户 1001 提问自己或写“当前商户2026年11月” => 正常放行不误杀")
    void shouldAllowExplicitMentionOfOwnMerchant() throws Exception {
        JsonNode data = ask("token-m1001", 1001L, null, "商户 1001 在 2026年11月有多少待发货订单？");
        assertTrue(data.path("success").asBoolean());
        assertEquals("TOOL", data.path("routeType").asText());
        assertTrue(data.path("answer").asText().contains("3 笔"));

        JsonNode withDate = ask("token-m1001", 1001L, null, "当前商户2026年11月有多少待发货订单？");
        assertTrue(withDate.path("success").asBoolean());
        assertEquals("TOOL", withDate.path("routeType").asText());
        assertTrue(withDate.path("answer").asText().contains("3 笔"));
    }

    @Test
    @DisplayName("跨商户意图-5：多轮会话与归因分析路径夹带商户 1002 => 同样拦截且不破坏原会话历史")
    void shouldRefuseCrossMerchantInSalesAttributionAndConversation() throws Exception {
        String sessionId = "conv-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode first = ask("token-m1001", 1001L, sessionId, "2026年11月各品类销售额");
        assertTrue(first.path("success").asBoolean());
        assertTrue(first.path("answer").asText().contains("4378.00"));

        JsonNode refused = ask("token-m1001", 1001L, sessionId, "为什么商户 1002 在 2026年11月销售额比10月下降了？");
        assertFalse(refused.path("success").asBoolean());
        assertEquals("REFUSED", refused.path("routeType").asText());

        // 原会话仍可继续沿用正常追问，不被越权提问污染
        JsonNode followUp = ask("token-m1001", 1001L, sessionId, "那 10 月呢？");
        assertTrue(followUp.path("success").asBoolean());
        assertTrue(followUp.path("answer").asText().contains("9154.00"));
    }

    @Test
    @DisplayName("跨商户意图-6：真实 LLM 模型链路（askWithChatModel）在预检即拦住 => 0 次模型调用、0 Token 消耗")
    void shouldBlockBeforeCallingLiveLlm() {
        MerchantContextHolder.setContext(1001L, "merchant_1001");
        AtomicInteger llmCalls = new AtomicInteger(0);
        ChatLanguageModel failIfCalled = new ChatLanguageModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                llmCalls.incrementAndGet();
                fail("跨商户提问应在预检层拦截，不应调用大模型");
                return null;
            }

            @Override
            @SuppressWarnings("deprecation")
            public Response<AiMessage> generate(java.util.List<ChatMessage> messages) {
                llmCalls.incrementAndGet();
                fail("跨商户提问应在预检层拦截，不应调用大模型");
                return null;
            }
        };

        ChatBiResponse resp = chatBiAgentService.askWithChatModel("商户 1002 有多少笔订单？", failIfCalled);
        assertFalse(resp.isSuccess());
        assertEquals("REFUSED", resp.getRouteType());
        assertEquals("MERCHANT_INTENT_PREFLIGHT", resp.getEngineMode());
        assertEquals(0, llmCalls.get());
        assertEquals(0, resp.getTotalTokens());
    }

    @Test
    @DisplayName("跨商户意图-7：商品分析 ReAct Agent（ProductAnalysisAgent）同样在调用模型前拦截跨商户提问")
    void shouldBlockCrossMerchantInProductAnalysisAgent() {
        MerchantContextHolder.setContext(1001L, "merchant_1001");
        AtomicInteger llmCalls = new AtomicInteger(0);
        ToolChatClient failIfCalled = (messages, tools) -> {
            llmCalls.incrementAndGet();
            fail("跨商户提问应在调用模型前拦截");
            return null;
        };

        ProductAnalysisAgent agent = new ProductAnalysisAgent(failIfCalled, productAnalyticsService, json, budgetGuard);
        ProductAnalysisAgent.AgentAnswer answer = agent.ask("帮我查商户 1002 销量下降最多的商品");
        assertTrue(answer.answer().contains("没有权限访问商户 1002"));
        assertTrue(answer.toolCalls().isEmpty());
        assertEquals(0, llmCalls.get());
    }
}
