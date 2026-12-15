package com.fitllm.orderagent.service.impl;

import com.fitllm.orderagent.cache.StatsCacheService;
import com.fitllm.orderagent.domain.entity.OmsOrder;
import com.fitllm.orderagent.domain.query.CategorySalesQuery;
import com.fitllm.orderagent.domain.query.OrderCountQuery;
import com.fitllm.orderagent.domain.vo.CategorySalesItem;
import com.fitllm.orderagent.domain.vo.CategorySalesResult;
import com.fitllm.orderagent.domain.vo.DailyOrderTrendItem;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.domain.vo.OrderSummaryRow;
import com.fitllm.orderagent.domain.vo.TopProductStatItem;
import com.fitllm.orderagent.enums.OrderStatusEnum;
import com.fitllm.orderagent.mapper.OmsOrderMapper;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.service.OrderStatsService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;

/**
 * 订单多维运营统计实现（V3 生产加固版：接入租户隔离缓存 + SingleFlight 防缓存击穿）。
 */
@Service
public class OrderStatsServiceImpl implements OrderStatsService {

    private final OmsOrderMapper omsOrderMapper;
    private final StatsCacheService statsCacheService;

    public OrderStatsServiceImpl(OmsOrderMapper omsOrderMapper,
                                 StatsCacheService statsCacheService) {
        this.omsOrderMapper = omsOrderMapper;
        this.statsCacheService = statsCacheService;
    }

    @Override
    public OrderCountResult countOrders(OrderCountQuery query) {
        OrderCountQuery safeQuery = (query == null) ? new OrderCountQuery() : query;
        long merchantId = MerchantContextHolder.getMerchantId();

        LocalDate startDate = safeQuery.getStartDate();
        LocalDate endDate = safeQuery.getEndDate();
        Integer status = safeQuery.getStatus();

        validateDateRange(startDate, endDate);
        OrderStatusEnum statusEnum = validateStatus(status);
        boolean excludeDeleted = (safeQuery.getExcludeDeleted() == null) || safeQuery.getExcludeDeleted();

        // 租户隔离缓存 Key，彻底防止商户 1001 和 1002 串缓存
        String cacheKey = String.format("stats:m:%d:count:%s:%s:%s:%s",
                merchantId, startDate, endDate, status, excludeDeleted);

        StatsCacheService.CacheFetchResult<OrderCountResult> fetched = statsCacheService.getOrLoad(
                cacheKey,
                () -> loadOrderCountFromDb(merchantId, startDate, endDate, status, statusEnum, excludeDeleted),
                false
        );

        // 复制返回对象并准确标记本次调用是否命中缓存（避免污染缓存里的原对象状态）
        return copyWithCacheFlag(fetched.value(), fetched.cacheHit());
    }

    private OrderCountResult loadOrderCountFromDb(long merchantId, LocalDate startDate, LocalDate endDate,
                                                  Integer status, OrderStatusEnum statusEnum, boolean excludeDeleted) {
        LocalDateTime startDateTime = (startDate != null) ? startDate.atStartOfDay() : null;
        LocalDateTime endDateTimeExclusive = (endDate != null) ? endDate.plusDays(1).atStartOfDay() : null;

        OrderSummaryRow row = omsOrderMapper.summarizeOrders(
                merchantId, startDateTime, endDateTimeExclusive, status, excludeDeleted);

        long count = (row != null) ? row.getOrderCount() : 0L;
        BigDecimal totalPay = (row != null && row.getTotalPayAmount() != null)
                ? row.getTotalPayAmount().setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal avgOrder = (count > 0)
                ? totalPay.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

        OrderCountResult result = new OrderCountResult();
        result.setMerchantId(merchantId);
        result.setOrderCount(count);
        result.setTotalPayAmount(totalPay);
        result.setAvgOrderAmount(avgOrder);
        result.setStartDate(startDate);
        result.setEndDate(endDate);
        result.setStatus(status);
        result.setStatusDesc(statusEnum != null ? statusEnum.getDesc() : "全部状态");
        result.setExcludeDeleted(excludeDeleted);
        result.setCacheHit(false);
        result.setMetricRule(buildMetricRule(merchantId, excludeDeleted));
        result.setExecutedSqlPreview(buildSqlPreview(merchantId, startDateTime, endDateTimeExclusive, status, excludeDeleted));
        return result;
    }

