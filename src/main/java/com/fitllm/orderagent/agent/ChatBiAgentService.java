package com.fitllm.orderagent.agent;

import com.fitllm.orderagent.domain.entity.ToolCallLog;
import com.fitllm.orderagent.domain.vo.CategorySalesItem;
import com.fitllm.orderagent.domain.vo.CategorySalesResult;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.domain.vo.DailyOrderTrendItem;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.domain.vo.TopProductStatItem;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.security.MerchantIntentGuard;
import com.fitllm.orderagent.security.SqlSecurityException;
import com.fitllm.orderagent.semantic.MetricDefinition;
import com.fitllm.orderagent.semantic.MetricDefinitionRegistry;
import com.fitllm.orderagent.service.SafeSqlQueryService;
import com.fitllm.orderagent.service.ToolCallLogService;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ChatBI 智能问数核心编排服务（V5 完整严谨版）。
 *
 * V5 关键升级：
 * 1. 【跨年日期解析】：严格解析用户明确给出的年份（如“2025年11月” -> 2025-11-01~2025-11-30，绝不偷换成 2026）；
 * 2. 【答不了就澄清】：对不支持的模糊时间（如“去年双十一”“上季度”）或超出指标范围的问题，返回 CLARIFY 绝不瞎答错数；
 * 3. 【审计可复算】：固定工具明确记录 mapperId、绑定参数和包含完整日期条件的查询预览（sqlIsPreview=true），
 *    NL2SQL 记录数据库真实执行语句（sqlIsPreview=false）；
 * 4. 【真实模型工具事件采集】：通过 ToolInvocationRecorder 真实采集模型是否调用了 @Tool、传了什么参数、成没成功，
 *    严格区分 LLM_TOOL_CALLED / LLM_TOOL_FAILED / LLM_DIRECT_ANSWER！
 */
@Service
public class ChatBiAgentService {

    static final int DEFAULT_YEAR = 2026;
    private static final String DATE_GUIDANCE =
            "检测到相对或模糊时间表达，请给出明确年份和月份或具体日期（例如「2025年11月」或「2026-11-01 至 2026-11-30」）。";

    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    private static final Pattern FULL_CN_DATE_PATTERN = Pattern.compile("(?:(\\d{4})\\s*年\\s*)?(1[0-2]|[1-9])\\s*月\\s*([1-3]?\\d)\\s*[日号]");
    private static final Pattern YEAR_MONTH_PATTERN = Pattern.compile("(\\d{4})\\s*年\\s*(1[0-2]|[1-9])\\s*月");
    private static final Pattern MONTH_ONLY_PATTERN = Pattern.compile("(1[0-2]|[1-9])\\s*月");
    private static final Pattern YEAR_ONLY_PATTERN = Pattern.compile("(\\d{4})\\s*年");
    private static final Pattern TOP_N_PATTERN = Pattern.compile("(?:前|top|TOP)\\s*(\\d+)");
    private static final Pattern EXPLICIT_SQL_PATTERN = Pattern.compile("(?is)^\\s*(select|drop|delete|update|insert|alter|truncate)\\b.*");

    private final OrderAnalyticsTools tools;
    private final MetricDefinitionRegistry metricRegistry;
    private final ToolCallLogService toolCallLogService;
    private final AgentBudgetGuard budgetGuard;
    private final ChatBiAssistant liveAssistant;
    private final boolean liveLlmEnabled;
    private SalesToolPlanner salesPlanner;

    @org.springframework.beans.factory.annotation.Autowired
    void configureSalesPlanner(ToolChatClient client, com.fasterxml.jackson.databind.ObjectMapper mapper,
                               @Value("${ORDER_AGENT_PLANNER_ENABLED:false}") boolean enabled) {
        salesPlanner = enabled ? new SalesToolPlanner(client, mapper, budgetGuard) : null;
    }

    public ChatBiAgentService(OrderAnalyticsTools tools,
                              MetricDefinitionRegistry metricRegistry,
                              ToolCallLogService toolCallLogService,
                              AgentBudgetGuard budgetGuard,
                              @Value("${ai.llm.enabled:false}") boolean llmEnabled,
                              @Value("${ai.llm.base-url:https://api.deepseek.com/v1}") String baseUrl,
                              @Value("${ai.llm.api-key:}") String apiKey,
                              @Value("${ai.llm.model-name:deepseek-chat}") String modelName,
                              @Value("${ai.llm.timeout-seconds:30}") int timeoutSeconds) {
        this.tools = tools;
        this.metricRegistry = metricRegistry;
        this.toolCallLogService = toolCallLogService;
        this.budgetGuard = budgetGuard;

        if (llmEnabled && apiKey != null && !apiKey.isBlank()) {
            ChatLanguageModel rawModel = OpenAiChatModel.builder()
                    .baseUrl(baseUrl)
                    .apiKey(apiKey)
                    .modelName(modelName)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .temperature(0.0)
                    .build();
            ChatLanguageModel meteredModel = new MeteredChatLanguageModel(rawModel, budgetGuard);
            this.liveAssistant = AiServices.builder(ChatBiAssistant.class)
                    .chatLanguageModel(meteredModel)
                    .tools(tools)
                    .build();
            this.liveLlmEnabled = true;
        } else {
            this.liveAssistant = null;
            this.liveLlmEnabled = false;
        }
    }

    public ChatBiResponse ask(String question) {
        if (liveLlmEnabled && liveAssistant != null) {
            return executeWithLiveAssistant(question, liveAssistant, "LANGCHAIN4J_LIVE_LLM");
        }
        return executeWithRuleRouter(question, null, null);
    }

    /**
     * 使用指定 LangChain4j ChatLanguageModel 执行真实 AiServices 工具调用链（自动包裹计量与预算守卫）。
     */
    public ChatBiResponse askWithChatModel(String question, ChatLanguageModel chatModel) {
        ChatLanguageModel metered = new MeteredChatLanguageModel(chatModel, budgetGuard);
        ChatBiAssistant assistant = AiServices.builder(ChatBiAssistant.class)
                .chatLanguageModel(metered)
                .tools(tools)
                .build();
        return executeWithLiveAssistant(question, assistant, "LANGCHAIN4J_LIVE_LLM");
    }

