package com.fitllm.orderagent.controller;

import com.fitllm.orderagent.common.ApiResponse;
import com.fitllm.orderagent.domain.entity.OmsOrder;
import com.fitllm.orderagent.domain.query.CategorySalesQuery;
import com.fitllm.orderagent.domain.query.OrderCountQuery;
import com.fitllm.orderagent.domain.vo.CategorySalesResult;
import com.fitllm.orderagent.domain.vo.DailyOrderTrendItem;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.domain.vo.TopProductStatItem;
import com.fitllm.orderagent.service.OrderStatsService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 订单多维运营统计 REST 接口。
 */
@RestController
@RequestMapping("/api/orders")
public class OrderStatsController {

    private final OrderStatsService orderStatsService;

    public OrderStatsController(OrderStatsService orderStatsService) {
        this.orderStatsService = orderStatsService;
    }

    @GetMapping("/stats/count")
    public ApiResponse<OrderCountResult> countOrders(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false, defaultValue = "true") Boolean excludeDeleted) {
        OrderCountQuery query = new OrderCountQuery(startDate, endDate, status, excludeDeleted);
        return ApiResponse.success(orderStatsService.countOrders(query));
    }

    @GetMapping("/stats/trend")
    public ApiResponse<List<DailyOrderTrendItem>> dailyTrend(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false, defaultValue = "true") Boolean excludeDeleted) {
        return ApiResponse.success(orderStatsService.getDailyTrend(startDate, endDate, status, excludeDeleted));
    }

    @GetMapping("/stats/top-products")
    public ApiResponse<List<TopProductStatItem>> topProducts(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false, defaultValue = "5") Integer limit) {
        return ApiResponse.success(orderStatsService.getTopProducts(startDate, endDate, limit));
    }

    @GetMapping("/stats/category-sales")
    public ApiResponse<CategorySalesResult> categorySales(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(required = false, defaultValue = "true") Boolean excludeDeleted) {
        return ApiResponse.success(orderStatsService.getCategorySales(
                new CategorySalesQuery(startDate, endDate, excludeDeleted)));
    }

    @GetMapping("/list")
    public ApiResponse<List<OmsOrder>> listOrders(
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "20") int size) {
        return ApiResponse.success(orderStatsService.listOrders(page, size));
    }
}
