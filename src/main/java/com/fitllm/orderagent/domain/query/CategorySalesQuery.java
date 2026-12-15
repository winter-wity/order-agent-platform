package com.fitllm.orderagent.domain.query;

import java.time.LocalDate;

/**
 * 按品类统计销售额查询参数对象（DTO）。
 *
 * 参数语义：
 * - startDate / endDate：按 oms_order.create_time（下单时间）左闭右开过滤 [start 00:00:00, end+1天 00:00:00)
 * - excludeDeleted：是否排除逻辑删除订单（delete_status = 0），默认 true
 */
public class CategorySalesQuery {

    private LocalDate startDate;
    private LocalDate endDate;
    private Boolean excludeDeleted;

    public CategorySalesQuery() {
    }

    public CategorySalesQuery(LocalDate startDate, LocalDate endDate, Boolean excludeDeleted) {
        this.startDate = startDate;
        this.endDate = endDate;
        this.excludeDeleted = excludeDeleted;
    }

    public LocalDate getStartDate() { return startDate; }
    public void setStartDate(LocalDate startDate) { this.startDate = startDate; }

    public LocalDate getEndDate() { return endDate; }
    public void setEndDate(LocalDate endDate) { this.endDate = endDate; }

    public Boolean getExcludeDeleted() { return excludeDeleted; }
    public void setExcludeDeleted(Boolean excludeDeleted) { this.excludeDeleted = excludeDeleted; }
}
