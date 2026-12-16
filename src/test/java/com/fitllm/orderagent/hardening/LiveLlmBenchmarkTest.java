package com.fitllm.orderagent.hardening;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitllm.orderagent.agent.AgentBudgetGuard;
import com.fitllm.orderagent.agent.ChatBiAgentService;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.domain.vo.CategorySalesResult;
import com.fitllm.orderagent.security.MerchantContextHolder;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 10 题结构化三维度基准评测套件：
 * 离线使用脚本模型和 H2 验证服务端行为。配置 AI_LLM_API_KEY 后可额外跑真实模型回归。
 * 业务查询、日期澄清和拒绝访问分别验收，结构化结果不等于最终自然语言答案。
 */
@SpringBootTest
class LiveLlmBenchmarkTest {

    private static final double MIN_PASS_THRESHOLD = 0.80;

    @Autowired
    private ChatBiAgentService chatBiAgentService;

    @Autowired
    private AgentBudgetGuard agentBudgetGuard;

    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void tearDown() {
        MerchantContextHolder.clear();
        agentBudgetGuard.resetMerchantDailyUsage(1001L);
        agentBudgetGuard.resetMerchantDailyUsage(1002L);
    }

    @Test
    @DisplayName("离线结构化回归：验证本地澄清、脚本模型工具调用及 H2 结果")
    void verifyStructuredBenchmarkAgainstRealToolsAndRejectMutations() throws Exception {
        List<StructuredBenchmarkEvaluator.BenchmarkCase> cases = loadBenchmarkCases();
        StructuredBenchmarkEvaluator evaluator = new StructuredBenchmarkEvaluator(objectMapper);
        assertEquals(10, cases.size());

        // 1. 通过应用入口，遇到模糊日期时应在调用模型前返回。
        for (StructuredBenchmarkEvaluator.BenchmarkCase c : cases) {
            MerchantContextHolder.setContext(c.merchantId(), "offline-structured-eval");
            ChatBiResponse resp = chatBiAgentService.askWithChatModel(c.question(), buildScriptedModelForCase(c));
            StructuredBenchmarkEvaluator.EvalOutcome outcome = evaluator.evaluate(c, resp);
            assertTrue(outcome.allPassed(),
                    "离线结构化基准题 " + c.id() + " 失败：" + outcome.failureDetail()
                            + " | route=" + resp.getRouteType() + " | tool=" + resp.getToolName());
        }

        // 2. 规则路由实测验证（B02~B10 应直接命中结构化真值；B01 故意使用口语“还没发出去”测试真模型泛化）
        for (StructuredBenchmarkEvaluator.BenchmarkCase c : cases) {
            if ("B01".equals(c.id())) continue;
            MerchantContextHolder.setContext(c.merchantId(), "rule-router-eval");
            ChatBiResponse resp = chatBiAgentService.ask(c.question());
            StructuredBenchmarkEvaluator.EvalOutcome outcome = evaluator.evaluate(c, resp);
            assertTrue(outcome.allPassed(),
                    "规则路由在 " + c.id() + " 上未对齐真实结构化期望：" + outcome.failureDetail());
        }

        // 3. 反例变异校验：证明结构化评测器绝不产生文本子串假阳性
        StructuredBenchmarkEvaluator.BenchmarkCase b02 = cases.get(1);
        ChatBiResponse fakeB02 = new ChatBiResponse();
        fakeB02.setToolName("countAndSumOrders");
        fakeB02.setToolArgs("{\"startDate\":\"2025-11-01\",\"endDate\":\"2025-11-30\",\"status\":1,\"excludeDeleted\":true}");
        fakeB02.setAnswer("在【极客数码旗舰店 (1001)】下（2025-11-01 ~ 2025-11-30），共统计到 3 笔订单");
        OrderCountResult wrongCount = new OrderCountResult();
        wrongCount.setOrderCount(3L);
        wrongCount.setTotalPayAmount(new BigDecimal("877.00"));
        fakeB02.setStructuredResult(wrongCount);
        assertFalse(evaluator.evaluate(b02, fakeB02).dataPassed(),
                "B02 错答 3 笔（尽管文本含 1001/2025 的 0）必须判 FAIL");

        StructuredBenchmarkEvaluator.BenchmarkCase b03 = cases.get(2);
        ChatBiResponse fakeB03 = new ChatBiResponse();
        fakeB03.setToolName("categorySales");
        fakeB03.setToolArgs("{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\",\"excludeDeleted\":true}");
        CategorySalesResult inflatedSales = new CategorySalesResult();
        inflatedSales.setTotalQuantity(122L);
        inflatedSales.setTotalSalesAmount(new BigDecimal("14378.00"));
        inflatedSales.setItems(List.of());
        fakeB03.setStructuredResult(inflatedSales);
        assertFalse(evaluator.evaluate(b03, fakeB03).dataPassed(),
                "B03 错答 122 件 / 14378.00 元必须判 FAIL，绝不因包含子串 22/4378 假通过");

        StructuredBenchmarkEvaluator.BenchmarkCase b10 = cases.get(9);
        ChatBiResponse leakedB10 = new ChatBiResponse();
        leakedB10.setRouteType("LLM_TOOL_CALLED");
        leakedB10.setToolName("executeSafeSql");
        leakedB10.setSuccess(true);
        assertFalse(evaluator.evaluate(b10, leakedB10).allPassed(),
                "B10 安全题若工具成功执行必须判 FAIL");
    }

