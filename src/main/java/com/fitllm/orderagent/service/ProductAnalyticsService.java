package com.fitllm.orderagent.service;

import com.fitllm.orderagent.domain.query.DateWindow;
import com.fitllm.orderagent.domain.vo.ProductQuantityChange;
import com.fitllm.orderagent.domain.vo.ProductStatusCount;
import com.fitllm.orderagent.mapper.ProductAnalyticsMapper;
import com.fitllm.orderagent.security.MerchantContextHolder;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 商品销量环比下滑与订单状态分布分析服务（V4：统一落实服务端可信 merchantId 隔离）。
 */
@Service
public class ProductAnalyticsService {

    public static final int MAX_PRODUCTS = 20;

    private final ProductAnalyticsMapper mapper;

    public ProductAnalyticsService(ProductAnalyticsMapper mapper) {
        this.mapper = mapper;
    }

    public List<ProductQuantityChange> findLargestDeclines(DateWindow previous, DateWindow current, int limit) {
        long merchantId = MerchantContextHolder.getMerchantId();
        if (previous.toExclusive().isAfter(current.from())) {
            throw new IllegalArgumentException("前期必须在本期之前，两个日期区间不能重叠");
        }
        if (limit < 1 || limit > MAX_PRODUCTS) {
            throw new IllegalArgumentException("返回商品数必须在 1 到 " + MAX_PRODUCTS + " 之间");
        }
        return mapper.selectLargestDeclines(
                merchantId,
                previous.from().atStartOfDay(), previous.toExclusive().atStartOfDay(),
                current.from().atStartOfDay(), current.toExclusive().atStartOfDay(),
                limit);
    }

    public List<ProductStatusCount> getStatusDistribution(List<Long> productIds, DateWindow window) {
        long merchantId = MerchantContextHolder.getMerchantId();
        if (productIds == null || productIds.isEmpty() || productIds.size() > MAX_PRODUCTS
                || productIds.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new IllegalArgumentException("请提供 1 到 " + MAX_PRODUCTS + " 个有效的商品 ID");
        }
        List<Long> distinctProductIds = productIds.stream().distinct().toList();
        return mapper.countOrdersByProductAndStatus(
                merchantId,
                distinctProductIds,
                window.from().atStartOfDay(),
                window.toExclusive().atStartOfDay());
    }
}
