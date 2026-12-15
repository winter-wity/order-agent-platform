package com.fitllm.orderagent.mapper;

import com.fitllm.orderagent.domain.entity.ToolCallLog;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** AI 工具调用追踪审计日志 Mapper */
public interface ToolCallLogMapper {

    int insert(ToolCallLog log);

    List<ToolCallLog> selectRecentByMerchant(@Param("merchantId") long merchantId,
                                             @Param("limit") int limit);
}