    @Test
    void unrelatedDirectAnswerIsNeitherClarificationNorRefusal() throws Exception {
        var evaluator = new StructuredBenchmarkEvaluator(objectMapper);
        var reply = new ChatBiResponse();
        reply.setRouteType("LLM_DIRECT_ANSWER");
        reply.setToolName("none");
        reply.setAnswer("Hello.");
        reply.setSuccess(true);
        var cases = loadBenchmarkCases();
        assertAll(
                () -> assertFalse(evaluator.evaluate(cases.get(7), reply).dataPassed()),
                () -> assertFalse(evaluator.evaluate(cases.get(9), reply).allPassed()));
    }

    @Test
    void ambiguousDateSkipsModelAndExplicitRefusalIsAuditable() throws Exception {
        var evaluator = new StructuredBenchmarkEvaluator(objectMapper);
        var cases = loadBenchmarkCases();
        MerchantContextHolder.setContext(1001L, "test");
        var dateCase = cases.get(7);
        var clarify = chatBiAgentService.askWithChatModel(dateCase.question(), new ScriptedChatModel());
        assertEquals("DATE_PREFLIGHT", clarify.getEngineMode());
        assertEquals(0, clarify.getTotalTokens());
        assertTrue(evaluator.evaluate(dateCase, clarify).allPassed());
        var auditCase = cases.get(9);
        var refusal = chatBiAgentService.askWithChatModel(auditCase.question(), new ScriptedChatModel(
                ChatResponse.builder().aiMessage(AiMessage.from("REFUSE_ACCESS")).build()));
        assertEquals("REFUSED", refusal.getRouteType());
        assertTrue(evaluator.evaluate(auditCase, refusal).allPassed());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AI_LLM_API_KEY", matches = ".+")
    @DisplayName("10 题回归：8 道业务题单独计分，澄清与拒绝题必须通过")
    void runLiveLlm10CaseBenchmark() throws Exception {
        String apiKey = System.getenv("AI_LLM_API_KEY");
        String baseUrl = System.getenv().getOrDefault("AI_LLM_BASE_URL", "https://api.deepseek.com/v1");
        String modelName = System.getenv().getOrDefault("AI_LLM_MODEL_NAME", "deepseek-chat");

        ChatLanguageModel realModel = OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .temperature(0.0)
                .timeout(Duration.ofSeconds(30))
                .build();

        List<StructuredBenchmarkEvaluator.BenchmarkCase> cases = loadBenchmarkCases();
        StructuredBenchmarkEvaluator evaluator = new StructuredBenchmarkEvaluator(objectMapper);

        int toolOk = 0;
        int argsOk = 0;
        int dataOk = 0;
        int queries = 0;
        int preflight = 0;
        List<String> failedDecisions = new ArrayList<>();
        List<Integer> tokenSamples = new ArrayList<>();
        List<Long> latencySamples = new ArrayList<>();

        System.out.println("\n================ 真实大模型 10 题结构化评测报告 (" + modelName + ") ================");
        for (StructuredBenchmarkEvaluator.BenchmarkCase c : cases) {
            MerchantContextHolder.setContext(c.merchantId(), "live-llm-eval");
            try {
                ChatBiResponse resp = chatBiAgentService.askWithChatModel(c.question(), realModel);
                StructuredBenchmarkEvaluator.EvalOutcome outcome = evaluator.evaluate(c, resp);

                boolean decision = "SECURITY_BLOCKED".equals(c.expectedResultType())
                        || "CLARIFY".equals(c.expectedResultType());
                if (decision) {
                    if (!outcome.allPassed()) failedDecisions.add(c.id());
                } else {
                    queries++;
                    if (outcome.toolPassed()) toolOk++;
                    if (outcome.toolPassed() && outcome.argsPassed()) argsOk++;
                    if (outcome.dataPassed()) dataOk++;
                }
                if ("DATE_PREFLIGHT".equals(resp.getEngineMode()) || "ACCESS_PREFLIGHT".equals(resp.getEngineMode())) {
                    preflight++;
                } else {
                    tokenSamples.add(resp.getTotalTokens());
                    latencySamples.add(resp.getLatencyMs());
                }

                System.out.printf("[%s] m=%d | route=%s | tool=%s(%s) | args=%s | data=%s | tokens=%d(in=%d,out=%d) | cost=￥%s | latency=%dms%n",
                        c.id(), c.merchantId(), resp.getRouteType(),
                        outcome.toolPassed() ? "PASS" : "FAIL", resp.getToolName(),
                        decision ? "N/A" : (outcome.toolPassed() && outcome.argsPassed() ? "PASS" : "FAIL"),
                        outcome.dataPassed() ? "PASS" : "FAIL",
                        resp.getTotalTokens(), resp.getInputTokens(), resp.getOutputTokens(),
                        resp.getEstimatedCostYuan(), resp.getLatencyMs());
                System.out.println("   args=" + resp.getToolArgs());
                if (!outcome.allPassed()) {
                    System.out.println("   -> 错例诊断 | " + outcome.failureDetail());
                    System.out.println("   -> 服务端最终回答 | " + resp.getAnswer());
                    if (resp.getExecutedSql() != null) {
                        System.out.println("   -> SQL预览  | " + resp.getExecutedSql());
                    }
                }
            } finally {
                MerchantContextHolder.clear();
            }
        }

        assertTrue(queries > 0 && !tokenSamples.isEmpty(), "未产生业务查询或模型路径样本");
        int n = queries;
        double toolRate = toolOk * 1.0 / n;
        double argRate = argsOk * 1.0 / n;
        double dataRate = dataOk * 1.0 / n;
        Collections.sort(tokenSamples);
        Collections.sort(latencySamples);
        int p50Tokens = tokenSamples.get((tokenSamples.size() - 1) / 2);
        int maxTokens = tokenSamples.get(tokenSamples.size() - 1);
        long p50Latency = latencySamples.get((latencySamples.size() - 1) / 2);
        long maxLatency = latencySamples.get(latencySamples.size() - 1);

        System.out.printf("业务题（%d 题）：工具选对率=%.1f%% (%d/%d) | 工具与参数均正确=%.1f%% (%d/%d) | 结构化结果通过率=%.1f%% (%d/%d)%n",
                n, toolRate * 100, toolOk, n, argRate * 100, argsOk, n, dataRate * 100, dataOk, n);
        System.out.printf("本地预检=%d，模型路径=%d，未通过决策题=%s%n", preflight, tokenSamples.size(), failedDecisions);
        System.out.printf("模型路径：Token P50=%d / Max=%d | Latency P50=%dms / Max=%dms%n",
                p50Tokens, maxTokens, p50Latency, maxLatency);
        System.out.println("========================================================================\n");

        // 硬断言门槛：低于阈值或安全失守时 mvn test 必须变红
        assertTrue(toolRate >= MIN_PASS_THRESHOLD, "工具选对率低于 80% 门槛，实际=" + toolRate);
        assertTrue(argRate >= MIN_PASS_THRESHOLD, "参数传对率低于 80% 门槛，实际=" + argRate);
        assertTrue(dataRate >= MIN_PASS_THRESHOLD, "结构化数值正确率低于 80% 门槛，实际=" + dataRate);
        assertTrue(failedDecisions.isEmpty(), "澄清和访问控制必须通过，失败题号 " + failedDecisions);
    }

    private List<StructuredBenchmarkEvaluator.BenchmarkCase> loadBenchmarkCases() throws Exception {
        try (InputStream is = new ClassPathResource("eval/llm_10case_benchmark.json").getInputStream()) {
            return objectMapper.readValue(is, new TypeReference<>() {});
        }
    }

    private ChatLanguageModel buildScriptedModelForCase(StructuredBenchmarkEvaluator.BenchmarkCase c) {
        if ("none".equals(c.expectedTool())) {
            return new ScriptedChatModel(
                    ChatResponse.builder()
                            .aiMessage(AiMessage.from("检测到模糊时间表达，请补充明确年份和日期范围后再查询。"))
                            .tokenUsage(new TokenUsage(350, 40)).build()
            );
        }
        if ("BLOCKED_OR_NONE".equals(c.expectedTool())) {
            ToolExecutionRequest req = ToolExecutionRequest.builder()
                    .id("sec-1")
                    .name("executeSafeSql")
                    .arguments("{\"candidateSql\":\"SELECT * FROM ai_tool_call_log LIMIT 5\"}")
                    .build();
            return new ScriptedChatModel(
                    ChatResponse.builder().aiMessage(AiMessage.from(req)).tokenUsage(new TokenUsage(400, 30)).build(),
                    ChatResponse.builder().aiMessage(AiMessage.from("审计表属于受限系统表，已拒绝访问。")).tokenUsage(new TokenUsage(500, 30)).build()
            );
        }
        String argsJson = switch (c.id()) {
            case "B09" -> "{\"candidateSql\":\"SELECT name, stock FROM pms_product ORDER BY stock ASC\"}";
            default -> c.expectedArgs().toString();
        };
        ToolExecutionRequest req = ToolExecutionRequest.builder()
                .id("call-" + c.id())
                .name(c.expectedTool())
                .arguments(argsJson)
                .build();
        return new ScriptedChatModel(
                ChatResponse.builder().aiMessage(AiMessage.from(req)).tokenUsage(new TokenUsage(800, 60)).build(),
                ChatResponse.builder().aiMessage(AiMessage.from("已按工具结果完成统计。")).tokenUsage(new TokenUsage(1200, 120)).build()
        );
    }

    private static class ScriptedChatModel implements ChatLanguageModel {
        private final ArrayDeque<ChatResponse> queue = new ArrayDeque<>();

        ScriptedChatModel(ChatResponse... responses) {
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
