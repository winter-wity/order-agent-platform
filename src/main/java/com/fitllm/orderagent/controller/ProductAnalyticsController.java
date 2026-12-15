package com.fitllm.orderagent.controller;

import com.fitllm.orderagent.common.ApiResponse;
import com.fitllm.orderagent.domain.query.DateWindow;
import com.fitllm.orderagent.domain.vo.ProductQuantityChange;
import com.fitllm.orderagent.domain.vo.ProductStatusCount;
import com.fitllm.orderagent.service.ProductAnalyticsService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/analytics/products")
public class ProductAnalyticsController {

    private final ProductAnalyticsService service;

    public ProductAnalyticsController(ProductAnalyticsService service) {
        this.service = service;
    }

    @GetMapping("/declines")
    public ApiResponse<List<ProductQuantityChange>> findLargestDeclines(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate previousFrom,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate previousToExclusive,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate currentFrom,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate currentToExclusive,
            @RequestParam(defaultValue = "3") int limit) {
        return ApiResponse.success(service.findLargestDeclines(new DateWindow(previousFrom, previousToExclusive),
                new DateWindow(currentFrom, currentToExclusive), limit));
    }

    @GetMapping("/order-statuses")
    public ApiResponse<List<ProductStatusCount>> getStatusDistribution(
            @RequestParam List<Long> productIds,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate toExclusive) {
        return ApiResponse.success(service.getStatusDistribution(productIds, new DateWindow(from, toExclusive)));
    }
}
