package com.fitllm.orderagent.domain.vo;

import java.math.BigDecimal;

/**
 * 每日订单趋势数据项（供 ChatBI 折线图/柱状图渲染）。
 */
public class DailyOrderTrendItem {

    private String statDate;
    private long orderCount;
    private BigDecimal totalPayAmount;

    public String getStatDate() { return statDate; }
    public void setStatDate(String statDate) { this.statDate = statDate; }

    public long getOrderCount() { return orderCount; }
    public void setOrderCount(long orderCount) { this.orderCount = orderCount; }

    public BigDecimal getTotalPayAmount() { return totalPayAmount; }
    public void setTotalPayAmount(BigDecimal totalPayAmount) { this.totalPayAmount = totalPayAmount; }
}