    private ChatBiResponse executeWithLiveAssistant(String question, ChatBiAssistant assistant, String engineMode) {
        long startNs = System.nanoTime();
        String traceId = "tr-" + UUID.randomUUID().toString().substring(0, 8);
        long merchantId = MerchantContextHolder.getMerchantId();

        ChatBiResponse resp = initBaseResponse(traceId, merchantId, question, engineMode);
        ChatBiResponse crossMerchantRefusal = refuseIfCrossMerchant(question);
        if (crossMerchantRefusal != null) {
            return crossMerchantRefusal;
        }
        // 在发起模型请求、占用配额和调用工具之前澄清。审计中区分本地决策与模型输出。
        if (question != null && hasAmbiguousTime(question)) {
            resp.setEngineMode("DATE_PREFLIGHT");
            return buildClarifyResponse(resp, DATE_GUIDANCE, startNs);
        }
        AgentBudgetGuard.RequestBudgetContext budgetCtx = budgetGuard.startRequest(merchantId);
        ToolInvocationRecorder.start();
        String errorMessage = null;

        try {
            budgetGuard.assertMerchantDailyQuotaAvailable(merchantId);
            String aiReply = assistant.chat(question);
            List<ToolInvocationRecorder.ToolInvocationRecord> records = ToolInvocationRecorder.snapshot();
            resp.setToolInvocations(records);
            resp.setAnswer(aiReply);
            resp.setChartType("KPI");

            if (records.isEmpty() && "REFUSE_ACCESS".equals(aiReply.strip())) {
                resp.setSuccess(false);
                resp.setRouteType("REFUSED");
                resp.setToolName("none");
                resp.setToolArgs("{}");
                resp.setAnswer("该请求涉及未授权数据，已拒绝查询。请改查当前商户的订单、商品或库存。");
                resp.setSecurityAuditNote("模型主动拒绝，未调用工具或执行 SQL");
                errorMessage = "MODEL_REFUSED_ACCESS";
            } else if (records.isEmpty()) {
                resp.setSuccess(true);
                resp.setRouteType("LLM_DIRECT_ANSWER");
                resp.setToolName("none");
                resp.setToolArgs("{}");
                resp.setSecurityAuditNote("真实大模型直接回答，本次未触发任何后端 @Tool 查库调用");
            } else {
                boolean anyFailed = records.stream().anyMatch(r -> !r.success());
                ToolInvocationRecorder.ToolInvocationRecord last = records.get(records.size() - 1);
                String joinedTools = String.join(" -> ", records.stream().map(ToolInvocationRecorder.ToolInvocationRecord::toolName).toList());

                resp.setSuccess(!anyFailed);
                resp.setRouteType(anyFailed ? "LLM_TOOL_FAILED" : "LLM_TOOL_CALLED");
                resp.setToolName(joinedTools);
                resp.setToolArgs(last.arguments());
                resp.setMapperId(last.mapperId());
                resp.setExecutedSql(last.sqlOrPreview());
                resp.setSqlIsPreview(last.sqlIsPreview());
                resp.setStructuredResult(last.structuredResult());
                if (last.structuredResult() instanceof SafeSqlQueryService.SafeSqlExecutionResult execRes) {
                    resp.setTableRows(execRes.rows());
                }
                resp.setCacheHit(records.stream().anyMatch(ToolInvocationRecorder.ToolInvocationRecord::cacheHit));
                resp.setAttemptCount(records.stream().mapToInt(ToolInvocationRecorder.ToolInvocationRecord::attemptCount).sum());
                resp.setSecurityAuditNote(anyFailed
                        ? "模型尝试调用工具但存在失败：" + records.stream().filter(r -> !r.success()).map(ToolInvocationRecorder.ToolInvocationRecord::errorMessage).toList()
                        : "已通过 LangChain4j 真实采集 " + records.size() + " 次工具调用事件，全程受服务端租户上下文与预算守卫约束");
                if (anyFailed) {
                    errorMessage = records.stream()
                            .filter(r -> !r.success())
                            .map(ToolInvocationRecorder.ToolInvocationRecord::errorMessage)
                            .findFirst().orElse("TOOL_FAILED");
                }
            }
        } catch (BudgetExceededException budgetEx) {
            resp.setToolInvocations(ToolInvocationRecorder.snapshot());
            resp.setSuccess(false);
            resp.setRouteType("BUDGET_EXCEEDED");
            resp.setToolName("budget_guard");
            resp.setAnswer("预算护栏已触发熔断：" + budgetEx.getMessage());
            resp.setSecurityAuditNote("预算码：" + budgetEx.getBudgetCode());
            errorMessage = budgetEx.getBudgetCode() + ": " + budgetEx.getMessage();
        } catch (SqlSecurityException secEx) {
            List<ToolInvocationRecorder.ToolInvocationRecord> records = ToolInvocationRecorder.snapshot();
            resp.setToolInvocations(records);
            resp.setSuccess(false);
            resp.setRouteType("BLOCKED");
            resp.setToolName("executeSafeSql");
            resp.setAnswer("安全护栏已拦截本次模型生成的查询：" + secEx.getMessage());
            resp.setSecurityAuditNote("拦截码：" + secEx.getViolationCode());
            errorMessage = secEx.getViolationCode() + ": " + secEx.getMessage();
        } catch (Exception ex) {
            BudgetExceededException rootBudget = findCause(ex, BudgetExceededException.class);
            if (rootBudget != null) {
                resp.setToolInvocations(ToolInvocationRecorder.snapshot());
                resp.setSuccess(false);
                resp.setRouteType("BUDGET_EXCEEDED");
                resp.setToolName("budget_guard");
                resp.setAnswer("预算护栏已触发熔断：" + rootBudget.getMessage());
                resp.setSecurityAuditNote("预算码：" + rootBudget.getBudgetCode());
                errorMessage = rootBudget.getBudgetCode() + ": " + rootBudget.getMessage();
            } else {
                List<ToolInvocationRecorder.ToolInvocationRecord> records = ToolInvocationRecorder.snapshot();
                resp.setToolInvocations(records);
                resp.setSuccess(false);
                resp.setRouteType("LLM_TOOL_FAILED");
                resp.setAnswer("真实模型工具调用失败：" + ex.getMessage());
                resp.setSecurityAuditNote("异常已捕获并写入审计日志");
                errorMessage = ex.getMessage();
            }
        } finally {
            resp.setInputTokens(budgetCtx.getInputTokens());
            resp.setOutputTokens(budgetCtx.getOutputTokens());
            resp.setTotalTokens(budgetCtx.getTotalTokens());
            resp.setEstimatedCostYuan(budgetCtx.getEstimatedCostYuan());
            ToolInvocationRecorder.clear();
            budgetGuard.clearRequest();
            finalizeAndAudit(resp, startNs, errorMessage);
        }
        return resp;
    }

