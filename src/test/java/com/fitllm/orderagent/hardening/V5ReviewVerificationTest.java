package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.agent.ChatBiAgentService;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.security.AuthTokenService;
import com.fitllm.orderagent.security.ForbiddenException;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.security.SqlSecurityException;
import com.fitllm.orderagent.security.SqlSecurityGuard;
import com.fitllm.orderagent.security.UnauthorizedException;
import com.fitllm.orderagent.service.SafeSqlQueryService;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayDeque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V5 专项回归验证测试（逐条闭环最新 6 项 P1/P2 Review 意见）：
 * 1. 演示登录口令校验 & 非 demo 环境禁用演示登录和固定测试令牌
 * 2. 普通单店商户调用 /api/chatbi/eval/run 直接返回 403 越权拒绝
 * 3. 跨年日期精确解析（2025年11月 -> 0 笔）& 模糊时间/无法识别问法返回 CLARIFY 绝不瞎答
 * 4. 固定工具审计记录包含完整日期条件且明确标识为查询预览（sqlIsPreview=true）
 * 5. LEFT JOIN 右表租户过滤注入 ON 子句，保留零销量商品（键盘 id=105, qty=0），且拒绝 RIGHT JOIN
 * 6. 真实 LangChain4j AiServices + @Tool 工具调用事件采集（严格区分 LLM_TOOL_CALLED vs LLM_DIRECT_ANSWER vs 失败）
 */
