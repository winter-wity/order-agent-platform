package com.fitllm.orderagent.controller;

import com.fitllm.orderagent.agent.AgentBudgetGuard;
import com.fitllm.orderagent.agent.ChatBiConversationService;
import com.fitllm.orderagent.cache.StatsCacheService;
import com.fitllm.orderagent.common.ApiResponse;
import com.fitllm.orderagent.domain.entity.ToolCallLog;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.security.ForbiddenException;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.semantic.MetricDefinition;
import com.fitllm.orderagent.semantic.MetricDefinitionRegistry;
import com.fitllm.orderagent.service.EvalSuiteService;
import com.fitllm.orderagent.service.SafeSqlQueryService;
import com.fitllm.orderagent.service.ToolCallLogService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * SuperSonic 风格 ChatBI 智能问数、口径字典、追踪审计、EXPLAIN 诊断、缓存观测与评测接口。
 */
@RestController
@RequestMapping("/api/chatbi")
public class ChatBiController {

    private final ChatBiConversationService conversations;
    private final MetricDefinitionRegistry metricRegistry;
    private final ToolCallLogService toolCallLogService;
    private final EvalSuiteService evalSuiteService;
    private final SafeSqlQueryService safeSqlQueryService;
    private final StatsCacheService statsCacheService;
    private final AgentBudgetGuard agentBudgetGuard;
    private final boolean evalEndpointEnabled;
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    public ChatBiController(ChatBiConversationService conversations,
                            MetricDefinitionRegistry metricRegistry,
                            ToolCallLogService toolCallLogService,
                            EvalSuiteService evalSuiteService,
                            SafeSqlQueryService safeSqlQueryService,
                            StatsCacheService statsCacheService,
                            AgentBudgetGuard agentBudgetGuard,
                            com.fasterxml.jackson.databind.ObjectMapper json,
                            @Value("${eval.endpoint.enabled:false}") boolean evalEndpointEnabled) {
        this.conversations = conversations;
        this.metricRegistry = metricRegistry;
        this.toolCallLogService = toolCallLogService;
        this.evalSuiteService = evalSuiteService;
        this.safeSqlQueryService = safeSqlQueryService;
        this.statsCacheService = statsCacheService;
        this.agentBudgetGuard = agentBudgetGuard;
        this.json = json;
        this.evalEndpointEnabled = evalEndpointEnabled;
    }

    public record AskRequest(String question, String conversationId) {}
    public record ExplainRequest(String sql) {}

    @PostMapping("/ask")
    public ApiResponse<ChatBiResponse> ask(@RequestBody(required=false) AskRequest request) {
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw new IllegalArgumentException("请输入运营问题。");
        }
        return ApiResponse.success(conversations.ask(request.question(), request.conversationId()));
    }

    // 同一 Servlet 线程流式写入，沿用已认证的租户和预算上下文。
    @PostMapping(value="/ask/stream", produces="text/event-stream")
    public void stream(@RequestBody(required=false) AskRequest request, jakarta.servlet.http.HttpServletResponse response)
            throws java.io.IOException {
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw new IllegalArgumentException("请输入运营问题。");
        }
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control","no-store");
        response.setHeader("X-Accel-Buffering","no");
        var writer = response.getWriter();
        try {
            try {
                var result = conversations.ask(request.question(), request.conversationId(),
                        event -> emit(writer, "step", event));
                if ("BUDGET_EXCEEDED".equals(result.getRouteType())) {
                    emit(writer, "failure", Map.of("code", 429, "message", "本次问数超出预算，已停止执行。"));
                    return;
                }
                emit(writer, "result", ApiResponse.success(result));
            } catch (RuntimeException ex) {
                if (ex instanceof ClientDisconnected) return;
                if (!response.isCommitted()) {
                    response.reset();
                    throw ex;
                }
                if (writer.checkError()) return;
                int code = ex instanceof com.fitllm.orderagent.common.ConflictException ? 409
                        : ex instanceof com.fitllm.orderagent.agent.BudgetExceededException ? 429
                        : ex instanceof IllegalArgumentException ? 400 : 500;
                String message = switch (code) {
                    case 400 -> "请核对问题和会话。";
                    case 409 -> "本会话已有问题在处理中。";
                    case 429 -> "本次问数超出预算，已停止执行。";
                    default -> "本次问数未完成，请稍后重试。";
                };
                emit(writer, "failure", Map.of("code", code, "message", message));
            }
        } catch (ClientDisconnected ignored) {
            // 写终止事件时客户端也可能恰好断开。
        }
    }

    private static final class ClientDisconnected extends java.util.concurrent.CancellationException {}

    private void emit(java.io.PrintWriter out,String name,Object payload) {
        try {
            out.print("event: "+name+"\ndata: "+json.writeValueAsString(payload)+"\n\n");
            if (out.checkError()) throw new ClientDisconnected();
        } catch(com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("事件序列化失败",ex);
        }
    }

    @GetMapping("/metrics")
    public ApiResponse<List<MetricDefinition>> metrics() {
        return ApiResponse.success(metricRegistry.getAll());
    }

    @GetMapping("/traces")
    public ApiResponse<List<ToolCallLog>> traces(@RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.success(toolCallLogService.listRecent(limit));
    }

    /**
     * 跨商户回归评测入口（双重安全锁）：
     * 1. 仅在隔离演示环境（eval.endpoint.enabled=true）开启；
     * 2. 仅允许具备 evalAdmin 角色的评测管理员调用，普通单店商户直接返回 403！
     */
    @PostMapping("/eval/run")
    public ApiResponse<Map<String, Object>> runEval() {
        if (!evalEndpointEnabled) {
            throw new ForbiddenException("当前环境已禁用跨商户评测入口（仅限隔离演示/测试环境开启）");
        }
        if (!MerchantContextHolder.isEvalAdmin()) {
            throw new ForbiddenException(
                    "越权拒绝：普通商户账号 [" + MerchantContextHolder.getPrincipalUsername()
                            + "] 无权触发跨商户评测，请使用集团评测管理员账号");
        }
        return ApiResponse.success(evalSuiteService.runFullSuite());
    }

    @PostMapping("/explain")
    public ApiResponse<Map<String, Object>> explain(@RequestBody ExplainRequest request) {
        String sql = (request != null) ? request.sql() : "";
        return ApiResponse.success(safeSqlQueryService.explainSafeSql(sql));
    }

    @GetMapping("/cache/metrics")
    public ApiResponse<Map<String, Object>> cacheMetrics() {
        return ApiResponse.success(statsCacheService.getMetricsSnapshot());
    }

    /** 当前商户当日 Token 消耗、剩余配额与单请求预算观测接口 */
    @GetMapping("/budget/usage")
    public ApiResponse<Map<String, Object>> budgetUsage() {
        return ApiResponse.success(agentBudgetGuard.getMerchantUsageSnapshot(MerchantContextHolder.getMerchantId()));
    }
}