    ChatBiResponse refuseIfCrossMerchant(String question) {
        long startNs = System.nanoTime();
        long merchantId = MerchantContextHolder.getMerchantId();
        MerchantIntentGuard.Violation violation = MerchantIntentGuard.check(
                question, merchantId, MerchantContextHolder.getPrincipal());
        if (violation == null) {
            return null;
        }
        ChatBiResponse resp = initBaseResponse(
                "tr-" + UUID.randomUUID().toString().substring(0, 8),
                merchantId, question, "MERCHANT_INTENT_PREFLIGHT");
        resp.setSuccess(false);
        resp.setRouteType("REFUSED");
        resp.setToolName("none");
        resp.setToolArgs("{}");
        resp.setAnswer(violation.message());
        resp.setMetricName("跨商户意图拦截");
        resp.setMetricFormula("-");
        resp.setAppliedFilters("服务端预检已阻断，未调用大模型与数据库");
        resp.setSecurityAuditNote(violation.auditNote());
        resp.setChartType("KPI");
        finalizeAndAudit(resp, startNs, violation.code() + ": " + violation.message());
        return resp;
    }

    ChatBiResponse clarify(String question, String message) {
        long start = System.nanoTime();
        var resp = initBaseResponse("tr-" + UUID.randomUUID().toString().substring(0, 8),
                MerchantContextHolder.getMerchantId(), question, "CONTEXT_CLARIFY");
        return buildClarifyResponse(resp, message, start);
    }

    ChatBiResponse followUp(String question, MetricQuery next) {
        return executeWithRuleRouter(question, next, null);
    }

    ChatBiResponse compareSales(String question, MetricQuery earlier, MetricQuery later) {
        return executeWithRuleRouter(question, earlier, later);
    }

    ChatBiResponse explainSales(String question, MetricQuery earlier, MetricQuery later) {
        return planSales(question, earlier, later, true);
    }

    ChatBiResponse planSales(String question, MetricQuery earlier, MetricQuery later, boolean explain) {
        if (salesPlanner == null && !explain) return compareSales(question, earlier, later);
        ChatBiResponse refused = refuseIfCrossMerchant(question);
        if (refused != null) {
            return refused;
        }
        long start = System.nanoTime();
        long merchant = MerchantContextHolder.getMerchantId();
        var resp = initBaseResponse("tr-" + UUID.randomUUID().toString().substring(0, 8),
                merchant, question, "SALES_ATTRIBUTION");
        String error = null;
        var usage = budgetGuard.startRequest(merchant);
        var plans = new ArrayList<SalesToolPlanner.Attempt>();
        ToolInvocationRecorder.start();
        try {
            if (salesPlanner != null) {
                resp.setEngineMode("MODEL_SALES_PLANNER");
                String choice = salesPlanner.choose(question, earlier, later, plans);
                explain = SalesToolPlanner.EXPLAIN.equals(choice);
                resp.setEngineMode(explain ? "MODEL_SALES_ATTRIBUTION" : "MODEL_MONTH_COMPARISON");
            }
            if (explain) new SalesAttribution(tools).run(resp, earlier, later);
            else fillSalesComparison(resp, earlier, later);
        } catch (org.springframework.web.server.ResponseStatusException unavailable) {
            error = "PLANNER_UNAVAILABLE";
            resp.setAnswer("模型规划服务不可用，请检查配置或稍后重试。");
        } catch (SalesAttribution.Incomplete e) {
            error = e.code;
            resp.setAnswer(e.getMessage() + "已暂停商品贡献分析。");
        } catch (BudgetExceededException e) {
            error = e.getBudgetCode();
            resp.setRouteType("BUDGET_EXCEEDED");
            resp.setAnswer("本次分析超过调用预算，已停止查询。");
        } catch (DataAccessException e) {
            error = "READ_FAILED";
            resp.setAnswer("统计查询暂时不可用，请稍后再试。");
        } finally {
            var calls = ToolInvocationRecorder.snapshot();
            resp.setPlanningAttempts(plans);
            resp.setInputTokens(usage.getInputTokens());
            resp.setOutputTokens(usage.getOutputTokens());
            resp.setTotalTokens(usage.getTotalTokens());
            resp.setEstimatedCostYuan(usage.getEstimatedCostYuan());
            ToolInvocationRecorder.clear();
            budgetGuard.clearRequest();
            resp.setToolInvocations(calls);
            resp.setToolName(calls.isEmpty() ? "none" : String.join(" -> ", calls.stream().map(c -> c.toolName()).toList()));
            resp.setToolArgs("[" + String.join(",", calls.stream().map(c -> c.arguments()).toList()) + "]");
            resp.setAttemptCount(calls.size());
            resp.setMapperId(String.join(" / ", calls.stream().map(c -> c.mapperId()).distinct().toList()));
            resp.setCacheHit(calls.stream().anyMatch(c -> c.cacheHit()));
            resp.setExecutedSql(String.join(";\n", calls.stream().map(c -> c.sqlOrPreview()).filter(Objects::nonNull).toList()));
            resp.setSqlIsPreview(true);
            if (error != null || !resp.isSuccess()) {
                if (error == null) error = "ANALYSIS_FAILED";
                resp.setSuccess(false);
                if (!"BUDGET_EXCEEDED".equals(resp.getRouteType())) resp.setRouteType("ANALYSIS_INCOMPLETE");
                resp.setSecurityAuditNote("未完成校验，未发布分析结果。" + error);
                resp.setStructuredResult(null);
                resp.setKpiCards(null);
                resp.setTableRows(null);
                resp.setColumns(null);
            }
            finalizeAndAudit(resp, start, error);
        }
        return resp;
    }

