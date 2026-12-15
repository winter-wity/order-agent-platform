package com.fitllm.orderagent.service;

import com.fitllm.orderagent.domain.entity.OmsOrder;
import com.fitllm.orderagent.domain.query.CategorySalesQuery;
import com.fitllm.orderagent.domain.query.OrderCountQuery;
import com.fitllm.orderagent.domain.vo.CategorySalesResult;
import com.fitllm.orderagent.domain.vo.DailyOrderTrendItem;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.domain.vo.TopProductStatItem;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

/**
 * 商户运营统计业务接口（HTTP Controller 与 LangChain4j @Tool 共用同一套校验和口径）。
 */
public interface OrderStatsService {

    OrderCountResult countOrders(OrderCountQuery query);

    List<DailyOrderTrendItem> getDailyTrend(LocalDate startDate, LocalDate endDate,
                                            Integer status, Boolean excludeDeleted);

    List<TopProductStatItem> getTopProducts(LocalDate startDate, LocalDate endDate, Integer limit);

    // 额外读取一行检测截断，不能拿不完整的热销榜计算净变化贡献。
    int MAX_ANALYSIS_PRODUCTS = 2000;
    List<TopProductStatItem> getMonthlyProductSales(YearMonth month, boolean excludeDeleted);

    CategorySalesResult getCategorySales(CategorySalesQuery query);

    List<OmsOrder> listOrders(int page, int size);

    default List<OmsOrder> listAllOrders() {
        return listOrders(1, 20);
    }
}