    private OrderCountResult copyWithCacheFlag(OrderCountResult src, boolean cacheHit) {
        OrderCountResult copy = new OrderCountResult();
        copy.setMerchantId(src.getMerchantId());
        copy.setOrderCount(src.getOrderCount());
        copy.setTotalPayAmount(src.getTotalPayAmount());
        copy.setAvgOrderAmount(src.getAvgOrderAmount());
        copy.setStartDate(src.getStartDate());
        copy.setEndDate(src.getEndDate());
        copy.setStatus(src.getStatus());
        copy.setStatusDesc(src.getStatusDesc());
        copy.setExcludeDeleted(src.isExcludeDeleted());
        copy.setCacheHit(cacheHit);
        copy.setMetricRule(src.getMetricRule());
        copy.setExecutedSqlPreview(src.getExecutedSqlPreview());
        return copy;
    }

    @Override
    public List<DailyOrderTrendItem> getDailyTrend(LocalDate startDate, LocalDate endDate,
                                                   Integer status, Boolean excludeDeleted) {
        long merchantId = MerchantContextHolder.getMerchantId();
        validateDateRange(startDate, endDate);
        validateStatus(status);
        boolean effectiveExcludeDeleted = (excludeDeleted == null) || excludeDeleted;

        String cacheKey = String.format("stats:m:%d:trend:%s:%s:%s:%s",
                merchantId, startDate, endDate, status, effectiveExcludeDeleted);

        return statsCacheService.getOrLoad(cacheKey, () -> {
            LocalDateTime startDateTime = (startDate != null) ? startDate.atStartOfDay() : null;
            LocalDateTime endDateTimeExclusive = (endDate != null) ? endDate.plusDays(1).atStartOfDay() : null;
            return omsOrderMapper.selectDailyTrend(
                    merchantId, startDateTime, endDateTimeExclusive, status, effectiveExcludeDeleted);
        }, false).value();
    }

    @Override
    public List<TopProductStatItem> getTopProducts(LocalDate startDate, LocalDate endDate, Integer limit) {
        long merchantId = MerchantContextHolder.getMerchantId();
        validateDateRange(startDate, endDate);
        int safeLimit = (limit == null) ? 5 : limit;
        if (safeLimit < 1 || safeLimit > 20) {
            throw new IllegalArgumentException("排行条数 limit 必须在 1~20 之间");
        }
        String cacheKey = String.format("stats:m:%d:top:%s:%s:%d", merchantId, startDate, endDate, safeLimit);
        return statsCacheService.getOrLoad(cacheKey, () -> {
            LocalDateTime startDateTime = (startDate != null) ? startDate.atStartOfDay() : null;
            LocalDateTime endDateTimeExclusive = (endDate != null) ? endDate.plusDays(1).atStartOfDay() : null;
            return omsOrderMapper.selectTopProducts(merchantId, startDateTime, endDateTimeExclusive, true, safeLimit);
        }, false).value();
    }

    @Override
    public List<TopProductStatItem> getMonthlyProductSales(YearMonth month, boolean excludeDeleted) {
        return omsOrderMapper.selectTopProducts(MerchantContextHolder.getMerchantId(),
                month.atDay(1).atStartOfDay(), month.plusMonths(1).atDay(1).atStartOfDay(),
                excludeDeleted, MAX_ANALYSIS_PRODUCTS + 1);
    }

