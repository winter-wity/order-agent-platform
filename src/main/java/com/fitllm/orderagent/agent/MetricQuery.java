package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;

import java.time.LocalDate;
import java.time.YearMonth;

/** 只携带固定统计工具的生效参数，不保存历史 SQL、用户原文、模型回复或查询数据。 */
record MetricQuery(String tool, LocalDate start, LocalDate end, Integer status,
                   boolean excludeDeleted, Integer limit) {
    private record Args(LocalDate startDate, LocalDate endDate, Integer status,
                        Boolean excludeDeleted, Integer limit) {}

    static MetricQuery fromResult(ChatBiResponse reply, ObjectMapper mapper) {
        var calls = reply.getToolInvocations();
        if (!reply.isSuccess() || calls == null || calls.size() != 1) return null;
        var call = calls.get(0);
        if (!call.success()) return null;
        // 规则模式和真实模型共用同一份服务端工具事件，不从自然语言猜参数。
        return switch (call.toolName()) {
            case "countAndSumOrders", "dailyOrderTrend", "categorySales", "topProducts" -> {
                try {
                    Args a = mapper.readValue(call.arguments(), Args.class);
                    yield new MetricQuery(call.toolName(), a.startDate(), a.endDate(), a.status(),
                            !Boolean.FALSE.equals(a.excludeDeleted()), a.limit());
                } catch (JsonProcessingException malformed) {
                    yield null; // 不继承无法还原的参数
                }
            }
            default -> null;
        };
    }

    boolean wholeMonth() {
        return start != null && end != null && start.getDayOfMonth() == 1
                && end.equals(YearMonth.from(start).atEndOfMonth());
    }

    MetricQuery inMonth(YearMonth month) {
        return new MetricQuery(tool, month.atDay(1), month.atEndOfMonth(), status, excludeDeleted, limit);
    }
}
