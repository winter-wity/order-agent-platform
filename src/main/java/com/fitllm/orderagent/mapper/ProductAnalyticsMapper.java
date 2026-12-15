package com.fitllm.orderagent.mapper;

import com.fitllm.orderagent.domain.vo.ProductQuantityChange;
import com.fitllm.orderagent.domain.vo.ProductStatusCount;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface ProductAnalyticsMapper {

    List<ProductQuantityChange> selectLargestDeclines(
            @Param("merchantId") long merchantId,
            @Param("previousFrom") LocalDateTime previousFrom,
            @Param("previousTo") LocalDateTime previousTo,
            @Param("currentFrom") LocalDateTime currentFrom,
            @Param("currentTo") LocalDateTime currentTo,
            @Param("limit") int limit);

    List<ProductStatusCount> countOrdersByProductAndStatus(
            @Param("merchantId") long merchantId,
            @Param("productIds") List<Long> productIds,
            @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to);
}
