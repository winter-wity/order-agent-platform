package com.fitllm.orderagent.agent;

import com.fitllm.orderagent.domain.query.CategorySalesQuery;
import com.fitllm.orderagent.domain.query.OrderCountQuery;
import com.fitllm.orderagent.domain.vo.CategorySalesResult;
import com.fitllm.orderagent.domain.vo.DailyOrderTrendItem;
import com.fitllm.orderagent.domain.vo.OrderCountResult;
import com.fitllm.orderagent.domain.vo.TopProductStatItem;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.security.SqlSecurityException;
import com.fitllm.orderagent.service.OrderStatsService;
import com.fitllm.orderagent.service.SafeSqlQueryService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;

/**
 * LangChain4j Agent 工具箱（@Tool，V5 真实工具事件采集 + 可复算 SQL 预览版）。
 */
@Component
public class OrderAnalyticsTools {

    private final OrderStatsService orderStatsService;
    private final SafeSqlQueryService safeSqlQueryService;
    private final AgentBudgetGuard budgetGuard;

    public OrderAnalyticsTools(OrderStatsService orderStatsService,
                               SafeSqlQueryService safeSqlQueryService,
                               AgentBudgetGuard budgetGuard) {
        this.orderStatsService = orderStatsService;
        this.safeSqlQueryService = safeSqlQueryService;
        this.budgetGuard = budgetGuard;
    }