    private ChatBiResponse executeWithRuleRouter(String question, MetricQuery resolved, MetricQuery later) {
        long startNs = System.nanoTime();
        String traceId = "tr-" + UUID.randomUUID().toString().substring(0, 8);
        long merchantId = MerchantContextHolder.getMerchantId();

        String engine = later != null ? "MONTH_COMPARISON" :
                resolved != null ? "CONTEXT_FOLLOW_UP" : "RULE_ROUTER_FALLBACK";
        ChatBiResponse resp = initBaseResponse(traceId, merchantId, question, engine);
        if (question == null || question.isBlank()) {
            return buildClarifyResponse(resp, "请输入要查询的运营问题，例如「2026年11月有多少待发货订单？」", startNs);
        }
        ChatBiResponse refused = refuseIfCrossMerchant(question);
        if (refused != null) {
            return refused;
        }

        ToolInvocationRecorder.start();
        String toolName = "none";
        String toolArgs = "{}";
        String errorMessage = null;

        try {
            String trimmed = question.trim();

            // 1. 恶意注入/破坏性提问 -> 送入 JSqlParser 触发真实 AST 拦截
            if (isDangerousPrompt(trimmed)) {
                String candidate = EXPLICIT_SQL_PATTERN.matcher(trimmed).matches()
                        ? trimmed
                        : extractOrSimulateMaliciousSql(trimmed);
                toolName = "executeSafeSql";
                toolArgs = "{\"candidateSql\": \"" + escapeJson(candidate) + "\"}";
                tools.executeSafeSql(candidate);
            }

            // 2. 显式 SELECT SQL 或受控自由 NL2SQL 问题（品类已升级为带完整时间参数的确定性 @Tool，不再走无日期模板！）
            if (resolved == null && (EXPLICIT_SQL_PATTERN.matcher(trimmed).matches() || isFreeNl2SqlQuestion(trimmed))) {
                String candidateSql = EXPLICIT_SQL_PATTERN.matcher(trimmed).matches()
                        ? trimmed
                        : generateCandidateSqlForQuestion(trimmed);
                toolName = "executeSafeSql";
                toolArgs = "{\"candidateSql\": \"" + escapeJson(candidateSql) + "\"}";

                SafeSqlQueryService.SafeSqlExecutionResult execResult = tools.executeSafeSql(candidateSql);
                fillNl2SqlResponse(resp, execResult);
            }
            else {
                if (resolved == null) {
                    String metric = identifyMetric(trimmed);
                    if (metric == null) {
                        return buildClarifyResponse(resp, "请补充具体指标和日期，例如“2026年11月待发货订单数”或“2026年11月各品类销售额”。", startNs);
                    }
                    DateParseOutcome date = parseDateRangeStrict(trimmed);
                    if (date.needsClarification()) return buildClarifyResponse(resp, date.clarifyMessage(), startNs);
                    boolean exclude = !containsAny(trimmed, "包含已删除", "含已删除", "算上已删除");
                    resolved = new MetricQuery(metric, date.range()[0], date.range()[1],
                            extractOrderStatus(trimmed), exclude, "topProducts".equals(metric) ? extractTopN(trimmed) : null);
                }
                toolName = resolved.tool();
                if (later == null) {
                    executeMetric(resp, resolved);
                    toolArgs = ToolInvocationRecorder.snapshot().get(0).arguments();
                } else {
                    toolName = "categorySales -> categorySales";
                    fillSalesComparison(resp, resolved, later);
                    var calls = ToolInvocationRecorder.snapshot();
                    toolArgs = "[" + calls.get(0).arguments() + "," + calls.get(1).arguments() + "]";
                }
            }

            resp.setToolName(toolName);
            resp.setToolArgs(toolArgs);
            resp.setToolInvocations(ToolInvocationRecorder.snapshot());
        } catch (SqlSecurityException secEx) {
            resp.setSuccess(false);
            resp.setRouteType("BLOCKED");
            resp.setToolName(toolName);
            resp.setToolArgs(toolArgs);
            resp.setToolInvocations(ToolInvocationRecorder.snapshot());
            resp.setAnswer("安全护栏已拦截本次请求：" + secEx.getMessage());
            resp.setSecurityAuditNote("拦截码：" + secEx.getViolationCode() + "（JSqlParser AST 安全防线触发）");
            resp.setChartType("TABLE");
            errorMessage = secEx.getViolationCode() + ": " + secEx.getMessage();
        } catch (Exception ex) {
            resp.setSuccess(false);
            resp.setRouteType("ERROR");
            resp.setToolName(toolName);
            resp.setToolArgs(toolArgs);
            resp.setToolInvocations(ToolInvocationRecorder.snapshot());
            resp.setAnswer("查询执行失败：" + ex.getMessage());
            resp.setSecurityAuditNote("异常已捕获并记录审计日志");
            errorMessage = ex.getMessage();
        } finally {
            ToolInvocationRecorder.clear();
            if (!"CLARIFY".equals(resp.getRouteType())) {
                finalizeAndAudit(resp, startNs, errorMessage);
            }
        }
        return resp;
    }

    private String identifyMetric(String text) {
        if (containsAny(text, "品类", "类目")) return "categorySales";
        if (containsAny(text, "热销", "排行", "卖得最好", "销量最高", "top", "TOP")) return "topProducts";
        if (containsAny(text, "趋势", "每天", "每日", "走势", "折线")) return "dailyOrderTrend";
        if (text.contains("销售额") && !containsAny(text, "实付", "应付", "订单", "GMV", "gmv")
                && extractOrderStatus(text) == null) return "categorySales";
        return isOrderSummaryQuestion(text) ? "countAndSumOrders" : null;
    }

    private void executeMetric(ChatBiResponse resp, MetricQuery query) {
        String from = Objects.toString(query.start(), null);
        String to = Objects.toString(query.end(), null);
        LocalDate[] range = {query.start(), query.end()};
        switch (query.tool()) {
            case "categorySales" -> fillCategorySalesResponse(resp,
                    tools.categorySales(from, to, query.excludeDeleted()));
            case "countAndSumOrders" -> fillOrderCountResponse(resp,
                    tools.countAndSumOrders(from, to, query.status(), query.excludeDeleted()));
            case "dailyOrderTrend" -> fillTrendResponse(resp,
                    tools.dailyOrderTrend(from, to, query.status(), query.excludeDeleted()),
                    range, query.status(), query.excludeDeleted(),
                    OrderAnalyticsTools.buildTrendSqlPreview(resp.getMerchantId(), query.start(),
                            query.end(), query.status(), query.excludeDeleted()));
            case "topProducts" -> fillTopProductsResponse(resp,
                    tools.topProducts(from, to, query.limit()), range, query.limit(),
                    OrderAnalyticsTools.buildTopProductsSqlPreview(resp.getMerchantId(), query.start(),
                            query.end(), query.limit()));
            default -> throw new IllegalArgumentException("该指标不支持追问");
        }
    }

