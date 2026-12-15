package com.fitllm.orderagent.domain.vo;

import java.math.BigDecimal;

/** MyBatis 聚合查询中间映射对象 */
public class OrderSummaryRow {
    private long orderCount;
    private BigDecimal totalPayAmount;

    public long getOrderCount() { return orderCount; }
    public void setOrderCount(long orderCount) { this.orderCount = orderCount; }

    public BigDecimal getTotalPayAmount() { return totalPayAmount; }
    public void setTotalPayAmount(BigDecimal totalPayAmount) { this.totalPayAmount = totalPayAmount; }
}
