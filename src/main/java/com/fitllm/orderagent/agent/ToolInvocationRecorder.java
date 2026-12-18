package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.List;

/**
 * 请求级真实工具调用事件采集器（基于 ThreadLocal）。
 *
 * 作用：
 * 真实记录每一次 @Tool 方法实际被调用的工具名、入参、Mapper 标识、SQL/预览、
 * 是否命中缓存、是否成功、异常信息以及强类型结构化查询结果（供前端与评测器做精确数值断言，
 * 杜绝自由文本子串匹配的假阳性）。
 */
public final class ToolInvocationRecorder {

    public record ToolInvocationRecord(
            String toolName,
            String arguments,
            String mapperId,
            String sqlOrPreview,
            boolean sqlIsPreview,
            boolean cacheHit,
            int attemptCount,
            boolean success,
            long latencyMs,
            String errorMessage,
            @JsonIgnore Object structuredResult,
            String violationCode
    ) {
        public ToolInvocationRecord(
                String toolName, String arguments, String mapperId, String sqlOrPreview,
                boolean sqlIsPreview, boolean cacheHit, int attemptCount, boolean success,
                long latencyMs, String errorMessage, Object structuredResult) {
            this(toolName, arguments, mapperId, sqlOrPreview, sqlIsPreview, cacheHit,
                    attemptCount, success, latencyMs, errorMessage, structuredResult, null);
        }

        public ToolInvocationRecord(
                String toolName,
                String arguments,
                String mapperId,
                String sqlOrPreview,
                boolean sqlIsPreview,
                boolean cacheHit,
                int attemptCount,
                boolean success,
                long latencyMs,
                String errorMessage) {
            this(toolName, arguments, mapperId, sqlOrPreview, sqlIsPreview,
                    cacheHit, attemptCount, success, latencyMs, errorMessage, null);
        }
    }

    private static final ThreadLocal<List<ToolInvocationRecord>> RECORDS = new ThreadLocal<>();

    private ToolInvocationRecorder() {
    }

    public static void start() {
        RECORDS.set(new ArrayList<>());
    }

    public static void record(ToolInvocationRecord record) {
        AnalysisTrace.checkActive();
        List<ToolInvocationRecord> list = RECORDS.get();
        if (list != null) {
            list.add(record);
            AnalysisTrace.step("工具",record.toolName()+" · "+(record.success()?"成功":"失败")+" · "+record.latencyMs()+" ms");
        }
    }

    public static List<ToolInvocationRecord> snapshot() {
        List<ToolInvocationRecord> list = RECORDS.get();
        return list == null ? List.of() : List.copyOf(list);
    }

    public static void clear() {
        RECORDS.remove();
    }
}
