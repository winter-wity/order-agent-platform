package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fitllm.orderagent.domain.query.DateWindow;
import com.fitllm.orderagent.domain.vo.ProductQuantityChange;
import com.fitllm.orderagent.service.ProductAnalyticsService;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 每个问数请求创建一份，记录本轮排名结果，供下一次工具查询使用。 */
final class ProductAnalysisTools {

    private static final String FIND_DECLINES = "find_product_declines";
    private static final String GET_STATUSES = "get_ranked_product_order_statuses";
    private static final Map<String, String> DATE = Map.of("type", "string", "description", "yyyy-MM-dd，截止日不包含");

    static final List<Map<String, Object>> DEFINITIONS = List.of(
            tool(FIND_DECLINES, "对比两个日期段的下单件数，返回下降最多的商品及其 ID。只统计未删除订单。",
                    Map.of("previousFrom", DATE, "previousToExclusive", DATE, "currentFrom", DATE,
                            "currentToExclusive", DATE, "limit", Map.of("type", "integer", "minimum", 1,
                                    "maximum", ProductAnalyticsService.MAX_PRODUCTS)),
                    List.of("previousFrom", "previousToExclusive", "currentFrom", "currentToExclusive", "limit")),
            tool(GET_STATUSES, "用上一步返回的商品 ID，在本期内按订单状态统计订单条数。",
                    Map.of("productIds", Map.of("type", "array", "items", Map.of("type", "integer"))),
                    List.of("productIds")));

    private final ProductAnalyticsService analyticsService;
    private DateWindow currentWindow;
    private List<Long> rankedProductIds = List.of();

    ProductAnalysisTools(ProductAnalyticsService analyticsService) {
        this.analyticsService = analyticsService;
    }

    Object execute(String name, JsonNode args) {
        if (!args.isObject()) {
            throw new IllegalArgumentException("工具参数必须是 JSON 对象");
        }
        return switch (name) {
            case FIND_DECLINES -> findDeclines(args);
            case GET_STATUSES -> getStatuses(args);
            default -> throw new IllegalArgumentException("当前只支持商品下降排行和对应的订单状态分布");
        };
    }

    private List<ProductQuantityChange> findDeclines(JsonNode args) {
        DateWindow previous = new DateWindow(date(args, "previousFrom"), date(args, "previousToExclusive"));
        DateWindow current = new DateWindow(date(args, "currentFrom"), date(args, "currentToExclusive"));
        JsonNode limit = args.path("limit");
        if (!limit.isIntegralNumber() || !limit.canConvertToInt()) {
            throw new IllegalArgumentException("limit 必须是整数");
        }
        List<ProductQuantityChange> result = analyticsService.findLargestDeclines(previous, current, limit.intValue());
        currentWindow = current;
        rankedProductIds = result.stream().map(ProductQuantityChange::productId).toList();
        return result;
    }

    private Object getStatuses(JsonNode args) {
        JsonNode ids = args.path("productIds");
        if (currentWindow == null || rankedProductIds.isEmpty() || !ids.isArray()
                || ids.isEmpty() || ids.size() > ProductAnalyticsService.MAX_PRODUCTS) {
            throw new IllegalArgumentException("请先查询排行，再传入本轮排行返回的商品 ID");
        }
        List<Long> productIds = new ArrayList<>();
        for (JsonNode id : ids) {
            if (!id.isIntegralNumber() || !id.canConvertToLong() || !rankedProductIds.contains(id.longValue())) {
                throw new IllegalArgumentException("商品 ID 必须来自本轮排行结果");
            }
            productIds.add(id.longValue());
        }
        return analyticsService.getStatusDistribution(productIds, currentWindow);
    }

    private static LocalDate date(JsonNode args, String name) {
        try {
            return LocalDate.parse(args.path(name).asText());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(name + " 必须是 yyyy-MM-dd 格式的日期");
        }
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> properties,
                                            List<String> required) {
        return Map.of("type", "function", "function", Map.of("name", name, "description", description,
                "parameters", Map.of("type", "object", "properties", properties, "required", required,
                        "additionalProperties", false)));
    }
}