    @Override
    public CategorySalesResult getCategorySales(CategorySalesQuery query) {
        CategorySalesQuery safeQuery = (query == null) ? new CategorySalesQuery() : query;
        long merchantId = MerchantContextHolder.getMerchantId();
        LocalDate startDate = safeQuery.getStartDate();
        LocalDate endDate = safeQuery.getEndDate();
        validateDateRange(startDate, endDate);
        boolean excludeDeleted = (safeQuery.getExcludeDeleted() == null) || safeQuery.getExcludeDeleted();

        String cacheKey = String.format("stats:m:%d:cat:%s:%s:%s",
                merchantId, startDate, endDate, excludeDeleted);

        StatsCacheService.CacheFetchResult<CategorySalesResult> fetched = statsCacheService.getOrLoad(
                cacheKey,
                () -> loadCategorySalesFromDb(merchantId, startDate, endDate, excludeDeleted),
                false
        );

        CategorySalesResult src = fetched.value();
        CategorySalesResult copy = new CategorySalesResult();
        copy.setMerchantId(src.getMerchantId());
        copy.setStartDate(src.getStartDate());
        copy.setEndDate(src.getEndDate());
        copy.setExcludeDeleted(src.isExcludeDeleted());
        copy.setCacheHit(fetched.cacheHit());
        copy.setTotalQuantity(src.getTotalQuantity());
        copy.setTotalSalesAmount(src.getTotalSalesAmount());
        copy.setMetricRule(src.getMetricRule());
        copy.setExecutedSqlPreview(src.getExecutedSqlPreview());
        copy.setItems(src.getItems());
        return copy;
    }

    private CategorySalesResult loadCategorySalesFromDb(long merchantId, LocalDate startDate,
                                                        LocalDate endDate, boolean excludeDeleted) {
        LocalDateTime startDateTime = (startDate != null) ? startDate.atStartOfDay() : null;
        LocalDateTime endDateTimeExclusive = (endDate != null) ? endDate.plusDays(1).atStartOfDay() : null;

        List<CategorySalesItem> items = omsOrderMapper.selectCategorySales(
                merchantId, startDateTime, endDateTimeExclusive, excludeDeleted);

        long totalQty = 0L;
        BigDecimal totalSales = BigDecimal.ZERO;
        for (CategorySalesItem item : items) {
            totalQty += item.getTotalQuantity();
            if (item.getTotalSalesAmount() != null) {
                item.setTotalSalesAmount(item.getTotalSalesAmount().setScale(2, RoundingMode.HALF_UP));
                totalSales = totalSales.add(item.getTotalSalesAmount());
            } else {
                item.setTotalSalesAmount(BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
            }
        }
        totalSales = totalSales.setScale(2, RoundingMode.HALF_UP);

        CategorySalesResult res = new CategorySalesResult();
        res.setMerchantId(merchantId);
        res.setStartDate(startDate);
        res.setEndDate(endDate);
        res.setExcludeDeleted(excludeDeleted);
        res.setCacheHit(false);
        res.setTotalQuantity(totalQty);
        res.setTotalSalesAmount(totalSales);
        res.setItems(items);
        res.setMetricRule("服务端授权租户 merchant_id=" + merchantId
                + "；按 o.create_time（下单时间）左闭右开统计；排除已关闭/无效订单(status NOT IN (4,5))；"
                + (excludeDeleted ? "排除逻辑删除(o.delete_status = 0)；" : "含已删除订单；")
                + "销售额 = SUM(i.product_price * i.product_quantity)（按下单单价估算，不含优惠券分摊与独立退款冲减）");
        res.setExecutedSqlPreview(buildCategorySalesSqlPreview(
                merchantId, startDateTime, endDateTimeExclusive, excludeDeleted));
        return res;
    }

    private String buildCategorySalesSqlPreview(long merchantId, LocalDateTime start,
                                                LocalDateTime endExclusive, boolean excludeDeleted) {
        StringBuilder sb = new StringBuilder(
                "SELECT i.product_category AS category_name, COUNT(DISTINCT o.id) AS order_count, "
                        + "COALESCE(SUM(i.product_quantity), 0) AS total_quantity, "
                        + "COALESCE(SUM(i.product_price * i.product_quantity), 0) AS total_sales_amount "
                        + "FROM oms_order o INNER JOIN oms_order_item i ON o.id = i.order_id AND o.merchant_id = i.merchant_id "
                        + "WHERE o.merchant_id = ").append(merchantId);
        if (excludeDeleted) {
            sb.append(" AND o.delete_status = 0");
        }
        sb.append(" AND o.status NOT IN (4, 5)");
        if (start != null) {
            sb.append(" AND o.create_time >= '").append(start).append("'");
        }
        if (endExclusive != null) {
            sb.append(" AND o.create_time < '").append(endExclusive).append("'");
        }
        sb.append(" GROUP BY i.product_category ORDER BY total_sales_amount DESC, total_quantity DESC, i.product_category ASC");
        return sb.toString();
    }

    /** 与 SqlSecurityGuard.MAX_OFFSET 保持完全一致的深分页上限，杜绝深分页全表扫描拖垮数据库 */
    public static final int MAX_LIST_OFFSET = 1000;

    @Override
    public List<OmsOrder> listOrders(int page, int size) {
        if (page < 1) {
            throw new IllegalArgumentException("分页页码 page 必须 >= 1");
        }
        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("每页条数 size 必须在 1~100 之间");
        }
        long offsetLong = (long) (page - 1) * size;
        if (offsetLong > MAX_LIST_OFFSET) {
            throw new IllegalArgumentException(
                    "深分页超限：offset(" + offsetLong + ") 超过上限 " + MAX_LIST_OFFSET + "，请缩小筛选条件或改用游标分页");
        }
        long merchantId = MerchantContextHolder.getMerchantId();
        return omsOrderMapper.selectOrdersByMerchant(merchantId, null, false, size, (int) offsetLong);
    }

