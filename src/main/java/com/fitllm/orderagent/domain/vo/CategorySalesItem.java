package com.fitllm.orderagent.domain.vo;

import java.math.BigDecimal;

/**
 * 单个商品品类的销量与销售额聚合项（VO）。
 */
public class CategorySalesItem {

    private String categoryName;
    private long orderCount;
    private long totalQuantity;
    private BigDecimal totalSalesAmount;

    public String getCategoryName() { return categoryName; }
    public void setCategoryName(String categoryName) { this.categoryName = categoryName; }

    public long getOrderCount() { return orderCount; }
    public void setOrderCount(long orderCount) { this.orderCount = orderCount; }

    public long getTotalQuantity() { return totalQuantity; }
    public void setTotalQuantity(long totalQuantity) { this.totalQuantity = totalQuantity; }

    public BigDecimal getTotalSalesAmount() { return totalSalesAmount; }
    public void setTotalSalesAmount(BigDecimal totalSalesAmount) { this.totalSalesAmount = totalSalesAmount; }
}