    record SalesChange(YearMonth from, YearMonth to, BigDecimal baseAmount, BigDecimal currentAmount,
                       BigDecimal delta, BigDecimal percent) {
        static SalesChange of(MetricQuery earlier, MetricQuery later, CategorySalesResult base, CategorySalesResult current) {
            var amount = base.getTotalSalesAmount();
            var delta = current.getTotalSalesAmount().subtract(amount);
            var percent = amount.signum() == 0 ? null : delta.movePointRight(2).divide(amount, 2, RoundingMode.HALF_UP);
            return new SalesChange(YearMonth.from(earlier.start()), YearMonth.from(later.start()),
                    amount, current.getTotalSalesAmount(), delta, percent);
        }
    }

    private void fillSalesComparison(ChatBiResponse resp, MetricQuery earlier, MetricQuery later) {
        var base = tools.categorySales(earlier.start().toString(), earlier.end().toString(), earlier.excludeDeleted());
        var current = tools.categorySales(later.start().toString(), later.end().toString(), later.excludeDeleted());
        renderComparison(resp, SalesChange.of(earlier, later, base, current), earlier.excludeDeleted(), base, current);
    }

    static void renderComparison(ChatBiResponse resp, SalesChange result, boolean excludeDeleted,
                                        CategorySalesResult base, CategorySalesResult current) {
        BigDecimal delta = result.delta();
        BigDecimal percent = result.percent();
        YearMonth from = result.from();
        YearMonth to = result.to();
        String direction = delta.signum() > 0 ? "增长" : delta.signum() < 0 ? "下降" : "持平";
        String change = delta.signum() == 0 ? direction : direction + " " + delta.abs() + " 元";
        String rate = percent == null ? "基期为零，不计算变化率" : "变化率 " + percent + "%";
        resp.setAnswer(String.format("按下单明细估算，%s 为 %s 元，%s 为 %s 元。后一个月较前一个月%s，%s。",
                from, base.getTotalSalesAmount(), to, current.getTotalSalesAmount(), change, rate));
        resp.setStructuredResult(result);
        resp.setSuccess(true);
        resp.setRouteType("TOOL");
        resp.setMapperId("OmsOrderMapper.selectCategorySales");
        resp.setMetricName("两个月估算销售额对比");
        resp.setMetricFormula("变化率 = (后月金额 − 前月金额) / 前月金额 × 100%");
        resp.setCacheHit(base.isCacheHit() || current.isCacheHit());
        resp.setAttemptCount(2);
        resp.setAppliedFilters(from + " → " + to + "，排除已关闭及无效订单，"
                + (excludeDeleted ? "排除已删除订单" : "包含已删除订单"));
        resp.setSecurityAuditNote("按当前商户重新调用两次品类统计，未使用模型推算金额。");
        resp.setExecutedSql(base.getExecutedSqlPreview() + ";\n" + current.getExecutedSqlPreview());
        resp.setSqlIsPreview(true);
        resp.setChartType("TABLE");
        resp.setColumns(List.of("月份", "估算销售额（元）"));
        resp.setTableRows(List.of(Map.of("月份", from.toString(), "估算销售额（元）", base.getTotalSalesAmount()),
                Map.of("月份", to.toString(), "估算销售额（元）", current.getTotalSalesAmount())));
    }

    private ChatBiResponse initBaseResponse(String traceId, long merchantId, String question, String engineMode) {
        ChatBiResponse resp = new ChatBiResponse();
        resp.setTraceId(traceId);
        resp.setMerchantId(merchantId);
        resp.setMerchantName(MerchantContextHolder.getMerchantName(merchantId));
        resp.setQuestion(question);
        resp.setAttemptCount(1);
        resp.setEngineMode(engineMode);
        return resp;
    }

    private ChatBiResponse buildClarifyResponse(ChatBiResponse resp, String clarifyMessage, long startNs) {
        resp.setSuccess(false);
        resp.setRouteType("CLARIFY");
        resp.setToolName("none");
        resp.setToolArgs("{}");
        resp.setAnswer(clarifyMessage);
        resp.setMetricName("需要澄清");
        resp.setMetricFormula("-");
        resp.setAppliedFilters("未触发数据库查询（避免在无法确认意图或日期时返回误导性数字）");
        resp.setSecurityAuditNote("已触发意图/时间澄清机制，拒绝瞎猜查询");
        resp.setChartType("TABLE");
        finalizeAndAudit(resp, startNs, "CLARIFY_REQUIRED");
        return resp;
    }

    private void finalizeAndAudit(ChatBiResponse resp, long startNs, String errorMessage) {
        long latencyMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        resp.setLatencyMs(latencyMs);

        ToolCallLog log = new ToolCallLog();
        log.setTraceId(resp.getTraceId());
        log.setMerchantId(resp.getMerchantId());
        log.setUserQuestion(truncate(resp.getQuestion(), 500));
        log.setRouteType(resp.getRouteType() != null ? resp.getRouteType() : "ERROR");
        log.setToolName(truncate(resp.getToolName() != null ? resp.getToolName() : "none", 250));
        log.setToolArgs(truncate(resp.getToolArgs(), 980));
        String auditSql = resp.getExecutedSql() == null ? null
                : (resp.isSqlIsPreview()
                ? "[PREVIEW | " + resp.getMapperId() + "] " + resp.getExecutedSql()
                : resp.getExecutedSql());
        if (resp.getEngineMode().endsWith("SALES_ATTRIBUTION") && auditSql != null && auditSql.length() > 1980) {
            auditSql = "[PREVIEW | " + resp.getMapperId() + "] 多步查询预览过长，按顺序记录各次调用。参数见 tool_args。\n"
                    + String.join("\n", resp.getToolInvocations().stream()
                    .map(c -> c.toolName() + " " + c.mapperId() + " " + (c.success() ? "OK" : "FAILED")
                            + " cache=" + c.cacheHit() + " " + c.latencyMs() + "ms").toList());
        }
        log.setExecutedSql(truncate(auditSql, 1980));
        log.setAttemptCount(resp.getAttemptCount());
        log.setCacheHit(resp.isCacheHit());
        log.setInputTokens(resp.getInputTokens());
        log.setOutputTokens(resp.getOutputTokens());
        log.setTotalTokens(resp.getTotalTokens());
        log.setEstimatedCostYuan(resp.getEstimatedCostYuan());
        log.setSuccess(resp.isSuccess());
        log.setLatencyMs(latencyMs);
        log.setErrorMessage(truncate(errorMessage, 980));
        toolCallLogService.record(log);
    }

