package com.fitllm.orderagent.domain.vo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 按品类统计销售额完整响应（含透明口径、生效时间与可复算 SQL 预览）。
 */
public class CategorySalesResult {

    private long merchantId;
    private LocalDate startDate;
    private LocalDate endDate;
    private boolean excludeDeleted;
    private boolean cacheHit;
    private long totalQuantity;
    private BigDecimal totalSalesAmount;
    private String metricRule;
    private String executedSqlPreview;
    private List<CategorySalesItem> items;

    public long getMerchantId() { return merchantId; }
    public void setMerchantId(long merchantId) { this.merchantId = merchantId; }

    public LocalDate getStartDate() { return startDate; }
    public void setStartDate(LocalDate startDate) { this.startDate = startDate; }

    public LocalDate getEndDate() { return endDate; }
    public void setEndDate(LocalDate endDate) { this.endDate = endDate; }

    public boolean isExcludeDeleted() { return excludeDeleted; }
    public void setExcludeDeleted(boolean excludeDeleted) { this.excludeDeleted = excludeDeleted; }

    public boolean isCacheHit() { return cacheHit; }
    public void setCacheHit(boolean cacheHit) { this.cacheHit = cacheHit; }

    public long getTotalQuantity() { return totalQuantity; }
    public void setTotalQuantity(long totalQuantity) { this.totalQuantity = totalQuantity; }

    public BigDecimal getTotalSalesAmount() { return totalSalesAmount; }
    public void setTotalSalesAmount(BigDecimal totalSalesAmount) { this.totalSalesAmount = totalSalesAmount; }

    public String getMetricRule() { return metricRule; }
    public void setMetricRule(String metricRule) { this.metricRule = metricRule; }

    public String getExecutedSqlPreview() { return executedSqlPreview; }
    public void setExecutedSqlPreview(String executedSqlPreview) { this.executedSqlPreview = executedSqlPreview; }

    public List<CategorySalesItem> getItems() { return items; }
    public void setItems(List<CategorySalesItem> items) { this.items = items; }
}
