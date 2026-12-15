package com.fitllm.orderagent.mapper;

import com.fitllm.orderagent.domain.entity.OmsOrder;
import com.fitllm.orderagent.domain.vo.CategorySalesItem;
import com.fitllm.orderagent.domain.vo.DailyOrderTrendItem;
import com.fitllm.orderagent.domain.vo.OrderSummaryRow;
import com.fitllm.orderagent.domain.vo.TopProductStatItem;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 订单多维运营统计 Mapper（强制带 merchantId 租户隔离）。
 */
public interface OmsOrderMapper {

    OrderSummaryRow summarizeOrders(@Param("merchantId") long merchantId,
                                    @Param("startDateTime") LocalDateTime startDateTime,
                                    @Param("endDateTimeExclusive") LocalDateTime endDateTimeExclusive,
                                    @Param("status") Integer status,
                                    @Param("excludeDeleted") boolean excludeDeleted);

    List<DailyOrderTrendItem> selectDailyTrend(@Param("merchantId") long merchantId,
                                               @Param("startDateTime") LocalDateTime startDateTime,
                                               @Param("endDateTimeExclusive") LocalDateTime endDateTimeExclusive,
                                               @Param("status") Integer status,
                                               @Param("excludeDeleted") boolean excludeDeleted);

    List<TopProductStatItem> selectTopProducts(@Param("merchantId") long merchantId,
                                               @Param("startDateTime") LocalDateTime startDateTime,
                                               @Param("endDateTimeExclusive") LocalDateTime endDateTimeExclusive,
                                               @Param("excludeDeleted") boolean excludeDeleted,
                                               @Param("limit") int limit);

    List<CategorySalesItem> selectCategorySales(@Param("merchantId") long merchantId,
                                                @Param("startDateTime") LocalDateTime startDateTime,
                                                @Param("endDateTimeExclusive") LocalDateTime endDateTimeExclusive,
                                                @Param("excludeDeleted") boolean excludeDeleted);

    List<OmsOrder> selectOrdersByMerchant(@Param("merchantId") long merchantId,
                                          @Param("status") Integer status,
                                          @Param("excludeDeleted") boolean excludeDeleted,
                                          @Param("limit") int limit,
                                          @Param("offset") int offset);
}
