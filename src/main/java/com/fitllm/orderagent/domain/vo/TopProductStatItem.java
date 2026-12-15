package com.fitllm.orderagent.domain.vo;

import java.math.BigDecimal;

/**
 * 热销商品排行项（跨 oms_order + oms_order_item 聚合结果）。
 */
public class TopProductStatItem {

    private Long productId;
    private String productName;
    private String productCategory;
    private long totalQuantity;
    private BigDecimal totalSalesAmount;

    public Long getProductId() { return productId; }
    public void setProductId(Long productId) { this.productId = productId; }

    public String getProductName() { return productName; }
    public void setProductName(String productName) { this.productName = productName; }

    public String getProductCategory() { return productCategory; }
    public void setProductCategory(String productCategory) { this.productCategory = productCategory; }

    public long getTotalQuantity() { return totalQuantity; }
    public void setTotalQuantity(long totalQuantity) { this.totalQuantity = totalQuantity; }

    public BigDecimal getTotalSalesAmount() { return totalSalesAmount; }
    public void setTotalSalesAmount(BigDecimal totalSalesAmount) { this.totalSalesAmount = totalSalesAmount; }
}
