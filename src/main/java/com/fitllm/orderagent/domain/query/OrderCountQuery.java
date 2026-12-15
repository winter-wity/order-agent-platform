package com.fitllm.orderagent.domain.query;

import java.time.LocalDate;

/**
 * 订单统计查询条件（入参 DTO）。
 *
 * 注意：每个字段都是可选的（可以为 null）：
 * - startDate / endDate 为 null 时，表示不限制开始或结束日期；
 * - status 为 null 时，表示统计全部订单状态；
 * - excludeDeleted 为 null 时，Service 层会默认按 true 处理（即默认排除已删除订单）。
 */
public class OrderCountQuery {

    /** 开始日期（包含当天 00:00:00），例如 2026-11-01 */
    private LocalDate startDate;

    /** 结束日期（包含当天 23:59:59），例如 2026-11-30 */
    private LocalDate endDate;

    /** 订单状态码：0~5，null 表示全部状态 */
    private Integer status;

    /** 是否排除已删除订单（delete_status = 0），默认 true */
    private Boolean excludeDeleted;

    public OrderCountQuery() {
    }

    public OrderCountQuery(LocalDate startDate, LocalDate endDate, Integer status, Boolean excludeDeleted) {
        this.startDate = startDate;
        this.endDate = endDate;
        this.status = status;
        this.excludeDeleted = excludeDeleted;
    }

    public LocalDate getStartDate() {
        return startDate;
    }

    public void setStartDate(LocalDate startDate) {
        this.startDate = startDate;
    }

    public LocalDate getEndDate() {
        return endDate;
    }

    public void setEndDate(LocalDate endDate) {
        this.endDate = endDate;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public Boolean getExcludeDeleted() {
        return excludeDeleted;
    }

    public void setExcludeDeleted(Boolean excludeDeleted) {
        this.excludeDeleted = excludeDeleted;
    }
}
