package com.fitllm.orderagent.domain.vo;

import com.fitllm.orderagent.agent.ToolInvocationRecorder;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * SuperSonic 风格 ChatBI 问数统一响应体（V5：透明区分查询预览 vs 真实执行 SQL + 工具调用事件轨迹）。
 */
public class ChatBiResponse {
    private List<com.fitllm.orderagent.agent.AnalysisTrace.Event> steps = List.of();
    public List<com.fitllm.orderagent.agent.AnalysisTrace.Event> getSteps() { return steps; }
    public void setSteps(List<com.fitllm.orderagent.agent.AnalysisTrace.Event> value) { steps=List.copyOf(value); }

    private String traceId;
    private long merchantId;
    private String merchantName;
    private String question;
    private boolean success;
    private String answer;

    /**
     * 路由方式：
     * - TOOL：规则路由命中确定性业务工具
     * - NL2SQL：受控安全 SQL 兜底
     * - CLARIFY：无法识别意图或时间范围模糊，要求用户澄清（绝不返回错数）
     * - BLOCKED：安全护栏拦截
     * - REFUSED：模型主动拒绝访问，未调用工具
     * - LLM_TOOL_CALLED / LLM_TOOL_FAILED / LLM_DIRECT_ANSWER：真实大模型分支依据真实工具事件判定
     */
    private String routeType;
    private String toolName;
    private String toolArgs;
    private String mapperId;
    private String engineMode;
    private int attemptCount;
    private boolean cacheHit;
    private long latencyMs;
    private int inputTokens;
    private int outputTokens;
    private int totalTokens;
    private BigDecimal estimatedCostYuan = BigDecimal.ZERO;

    private String metricName;
    private String metricFormula;
    private String appliedFilters;
    /** 精确反映生效参数的 SQL（固定工具时 sqlIsPreview=true 标为查询预览，NL2SQL 时为数据库真实执行语句） */
    private String executedSql;
    private boolean sqlIsPreview;
    private String securityAuditNote;

    private String chartType; // KPI / LINE / BAR / TABLE
    private List<Map<String, Object>> kpiCards;
    private List<Map<String, Object>> tableRows;
    private List<String> columns;
    private List<ToolInvocationRecorder.ToolInvocationRecord> toolInvocations;
    private Object structuredResult;
    private List<?> planningAttempts = List.of();
    public List<?> getPlanningAttempts() { return planningAttempts; }
    public void setPlanningAttempts(List<?> attempts) { planningAttempts = List.copyOf(attempts); }

    public String getTraceId() { return traceId; }
    public void setTraceId(String traceId) { this.traceId = traceId; }

    public long getMerchantId() { return merchantId; }
    public void setMerchantId(long merchantId) { this.merchantId = merchantId; }

    public String getMerchantName() { return merchantName; }
    public void setMerchantName(String merchantName) { this.merchantName = merchantName; }

    public String getQuestion() { return question; }
    public void setQuestion(String question) { this.question = question; }

    public boolean isSuccess() { return success; }
    public void setSuccess(boolean success) { this.success = success; }

    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }

    public String getRouteType() { return routeType; }
    public void setRouteType(String routeType) { this.routeType = routeType; }

    public String getToolName() { return toolName; }
    public void setToolName(String toolName) { this.toolName = toolName; }

    public String getToolArgs() { return toolArgs; }
    public void setToolArgs(String toolArgs) { this.toolArgs = toolArgs; }

    public String getMapperId() { return mapperId; }
    public void setMapperId(String mapperId) { this.mapperId = mapperId; }

    public String getEngineMode() { return engineMode; }
    public void setEngineMode(String engineMode) { this.engineMode = engineMode; }

    public int getAttemptCount() { return attemptCount; }
    public void setAttemptCount(int attemptCount) { this.attemptCount = attemptCount; }

    public boolean isCacheHit() { return cacheHit; }
    public void setCacheHit(boolean cacheHit) { this.cacheHit = cacheHit; }

    public long getLatencyMs() { return latencyMs; }
    public void setLatencyMs(long latencyMs) { this.latencyMs = latencyMs; }

    public int getInputTokens() { return inputTokens; }
    public void setInputTokens(int inputTokens) { this.inputTokens = inputTokens; }

    public int getOutputTokens() { return outputTokens; }
    public void setOutputTokens(int outputTokens) { this.outputTokens = outputTokens; }

    public int getTotalTokens() { return totalTokens; }
    public void setTotalTokens(int totalTokens) { this.totalTokens = totalTokens; }

    public BigDecimal getEstimatedCostYuan() { return estimatedCostYuan; }
    public void setEstimatedCostYuan(BigDecimal estimatedCostYuan) { this.estimatedCostYuan = estimatedCostYuan; }

    public String getMetricName() { return metricName; }
    public void setMetricName(String metricName) { this.metricName = metricName; }

    public String getMetricFormula() { return metricFormula; }
    public void setMetricFormula(String metricFormula) { this.metricFormula = metricFormula; }

    public String getAppliedFilters() { return appliedFilters; }
    public void setAppliedFilters(String appliedFilters) { this.appliedFilters = appliedFilters; }

    public String getExecutedSql() { return executedSql; }
    public void setExecutedSql(String executedSql) { this.executedSql = executedSql; }

    public boolean isSqlIsPreview() { return sqlIsPreview; }
    public void setSqlIsPreview(boolean sqlIsPreview) { this.sqlIsPreview = sqlIsPreview; }

    public String getSecurityAuditNote() { return securityAuditNote; }
    public void setSecurityAuditNote(String securityAuditNote) { this.securityAuditNote = securityAuditNote; }

    public String getChartType() { return chartType; }
    public void setChartType(String chartType) { this.chartType = chartType; }

    public List<Map<String, Object>> getKpiCards() { return kpiCards; }
    public void setKpiCards(List<Map<String, Object>> kpiCards) { this.kpiCards = kpiCards; }

    public List<Map<String, Object>> getTableRows() { return tableRows; }
    public void setTableRows(List<Map<String, Object>> tableRows) { this.tableRows = tableRows; }

    public List<String> getColumns() { return columns; }
    public void setColumns(List<String> columns) { this.columns = columns; }

    public List<ToolInvocationRecorder.ToolInvocationRecord> getToolInvocations() { return toolInvocations; }
    public void setToolInvocations(List<ToolInvocationRecorder.ToolInvocationRecord> toolInvocations) {
        this.toolInvocations = toolInvocations;
    }

    public Object getStructuredResult() { return structuredResult; }
    public void setStructuredResult(Object structuredResult) { this.structuredResult = structuredResult; }
}