@SpringBootTest
@AutoConfigureMockMvc
class V5ReviewVerificationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ChatBiAgentService chatBiAgentService;

    @Autowired
    private SqlSecurityGuard sqlSecurityGuard;

    @Autowired
    private SafeSqlQueryService safeSqlQueryService;

    @BeforeEach
    void setUp() {
        MerchantContextHolder.setContext(1001L, "test-m1001");
    }

    @AfterEach
    void tearDown() {
        MerchantContextHolder.clear();
    }

    @Test
    @DisplayName("V5-P1-1：演示登录必须校验口令，且非 demo 环境自动禁用登录并清空固定测试令牌")
    void shouldValidateDemoPasswordAndDisableInNonDemoEnv() throws Exception {
        // 缺少口令或错误口令 => 401
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"merchant_1001\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized());

        // 正确口令 => 200 签发令牌
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"merchant_1001\",\"password\":\"demo1001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.evalAdmin").value(false));

        // 构造非 demo 环境实例（demoAuthEnabled=false）：禁用登录且不注册固定令牌
        AuthTokenService prodAuth = new AuthTokenService(false);
        assertThrows(ForbiddenException.class, () -> prodAuth.issueDemoToken("merchant_1001", "demo1001"));
        assertThrows(UnauthorizedException.class, () -> prodAuth.verifyToken("token-m1001"));
    }

    @Test
    @DisplayName("V5-P1-2：普通单店商户（merchant_1001）禁止触发跨商户评测接口 => 返回 403 Forbidden")
    void shouldForbidOrdinaryMerchantFromRunningCrossMerchantEval() throws Exception {
        mockMvc.perform(post("/api/chatbi/eval/run")
                        .header("Authorization", "Bearer token-m1001")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    @DisplayName("V5-P1-3：跨年查询 2025年11月 精确返回 0 笔；模糊时间与陌生问法返回 CLARIFY 绝不瞎答")
    void shouldParseExplicitYearAndClarifyAmbiguousOrUnknownQuestions() {
        ChatBiResponse crossYear = chatBiAgentService.ask("2025年11月有多少待发货订单？");
        assertTrue(crossYear.isSuccess());
        assertTrue(crossYear.getToolArgs().contains("2025-11-01"));
        assertTrue(crossYear.getToolArgs().contains("2025-11-30"));
        assertTrue(crossYear.getAnswer().contains("0 笔"), "2025年11月不应误查2026年数据，实际：" + crossYear.getAnswer());

        ChatBiResponse fuzzyDate = chatBiAgentService.ask("去年双十一有多少待发货订单？");
        assertFalse(fuzzyDate.isSuccess());
        assertEquals("CLARIFY", fuzzyDate.getRouteType());

        ChatBiResponse unknownIntent = chatBiAgentService.ask("帮我算一下今年毛利率和净利率");
        assertFalse(unknownIntent.isSuccess());
        assertEquals("CLARIFY", unknownIntent.getRouteType());
    }

    @Test
    @DisplayName("V5-P2-1：趋势与热销商品预览 SQL 完整包含实际生效日期范围，并显式标记 sqlIsPreview=true")
    void shouldIncludeDateConditionsInPreviewSqlAndMarkAsPreview() {
        ChatBiResponse trend = chatBiAgentService.ask("给我看2026年11月每天的订单趋势");
        assertTrue(trend.isSuccess());
        assertTrue(trend.isSqlIsPreview());
        assertEquals("OmsOrderMapper.selectDailyTrend", trend.getMapperId());
        assertTrue(trend.getExecutedSql().contains("create_time >= '2026-11-01T00:00'"));
        assertTrue(trend.getExecutedSql().contains("create_time < '2026-12-01T00:00'"));

        ChatBiResponse top = chatBiAgentService.ask("2026年11月最热销的前3个商品");
        assertTrue(top.isSuccess());
        assertTrue(top.isSqlIsPreview());
        assertEquals("OmsOrderMapper.selectTopProducts", top.getMapperId());
        assertTrue(top.getExecutedSql().contains("o.create_time >= '2026-11-01T00:00'"));
        assertTrue(top.getExecutedSql().contains("o.create_time < '2026-12-01T00:00'"));
    }

    @Test
    @DisplayName("V5-P2-2：LEFT JOIN 外连接保真 => 右表租户过滤进 ON 子句，保留零销量商品「键盘」(id=105) 且拒绝 RIGHT JOIN")
    void shouldPreserveZeroSalesProductsInLeftJoinAndRejectRightJoin() {
        String leftJoinSql = "SELECT p.id, p.name, COALESCE(SUM(i.product_quantity), 0) AS qty "
                + "FROM pms_product p "
                + "LEFT JOIN oms_order_item i ON p.id = i.product_id AND i.order_id IN (1, 2, 3, 5, 6) "
                + "GROUP BY p.id, p.name ORDER BY p.id ASC";

        SafeSqlQueryService.SafeSqlExecutionResult res = safeSqlQueryService.executeSafeSql(leftJoinSql);

        // 右表 i.merchant_id = 1001 必须在 LEFT JOIN 的 ON 子句中，而不是 WHERE 中！
        int onIdx = res.rewrittenSql().toUpperCase().indexOf(" ON ");
        int whereIdx = res.rewrittenSql().toUpperCase().indexOf(" WHERE ");
        int rightTenantIdx = res.rewrittenSql().indexOf("i.merchant_id = 1001");
        assertTrue(onIdx > 0 && whereIdx > onIdx && rightTenantIdx > onIdx && rightTenantIdx < whereIdx,
                "右表过滤应位于 ON 与 WHERE 之间，实际 SQL：" + res.rewrittenSql());

        // 商户 1001 全部 5 个商品必须都在，且 11 月零销量商品「键盘」(id=105) 保留且 qty=0
        assertEquals(5, res.rows().size());
        assertTrue(res.rows().stream().anyMatch(r ->
                "105".equals(String.valueOf(r.get("id"))) && "0".equals(String.valueOf(r.get("qty")))));
        // 严禁出现商户 1002 的商品 201/202
        assertTrue(res.rows().stream().noneMatch(r -> "201".equals(String.valueOf(r.get("id")))));

        // 显式拒绝 RIGHT JOIN
        SqlSecurityException ex = assertThrows(SqlSecurityException.class,
                () -> sqlSecurityGuard.validateAndRewrite(
                        "SELECT p.id FROM pms_product p RIGHT JOIN oms_order_item i ON p.id = i.product_id", 1001L));
        assertEquals("UNSUPPORTED_JOIN_TYPE", ex.getViolationCode());
    }

    @Test
    @DisplayName("V5-P2-3：真实 LangChain4j AiServices 工具事件采集 => 严格区分 LLM_TOOL_CALLED 与 LLM_DIRECT_ANSWER")
    void shouldCaptureRealLangChain4jToolInvocationsAndDistinguishDirectAnswer() {
        // 场景 A：模型真实触发 ToolExecutionRequest -> LangChain4j 反射执行 OrderAnalyticsTools.@Tool 查库 -> 回传结果生成回答
        ToolExecutionRequest toolReq = ToolExecutionRequest.builder()
                .id("call_1")
                .name("countAndSumOrders")
                .arguments("{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\",\"status\":1,\"excludeDeleted\":true}")
                .build();
        ScriptedLangChain4jModel toolCallingModel = new ScriptedLangChain4jModel(
                AiMessage.from(toolReq),
                AiMessage.from("共有 9999 笔待发货订单。")
        );

        ChatBiResponse toolResp = chatBiAgentService.askWithChatModel("帮我查2026年11月待发货订单数", toolCallingModel);
        assertTrue(toolResp.isSuccess());
        assertEquals("LLM_TOOL_CALLED", toolResp.getRouteType());
        assertEquals("countAndSumOrders", toolResp.getToolName());
        assertNotNull(toolResp.getToolInvocations());
        assertEquals(1, toolResp.getToolInvocations().size());
        assertTrue(toolResp.getToolInvocations().get(0).success());
        assertTrue(toolResp.getAnswer().contains("3 笔"));
        assertFalse(toolResp.getAnswer().contains("9999"));
        var missing = chatBiAgentService.askWithChatModel("11月待发货订单数",
                new ScriptedLangChain4jModel(AiMessage.from("有9999笔")));
        var mismatch = chatBiAgentService.askWithChatModel("11月已完成订单数",
                new ScriptedLangChain4jModel(AiMessage.from(toolReq),AiMessage.from("有9999笔")));
        for (var invalid : List.of(missing, mismatch)) {
            assertFalse(invalid.isSuccess());
            assertEquals("UNVERIFIED",invalid.getRouteType());
            assertFalse(invalid.getAnswer().contains("9999"));
        }
        assertTrue(toolCallingModel.lastRequestContains("877.00"), "工具查出的真实数据库结果应回传给大模型");

        // 场景 B：模型未调任何工具直接嘴上回复 -> 诚实标记 LLM_DIRECT_ANSWER（绝不伪标为 TOOL！）
        ScriptedLangChain4jModel directReplyModel = new ScriptedLangChain4jModel(
                AiMessage.from("你好，我是运营分析助手，请告诉我需要查询的月份和订单状态。")
        );
        ChatBiResponse directResp = chatBiAgentService.askWithChatModel("你好，你是谁？", directReplyModel);
        assertTrue(directResp.isSuccess());
        assertEquals("LLM_DIRECT_ANSWER", directResp.getRouteType());
        assertEquals("none", directResp.getToolName());
        assertTrue(directResp.getToolInvocations().isEmpty());
    }

    /** 最小可控 LangChain4j ChatLanguageModel 桩，用于离线验证真实 AiServices 工具反射与事件采集链路 */
    static class ScriptedLangChain4jModel implements ChatLanguageModel {
        private final ArrayDeque<AiMessage> replies = new ArrayDeque<>();
        private String lastSerializedMessages = "";

        ScriptedLangChain4jModel(AiMessage... messages) {
            replies.addAll(List.of(messages));
        }

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            lastSerializedMessages = chatRequest.messages().toString();
            AiMessage next = replies.removeFirst();
            return ChatResponse.builder().aiMessage(next).build();
        }

        @Override
        public Response<AiMessage> generate(List<ChatMessage> messages) {
            lastSerializedMessages = messages.toString();
            return Response.from(replies.removeFirst());
        }

        boolean lastRequestContains(String needle) {
            return lastSerializedMessages.contains(needle);
        }
    }
}