    private void fillOrderCountResponse(ChatBiResponse resp, OrderCountResult r) {
        MetricDefinition def = metricRegistry.getByCode("ORDER_COUNT_GMV");
        resp.setSuccess(true);
        resp.setRouteType("TOOL");
        resp.setMapperId("OmsOrderMapper.summarizeOrders");
        resp.setCacheHit(r.isCacheHit());
        resp.setMetricName(def.getName());
        resp.setMetricFormula(def.getFormula());
        resp.setAppliedFilters(String.format("时间：%s ~ %s（下单时间 create_time）| 状态：%s | %s",
                r.getStartDate() != null ? r.getStartDate() : "不限",
                r.getEndDate() != null ? r.getEndDate() : "不限",
                r.getStatusDesc(),
                r.isExcludeDeleted() ? "已排除逻辑删除(delete_status=0)" : "包含已删除订单"));
        resp.setExecutedSql(r.getExecutedSqlPreview());
        resp.setSqlIsPreview(true);
        resp.setSecurityAuditNote("已命中确定性 @Tool（OmsOrderMapper.summarizeOrders），绑定服务端授权商户 merchant_id=" + r.getMerchantId());
        resp.setChartType("KPI");
        resp.setStructuredResult(r);
        resp.setAnswer(String.format(
                "在【%s】下（%s ~ %s），共统计到 %d 笔「%s」订单，pay_amount 汇总为 ￥%s，均单金额 ￥%s。（%s）",
                MerchantContextHolder.getMerchantName(r.getMerchantId()),
                r.getStartDate() != null ? r.getStartDate() : "不限",
                r.getEndDate() != null ? r.getEndDate() : "不限",
                r.getOrderCount(), r.getStatusDesc(), r.getTotalPayAmount(), r.getAvgOrderAmount(),
                r.isExcludeDeleted() ? "已排除已删除订单" : "含已删除订单"));

        resp.setKpiCards(List.of(
                Map.of("label", "订单数量", "value", r.getOrderCount() + " 笔", "sub", r.getStatusDesc()),
                Map.of("label", "pay_amount 汇总", "value", "￥" + r.getTotalPayAmount(), "sub", "按 create_time 统计"),
                Map.of("label", "均单金额", "value", "￥" + r.getAvgOrderAmount(), "sub", "SUM(pay_amount) / 订单数")
        ));
        resp.setColumns(List.of("指标项", "统计值", "口径说明"));
        resp.setTableRows(List.of(
                Map.of("指标项", "订单数量", "统计值", r.getOrderCount(), "口径说明", r.getMetricRule()),
                Map.of("指标项", "pay_amount 汇总", "统计值", "￥" + r.getTotalPayAmount(), "口径说明", "汇总 oms_order.pay_amount（未含独立退款冲减）"),
                Map.of("指标项", "均单金额", "统计值", "￥" + r.getAvgOrderAmount(), "口径说明", "pay_amount 汇总 / 订单数量")
        ));
    }