    private void validateDateRange(LocalDate startDate, LocalDate endDate) {
        if (startDate != null && endDate != null && startDate.isAfter(endDate)) {
            throw new IllegalArgumentException(
                    "开始日期不能晚于结束日期：startDate=" + startDate + ", endDate=" + endDate);
        }
    }

    private OrderStatusEnum validateStatus(Integer status) {
        if (status == null) {
            return null;
        }
        OrderStatusEnum statusEnum = OrderStatusEnum.fromCode(status);
        if (statusEnum == null) {
            throw new IllegalArgumentException(
                    "非法的订单状态码：" + status + "（仅支持 0=待付款, 1=待发货, 2=已发货, 3=已完成, 4=已关闭, 5=无效订单）");
        }
        return statusEnum;
    }

    private String buildMetricRule(long merchantId, boolean excludeDeleted) {
        return "服务端授权租户 merchant_id=" + merchantId
                + "；按 create_time（下单时间）左闭右开统计 pay_amount（不含独立退款冲减）；"
                + (excludeDeleted ? "仅统计未删除订单（delete_status = 0）" : "包含已删除订单（不过滤 delete_status）");
    }

    private String buildSqlPreview(long merchantId, LocalDateTime start, LocalDateTime endExclusive,
                                   Integer status, boolean excludeDeleted) {
        StringBuilder sb = new StringBuilder(
                "SELECT COUNT(*) AS order_count, COALESCE(SUM(pay_amount), 0) AS total_pay_amount FROM oms_order WHERE merchant_id = ");
        sb.append(merchantId);
        if (excludeDeleted) {
            sb.append(" AND delete_status = 0");
        }
        if (status != null) {
            sb.append(" AND status = ").append(status);
        }
        if (start != null) {
            sb.append(" AND create_time >= '").append(start).append("'");
        }
        if (endExclusive != null) {
            sb.append(" AND create_time < '").append(endExclusive).append("'");
        }
        return sb.toString();
    }
}
