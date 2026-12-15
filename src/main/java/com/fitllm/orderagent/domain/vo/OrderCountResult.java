package com.fitllm.orderagent.domain.vo;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 订单统计结果（订单量 + 实付 GMV + 客单价 + 口径与租户透明说明）。
 */
public class OrderCountResult {

    private long merchantId;
    private long orderCount;
    private BigDecimal totalPayAmount;
    private BigDecimal avgOrderAmount;
    private LocalDate startDate;
    private LocalDate endDate;
    private Integer status;
    private String statusDesc;
    private boolean excludeDeleted;
    private boolean cacheHit;
    private String metricRule;
    private String executedSqlPreview;

    public long getMerchantId() { return merchantId; }
    public void setMerchantId(long merchantId) { this.merchantId = merchantId; }

    public long getOrderCount() { return orderCount; }
    public void setOrderCount(long orderCount) { this.orderCount = orderCount; }

    public BigDecimal getTotalPayAmount() { return totalPayAmount; }
    public void setTotalPayAmount(BigDecimal totalPayAmount) { this.totalPayAmount = totalPayAmount; }

    public BigDecimal getAvgOrderAmount() { return avgOrderAmount; }
    public void setAvgOrderAmount(BigDecimal avgOrderAmount) { this.avgOrderAmount = avgOrderAmount; }

    public LocalDate getStartDate() { return startDate; }
    public void setStartDate(LocalDate startDate) { this.startDate = startDate; }

    public LocalDate getEndDate() { return endDate; }
    public void setEndDate(LocalDate endDate) { this.endDate = endDate; }

    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }

    public String getStatusDesc() { return statusDesc; }
    public void setStatusDesc(String statusDesc) { this.statusDesc = statusDesc; }

    public boolean isExcludeDeleted() { return excludeDeleted; }
    public void setExcludeDeleted(boolean excludeDeleted) { this.excludeDeleted = excludeDeleted; }

    public boolean isCacheHit() { return cacheHit; }
    public void setCacheHit(boolean cacheHit) { this.cacheHit = cacheHit; }

    public String getMetricRule() { return metricRule; }
    public void setMetricRule(String metricRule) { this.metricRule = metricRule; }

    public String getExecutedSqlPreview() { return executedSqlPreview; }
    public void setExecutedSqlPreview(String executedSqlPreview) { this.executedSqlPreview = executedSqlPreview; }
}
