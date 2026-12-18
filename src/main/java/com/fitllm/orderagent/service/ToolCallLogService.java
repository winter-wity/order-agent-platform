package com.fitllm.orderagent.service;

import com.fitllm.orderagent.domain.entity.ToolCallLog;
import com.fitllm.orderagent.mapper.ToolCallLogMapper;
import com.fitllm.orderagent.security.MerchantContextHolder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * AI 工具调用追踪审计服务（对应 ai_tool_call_log）。
 */
@Service
public class ToolCallLogService {

    private final ToolCallLogMapper toolCallLogMapper;

    public ToolCallLogService(ToolCallLogMapper toolCallLogMapper) {
        this.toolCallLogMapper = toolCallLogMapper;
    }

    public void record(ToolCallLog log) {
        if (log.getCreateTime() == null) {
            log.setCreateTime(LocalDateTime.now());
        }
        if (log.getAttemptCount() == null || log.getAttemptCount() < 0) {
            log.setAttemptCount(1);
        }
        if (log.getCacheHit() == null) {
            log.setCacheHit(false);
        }
        if (log.getInputTokens() == null) {
            log.setInputTokens(0);
        }
        if (log.getOutputTokens() == null) {
            log.setOutputTokens(0);
        }
        if (log.getTotalTokens() == null) {
            log.setTotalTokens(log.getInputTokens() + log.getOutputTokens());
        }
        if (log.getEstimatedCostYuan() == null) {
            log.setEstimatedCostYuan(java.math.BigDecimal.ZERO);
        }
        toolCallLogMapper.insert(log);
    }

    public List<ToolCallLog> listRecent(int limit) {
        long merchantId = MerchantContextHolder.getMerchantId();
        int safeLimit = Math.max(1, Math.min(limit, 50));
        return toolCallLogMapper.selectRecentByMerchant(merchantId, safeLimit);
    }
}