    @Tool("按日期范围和订单状态统计当前商户的订单数量、pay_amount汇总及均单金额。日期格式 yyyy-MM-dd，状态：0待付款 1待发货 2已发货 3已完成 4已关闭 5无效；不按状态筛选时请省略 status 字段。")
    public OrderCountResult countAndSumOrders(
            @P(value = "开始日期，格式 yyyy-MM-dd（不限则省略）", required = false) String startDate,
            @P(value = "结束日期，格式 yyyy-MM-dd（不限则省略）", required = false) String endDate,
            @P(value = "订单状态码 0~5（查询全部状态时请省略，勿传 null）", required = false) Integer status,
            @P(value = "是否排除已删除订单，默认 true", required = false) Boolean excludeDeleted) {
        budgetGuard.consumeToolCallBudget("countAndSumOrders");
        long startNs = System.nanoTime();
        String args = String.format("{\"startDate\":%s,\"endDate\":%s,\"status\":%s,\"excludeDeleted\":%s}",
                jsonStr(startDate), jsonStr(endDate), status, excludeDeleted);
        try {
            OrderCountQuery query = new OrderCountQuery(
                    parseOptionalDate(startDate),
                    parseOptionalDate(endDate),
                    status,
                    excludeDeleted
            );
            OrderCountResult result = orderStatsService.countOrders(query);
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "countAndSumOrders", args, "OmsOrderMapper.summarizeOrders",
                    result.getExecutedSqlPreview(), true, result.isCacheHit(),
                    1, true, elapsedMs(startNs), null, result));
            return result;
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException ex) {
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "countAndSumOrders", args, "OmsOrderMapper.summarizeOrders",
                    null, true, false, 1, false, elapsedMs(startNs), ex.getMessage()));
            throw ex;
        }
    }

    @Tool("按天统计当前商户的订单量与实付金额变化趋势，适合回答“每天订单趋势/走势/折线图”类问题。不按状态筛选时请省略 status 字段。")
    public List<DailyOrderTrendItem> dailyOrderTrend(
            @P(value = "开始日期，格式 yyyy-MM-dd（不限则省略）", required = false) String startDate,
            @P(value = "结束日期，格式 yyyy-MM-dd（不限则省略）", required = false) String endDate,
            @P(value = "订单状态码 0~5（查询全部状态时请省略，勿传 null）", required = false) Integer status,
            @P(value = "是否排除已删除订单，默认 true", required = false) Boolean excludeDeleted) {
        budgetGuard.consumeToolCallBudget("dailyOrderTrend");
        long startNs = System.nanoTime();
        LocalDate start = parseOptionalDate(startDate);
        LocalDate end = parseOptionalDate(endDate);
        boolean effExclude = (excludeDeleted == null) || excludeDeleted;
        String args = String.format("{\"startDate\":%s,\"endDate\":%s,\"status\":%s,\"excludeDeleted\":%s}",
                jsonStr(startDate), jsonStr(endDate), status, effExclude);
        try {
            List<DailyOrderTrendItem> items = orderStatsService.getDailyTrend(start, end, status, effExclude);
            String preview = buildTrendSqlPreview(MerchantContextHolder.getMerchantId(), start, end, status, effExclude);
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "dailyOrderTrend", args, "OmsOrderMapper.selectDailyTrend",
                    preview, true, false, 1, true, elapsedMs(startNs), null, items));
            return items;
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException ex) {
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "dailyOrderTrend", args, "OmsOrderMapper.selectDailyTrend",
                    null, true, false, 1, false, elapsedMs(startNs), ex.getMessage()));
            throw ex;
        }
    }

    @Tool("统计当前商户热销商品 TOP N，按下单价乘件数的估算销售额、销量排序。商品名和品类取区间内最后一笔有效订单的快照。")
    public List<TopProductStatItem> topProducts(
            @P(value = "开始日期，格式 yyyy-MM-dd（不限则省略）", required = false) String startDate,
            @P(value = "结束日期，格式 yyyy-MM-dd（不限则省略）", required = false) String endDate,
            @P(value = "返回前几名，默认 5，最大 20", required = false) Integer limit) {
        budgetGuard.consumeToolCallBudget("topProducts");
        long startNs = System.nanoTime();
        LocalDate start = parseOptionalDate(startDate);
        LocalDate end = parseOptionalDate(endDate);
        int safeLimit = (limit == null) ? 5 : limit;
        String args = String.format("{\"startDate\":%s,\"endDate\":%s,\"limit\":%d}",
                jsonStr(startDate), jsonStr(endDate), safeLimit);
        try {
            List<TopProductStatItem> items = orderStatsService.getTopProducts(start, end, safeLimit);
            String preview = buildTopProductsSqlPreview(MerchantContextHolder.getMerchantId(), start, end, safeLimit);
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "topProducts", args, "OmsOrderMapper.selectTopProducts",
                    preview, true, false, 1, true, elapsedMs(startNs), null, items));
            return items;
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException ex) {
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "topProducts", args, "OmsOrderMapper.selectTopProducts",
                    null, true, false, 1, false, elapsedMs(startNs), ex.getMessage()));
            throw ex;
        }
    }

    @Tool("按日期和下单时品类统计当前商户的订单数、销量与估算销售额（下单单价乘件数，未扣优惠和退款）。排除已关闭、无效订单，默认排除已删除订单。")
    public CategorySalesResult categorySales(
            @P(value = "开始日期，格式 yyyy-MM-dd（不限则省略）", required = false) String startDate,
            @P(value = "结束日期，格式 yyyy-MM-dd（不限则省略）", required = false) String endDate,
            @P(value = "是否排除已删除订单，默认 true", required = false) Boolean excludeDeleted) {
        budgetGuard.consumeToolCallBudget("categorySales");
        long startNs = System.nanoTime();
        boolean effExclude = (excludeDeleted == null) || excludeDeleted;
        String args = String.format("{\"startDate\":%s,\"endDate\":%s,\"excludeDeleted\":%s}",
                jsonStr(startDate), jsonStr(endDate), effExclude);
        try {
            CategorySalesResult result = orderStatsService.getCategorySales(new CategorySalesQuery(
                    parseOptionalDate(startDate),
                    parseOptionalDate(endDate),
                    effExclude
            ));
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "categorySales", args, "OmsOrderMapper.selectCategorySales",
                    result.getExecutedSqlPreview(), true, result.isCacheHit(),
                    1, true, elapsedMs(startNs), null, result));
            return result;
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException ex) {
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "categorySales", args, "OmsOrderMapper.selectCategorySales",
                    null, true, false, 1, false, elapsedMs(startNs), ex.getClass().getSimpleName()));
            throw ex;
        }
    }

    @Tool("兜底工具：当上述预置统计工具无法覆盖用户的长尾运营分析问题时，生成只读 SELECT SQL 经 JSqlParser 安全校验与只读账号执行。"
            + "仅允许访问以下 3 张白名单表（系统会自动按当前商户注入 merchant_id 隔离，无需手写 merchant_id）："
            + "1) oms_order(id, order_sn, member_username, total_amount, pay_amount, status, delete_status, create_time); "
            + "2) oms_order_item(id, order_id, product_id, product_name, product_category, product_price, product_quantity); "
            + "3) pms_product(id, name, category_name, price, stock)。严禁查询 ai_tool_call_log 等未授权表。")
    public SafeSqlQueryService.SafeSqlExecutionResult executeSafeSql(
            @P("标准 MySQL 兼容的 SELECT 查询语句") String candidateSql) {
        budgetGuard.consumeToolCallBudget("executeSafeSql");
        long startNs = System.nanoTime();
        String args = "{\"candidateSql\":" + jsonStr(candidateSql) + "}";
        try {
            SafeSqlQueryService.SafeSqlExecutionResult res = safeSqlQueryService.executeSafeSql(candidateSql);
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "executeSafeSql", args, "SafeSqlQueryService(nl2sql_reader)",
                    res.rewrittenSql(), false, false, res.attemptCount(), true, elapsedMs(startNs), null, res));
            return res;
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException ex) {
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "executeSafeSql", args, "SafeSqlQueryService(nl2sql_reader)",
                    null, false, false, 1, false, elapsedMs(startNs), ex.getMessage(), null,
                    ex instanceof SqlSecurityException blocked ? blocked.getViolationCode() : null));
            throw ex;
        }
    }

    public static String buildTrendSqlPreview(long merchantId, LocalDate start, LocalDate end,
                                              Integer status, boolean excludeDeleted) {
        LocalDateTime startDt = (start != null) ? start.atStartOfDay() : null;
        LocalDateTime endExcl = (end != null) ? end.plusDays(1).atStartOfDay() : null;
        StringBuilder sb = new StringBuilder(
                "SELECT CAST(create_time AS DATE) AS stat_date, COUNT(*) AS order_count, COALESCE(SUM(pay_amount), 0) AS total_pay_amount "
                        + "FROM oms_order WHERE merchant_id = ").append(merchantId);
        if (excludeDeleted) {
            sb.append(" AND delete_status = 0");
        }
        if (status != null) {
            sb.append(" AND status = ").append(status);
        }
        if (startDt != null) {
            sb.append(" AND create_time >= '").append(startDt).append("'");
        }
        if (endExcl != null) {
            sb.append(" AND create_time < '").append(endExcl).append("'");
        }
        sb.append(" GROUP BY CAST(create_time AS DATE) ORDER BY stat_date ASC");
        return sb.toString();
    }

    // 仅供受控分析流程调用，整月明细不暴露给模型。
    List<TopProductStatItem> monthlyProductSales(YearMonth month, boolean excludeDeleted) {
        budgetGuard.consumeToolCallBudget("monthlyProductSales");
        long startNs = System.nanoTime();
        int limit = OrderStatsService.MAX_ANALYSIS_PRODUCTS + 1;
        String args = String.format("{\"month\":\"%s\",\"excludeDeleted\":%s,\"limit\":%d}",
                month, excludeDeleted, limit);
        String preview = productSqlPreview(MerchantContextHolder.getMerchantId(), month.atDay(1),
                month.atEndOfMonth(), limit, excludeDeleted);
        try {
            var rows = orderStatsService.getMonthlyProductSales(month, excludeDeleted);
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "monthlyProductSales", args, "OmsOrderMapper.selectTopProducts",
                    preview, true, false, 1, true, elapsedMs(startNs), null, rows));
            return rows;
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException ex) {
            ToolInvocationRecorder.record(new ToolInvocationRecorder.ToolInvocationRecord(
                    "monthlyProductSales", args, "OmsOrderMapper.selectTopProducts",
                    preview, true, false, 1, false, elapsedMs(startNs), ex.getClass().getSimpleName()));
            throw ex;
        }
    }

    public static String buildTopProductsSqlPreview(long merchantId, LocalDate start, LocalDate end, int limit) {
        return productSqlPreview(merchantId, start, end, limit, true);
    }

    private static String productSqlPreview(long merchantId, LocalDate start, LocalDate end, int limit,
                                            boolean excludeDeleted) {
        LocalDateTime startDt = (start != null) ? start.atStartOfDay() : null;
        LocalDateTime endExcl = (end != null) ? end.plusDays(1).atStartOfDay() : null;
        StringBuilder sb = new StringBuilder(
                "SELECT product_id, product_name, product_category, total_quantity, total_sales_amount FROM ("
                        + "SELECT i.product_id, i.product_name, i.product_category, "
                        + "SUM(i.product_quantity) OVER (PARTITION BY i.product_id) AS total_quantity, "
                        + "SUM(i.product_price * i.product_quantity) OVER (PARTITION BY i.product_id) AS total_sales_amount, "
                        + "ROW_NUMBER() OVER (PARTITION BY i.product_id ORDER BY o.create_time DESC, i.id DESC) AS rn "
                        + "FROM oms_order o INNER JOIN oms_order_item i ON o.id = i.order_id AND o.merchant_id = i.merchant_id "
                        + "WHERE o.merchant_id = ").append(merchantId)
                .append(excludeDeleted ? " AND o.delete_status = 0" : "")
                .append(" AND o.status NOT IN (4, 5)");
        if (startDt != null) {
            sb.append(" AND o.create_time >= '").append(startDt).append("'");
        }
        if (endExcl != null) {
            sb.append(" AND o.create_time < '").append(endExcl).append("'");
        }
        sb.append(") ranked WHERE rn = 1 ORDER BY total_sales_amount DESC, total_quantity DESC, product_id ASC LIMIT ").append(limit);
        return sb.toString();
    }

    private LocalDate parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank() || "null".equalsIgnoreCase(raw.trim())) {
            return null;
        }
        return LocalDate.parse(raw.trim());
    }

    private long elapsedMs(long startNs) {
        return Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private String jsonStr(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