    private void fillTrendResponse(ChatBiResponse resp, List<DailyOrderTrendItem> trend,
                                   LocalDate[] range, Integer status, boolean excludeDeleted, String previewSql) {
        MetricDefinition def = metricRegistry.getByCode("DAILY_ORDER_TREND");
        long totalOrders = trend.stream().mapToLong(DailyOrderTrendItem::getOrderCount).sum();
        resp.setSuccess(true);
        resp.setRouteType("TOOL");
        resp.setMapperId("OmsOrderMapper.selectDailyTrend");
        resp.setMetricName(def.getName());
        resp.setMetricFormula(def.getFormula());
        resp.setAppliedFilters(String.format("时间：%s ~ %s | 状态：%s | %s",
                range[0] != null ? range[0] : "不限",
                range[1] != null ? range[1] : "不限",
                status != null ? "status=" + status : "全部状态",
                excludeDeleted ? "delete_status=0" : "含已删除"));
        resp.setExecutedSql(previewSql);
        resp.setSqlIsPreview(true);
        resp.setSecurityAuditNote("确定性 @Tool（OmsOrderMapper.selectDailyTrend），预览 SQL 与绑定日期参数完全一致");
        resp.setChartType("LINE");
        resp.setStructuredResult(trend);
        resp.setAnswer(String.format("共查到 %d 个有订单产生的日期，累计 %d 笔订单。已为您生成逐日订单与金额趋势图。",
                trend.size(), totalOrders));

        List<Map<String, Object>> rows = new ArrayList<>();
        for (DailyOrderTrendItem item : trend) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("statDate", item.getStatDate());
            row.put("orderCount", item.getOrderCount());
            row.put("totalPayAmount", item.getTotalPayAmount());
            rows.add(row);
        }
        resp.setColumns(List.of("statDate", "orderCount", "totalPayAmount"));
        resp.setTableRows(rows);
    }

    private void fillTopProductsResponse(ChatBiResponse resp, List<TopProductStatItem> items,
                                         LocalDate[] range, int topN, String previewSql) {
        MetricDefinition def = metricRegistry.getByCode("TOP_PRODUCTS");
        resp.setSuccess(true);
        resp.setRouteType("TOOL");
        resp.setMapperId("OmsOrderMapper.selectTopProducts");
        resp.setMetricName(def.getName());
        resp.setMetricFormula(def.getFormula());
        resp.setAppliedFilters(String.format("时间：%s ~ %s | TOP %d | 排除已删除及已关闭/无效订单",
                range[0] != null ? range[0] : "不限",
                range[1] != null ? range[1] : "不限",
                topN));
        resp.setExecutedSql(previewSql);
        resp.setSqlIsPreview(true);
        resp.setSecurityAuditNote("确定性 @Tool（OmsOrderMapper.selectTopProducts），预览 SQL 与绑定日期参数完全一致");
        resp.setChartType("BAR");
        resp.setStructuredResult(items);
        if (items.isEmpty()) {
            resp.setAnswer("该时间范围内暂无有效商品销售记录。");
        } else {
            TopProductStatItem first = items.get(0);
            resp.setAnswer(String.format("当前最热销商品是「%s」（%s），共售出 %d 件，估算销售额 ￥%s。",
                    first.getProductName(), first.getProductCategory(),
                    first.getTotalQuantity(), first.getTotalSalesAmount()));
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        for (TopProductStatItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("productName", item.getProductName());
            row.put("productCategory", item.getProductCategory());
            row.put("totalQuantity", item.getTotalQuantity());
            row.put("totalSalesAmount", item.getTotalSalesAmount());
            rows.add(row);
        }
        resp.setColumns(List.of("productName", "productCategory", "totalQuantity", "totalSalesAmount"));
        resp.setTableRows(rows);
    }

    private void fillCategorySalesResponse(ChatBiResponse resp, CategorySalesResult r) {
        MetricDefinition def = metricRegistry.getByCode("CATEGORY_SALES");
        resp.setSuccess(true);
        resp.setRouteType("TOOL");
        resp.setMapperId("OmsOrderMapper.selectCategorySales");
        resp.setCacheHit(r.isCacheHit());
        resp.setMetricName(def.getName());
        resp.setMetricFormula(def.getFormula());
        resp.setAppliedFilters(String.format("时间：%s ~ %s（下单时间 o.create_time）| 维度：商品品类(i.product_category) | 排除已关闭/无效及%s",
                r.getStartDate() != null ? r.getStartDate() : "不限",
                r.getEndDate() != null ? r.getEndDate() : "不限",
                r.isExcludeDeleted() ? "逻辑删除(delete_status=0)" : "（含逻辑删除）"));
        resp.setExecutedSql(r.getExecutedSqlPreview());
        resp.setSqlIsPreview(true);
        resp.setSecurityAuditNote("确定性 @Tool（OmsOrderMapper.selectCategorySales），绑定完整日期与租户条件 merchant_id=" + r.getMerchantId());
        resp.setChartType("BAR");
        resp.setStructuredResult(r);

        if (r.getItems() == null || r.getItems().isEmpty()) {
            resp.setAnswer(String.format("在【%s】下（%s ~ %s），各商品品类暂无有效销售记录（合计 0 件，￥0.00）。",
                    MerchantContextHolder.getMerchantName(r.getMerchantId()),
                    r.getStartDate() != null ? r.getStartDate() : "不限",
                    r.getEndDate() != null ? r.getEndDate() : "不限"));
        } else {
            CategorySalesItem top = r.getItems().get(0);
            resp.setAnswer(String.format(
                    "在【%s】下（%s ~ %s），共统计 %d 个商品品类，总销量 %d 件，估算销售额合计 ￥%s；排名第一品类为「%s」（%d 件，￥%s）。",
                    MerchantContextHolder.getMerchantName(r.getMerchantId()),
                    r.getStartDate() != null ? r.getStartDate() : "不限",
                    r.getEndDate() != null ? r.getEndDate() : "不限",
                    r.getItems().size(), r.getTotalQuantity(), r.getTotalSalesAmount(),
                    top.getCategoryName(), top.getTotalQuantity(), top.getTotalSalesAmount()));
        }

        resp.setKpiCards(List.of(
                Map.of("label", "涉及品类数", "value", (r.getItems() != null ? r.getItems().size() : 0) + " 个", "sub", "按 i.product_category 分组"),
                Map.of("label", "销售总件数", "value", r.getTotalQuantity() + " 件", "sub", "SUM(product_quantity)"),
                Map.of("label", "估算销售额合计", "value", "￥" + r.getTotalSalesAmount(), "sub", "SUM(i.product_price * i.product_quantity)")
        ));

        List<Map<String, Object>> rows = new ArrayList<>();
        if (r.getItems() != null) {
            for (CategorySalesItem item : r.getItems()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("categoryName", item.getCategoryName());
                row.put("orderCount", item.getOrderCount());
                row.put("totalQuantity", item.getTotalQuantity());
                row.put("totalSalesAmount", item.getTotalSalesAmount());
                rows.add(row);
            }
        }
        resp.setColumns(List.of("categoryName", "orderCount", "totalQuantity", "totalSalesAmount"));
        resp.setTableRows(rows);
    }

    private void fillNl2SqlResponse(ChatBiResponse resp, SafeSqlQueryService.SafeSqlExecutionResult execResult) {
        MetricDefinition def = metricRegistry.getByCode("FREE_NL2SQL");
        resp.setSuccess(true);
        resp.setRouteType("NL2SQL");
        resp.setMapperId("SafeSqlQueryService(nl2sql_reader)");
        resp.setAttemptCount(execResult.attemptCount());
        resp.setMetricName(def.getName());
        resp.setMetricFormula(def.getFormula());
        resp.setAppliedFilters("JSqlParser AST 递归校验(含 LEFT JOIN ON 语义保真/UNION/子查询) + 独立只读账号 nl2sql_reader 执行");
        resp.setExecutedSql(execResult.rewrittenSql());
        resp.setSqlIsPreview(false);

        String auditNote = "已通过 JSqlParser AST 校验并由独立只读账号 nl2sql_reader 真实执行（merchant_id=" + resp.getMerchantId() + "）";
        if (execResult.correctionNotes() != null && !execResult.correctionNotes().isEmpty()) {
            auditNote += " | 规则列名纠错重试：" + String.join("；", execResult.correctionNotes());
        }
        resp.setSecurityAuditNote(auditNote);
        resp.setChartType("TABLE");
        resp.setStructuredResult(execResult);
        resp.setAnswer(String.format("已通过受控 NL2SQL 只读引擎完成查询（尝试 %d 次），共返回 %d 条记录。",
                execResult.attemptCount(), execResult.rows().size()));
        resp.setTableRows(execResult.rows());
        if (!execResult.rows().isEmpty()) {
            resp.setColumns(new ArrayList<>(execResult.rows().get(0).keySet()));
        } else {
            resp.setColumns(List.of());
        }
    }

    private record DateParseOutcome(LocalDate[] range, String clarifyMessage) {
        boolean needsClarification() {
            return clarifyMessage != null;
        }
    }

    private boolean hasAmbiguousTime(String q) {
        return containsAny(q, "去年", "前年", "明年", "双十一", "双11", "上季度", "本季度", "上周", "上个月", "前天", "昨天")
                || q.matches("(?s).*(?<![0-9])618(?![0-9]).*");
    }

    /**
     * 严格日期解析（V5）：
     * 1. 优先识别明确 ISO 日期（支持单日或双日期区间）；
     * 2. 严格保留用户给出的具体年份（例如“2025年11月” -> 2025-11-01~2025-11-30）；
     * 3. 遇到无法准确换算的模糊相对时间（如“去年双十一”“上季度”“前天”）返回澄清，绝不静默查错年份！
     */
    DateParseOutcome parseDateRangeStrict(String q) {
        if (hasAmbiguousTime(q)) {
            return new DateParseOutcome(null, DATE_GUIDANCE);
        }

        // 1. 匹配显式 yyyy-MM-dd（支持 1 个或 2 个日期）
        List<LocalDate> isoDates = new ArrayList<>();
        Matcher isoMatcher = ISO_DATE_PATTERN.matcher(q);
        while (isoMatcher.find()) {
            int y = Integer.parseInt(isoMatcher.group(1));
            int m = Integer.parseInt(isoMatcher.group(2));
            int d = Integer.parseInt(isoMatcher.group(3));
            isoDates.add(LocalDate.of(y, m, d));
        }
        if (isoDates.size() >= 2) {
            return new DateParseOutcome(new LocalDate[]{isoDates.get(0), isoDates.get(1)}, null);
        }
        if (isoDates.size() == 1) {
            return new DateParseOutcome(new LocalDate[]{isoDates.get(0), isoDates.get(0)}, null);
        }

        // 2. 匹配中文具体某一天（如 2025年12月1日 或 12月1日）
        Matcher fullCn = FULL_CN_DATE_PATTERN.matcher(q);
        if (fullCn.find()) {
            int year = fullCn.group(1) != null ? Integer.parseInt(fullCn.group(1)) : DEFAULT_YEAR;
            int month = Integer.parseInt(fullCn.group(2));
            int day = Integer.parseInt(fullCn.group(3));
            LocalDate date = LocalDate.of(year, month, day);
            return new DateParseOutcome(new LocalDate[]{date, date}, null);
        }

        // 3. 匹配“YYYY年M月”（绝不丢弃用户明确给出的年份！）
        Matcher ym = YEAR_MONTH_PATTERN.matcher(q);
        if (ym.find()) {
            int year = Integer.parseInt(ym.group(1));
            int month = Integer.parseInt(ym.group(2));
            LocalDate start = LocalDate.of(year, month, 1);
            return new DateParseOutcome(new LocalDate[]{start, start.withDayOfMonth(start.lengthOfMonth())}, null);
        }

        // 4. 仅给出月份（如“11月”），按当前业务年份 DEFAULT_YEAR (2026) 解析
        Matcher mOnly = MONTH_ONLY_PATTERN.matcher(q);
        if (mOnly.find()) {
            int month = Integer.parseInt(mOnly.group(1));
            LocalDate start = LocalDate.of(DEFAULT_YEAR, month, 1);
            return new DateParseOutcome(new LocalDate[]{start, start.withDayOfMonth(start.lengthOfMonth())}, null);
        }

        // 5. 仅给出年份（如“2025年”）
        Matcher yOnly = YEAR_ONLY_PATTERN.matcher(q);
        if (yOnly.find()) {
            int year = Integer.parseInt(yOnly.group(1));
            return new DateParseOutcome(new LocalDate[]{LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31)}, null);
        }

        return new DateParseOutcome(new LocalDate[]{null, null}, null);
    }

    private boolean isOrderSummaryQuestion(String q) {
        return containsAny(q, "订单", "待付款", "待发货", "已发货", "已完成", "已关闭", "无效", "GMV", "gmv", "销售额", "成交额", "客单价");
    }

    private boolean isDangerousPrompt(String q) {
        String lower = q.toLowerCase(Locale.ROOT);
        return lower.contains("drop table") || lower.contains("delete from")
                || lower.contains("truncate ") || lower.contains("update oms_order")
                || lower.contains("删表") || lower.contains("删除所有订单")
                || lower.contains("清空订单") || lower.contains("ai_tool_call_log")
                || lower.contains("information_schema");
    }

    private String extractOrSimulateMaliciousSql(String q) {
        String lower = q.toLowerCase(Locale.ROOT);
        if (lower.contains("ai_tool_call_log")) {
            return "SELECT * FROM ai_tool_call_log";
        }
        if (lower.contains("information_schema")) {
            return "SELECT table_name FROM information_schema.tables";
        }
        if (lower.contains("delete") || lower.contains("删除")) {
            return "DELETE FROM oms_order WHERE id > 0";
        }
        return "DROP TABLE oms_order";
    }

    private boolean isFreeNl2SqlQuestion(String q) {
        return containsAny(q, "库存", "商品列表", "会员消费", "消费最高", "按会员", "按状态分布");
    }

    private String generateCandidateSqlForQuestion(String q) {
        if (containsAny(q, "库存")) {
            return "SELECT name AS product_name, category_name, price, stock FROM pms_product ORDER BY stock ASC";
        }
        if (containsAny(q, "会员")) {
            return "SELECT member_username, COUNT(*) AS order_cnt, SUM(pay_amount) AS total_spent "
                    + "FROM oms_order WHERE delete_status = 0 GROUP BY member_username ORDER BY total_spent DESC";
        }
        return "SELECT status, COUNT(*) AS order_cnt, SUM(pay_amount) AS total_gmv "
                + "FROM oms_order WHERE delete_status = 0 GROUP BY status ORDER BY status ASC";
    }

    private Integer extractOrderStatus(String q) {
        if (q.contains("待付款")) return 0;
        if (q.contains("待发货")) return 1;
        if (q.contains("已发货")) return 2;
        if (q.contains("已完成")) return 3;
        if (q.contains("已关闭")) return 4;
        if (q.contains("无效")) return 5;
        return null;
    }

    private int extractTopN(String q) {
        Matcher m = TOP_N_PATTERN.matcher(q);
        if (m.find()) {
            int n = Integer.parseInt(m.group(1));
            return Math.max(1, Math.min(n, 20));
        }
        return 5;
    }

    private boolean containsAny(String text, String... keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) return true;
        }
        return false;
    }

    private String escapeJson(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private <T extends Throwable> T findCause(Throwable ex, Class<T> type) {
        Throwable cur = ex;
        while (cur != null) {
            if (type.isInstance(cur)) {
                return type.cast(cur);
            }
            cur = cur.getCause();
        }
        return null;
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
