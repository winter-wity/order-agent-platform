package com.fitllm.orderagent.agent;

import com.fitllm.orderagent.domain.vo.CategorySalesResult;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.domain.vo.TopProductStatItem;
import com.fitllm.orderagent.service.OrderStatsService;
import org.springframework.dao.TransientDataAccessException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.*;
import java.util.function.Supplier;

/** 每个请求独立执行一次。两条聚合路径按月对账后，才允许报告商品净贡献。 */
final class SalesAttribution {
    private static final int DISPLAY_LIMIT = 20;
    private final OrderAnalyticsTools tools;
    private boolean retried;

    SalesAttribution(OrderAnalyticsTools tools) {
        this.tools = tools;
    }

    record Contribution(Long productId, String name, long baseQuantity, long currentQuantity,
                        BigDecimal baseAmount, BigDecimal currentAmount, BigDecimal delta, BigDecimal sharePct) {}
    record Report(ChatBiAgentService.SalesChange change, BigDecimal grossDecrease, BigDecimal grossIncrease,
                  int productCount, List<Contribution> products) {}

    static class Incomplete extends RuntimeException {
        final String code;
        Incomplete(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    void expand(ChatBiResponse response, MetricQuery earlier, MetricQuery later,
                CategorySalesResult base, CategorySalesResult current, SalesPlan plan) {
        var change = ChatBiAgentService.SalesChange.of(earlier, later, base, current);
        var before = products(change.from(), earlier.excludeDeleted(), base);
        var after = products(change.to(), later.excludeDeleted(), current);
        Report report = decompose(change, before, after);
        AnalysisTrace.step("校验","商品数量和金额已与两个月的汇总对账");
        if (plan.dropAbove()!=null) {
            var selected = report.products().stream().filter(p->p.productId()!=null && p.delta().signum()<0)
                    .limit(plan.top()).toList();
            report = new Report(change,report.grossDecrease(),report.grossIncrease(),report.productCount(),selected);
        }
        ChatBiAgentService.renderComparison(response, change, earlier.excludeDeleted(), base, current);
        render(response, report);
        if (plan.dropAbove()!=null) {
            response.setAnswer(response.getAnswer()+" 降幅超过 "+plan.dropAbove()+"%，只列出拖累最大的前 "+plan.top()+" 款，合计按全量商品计算。");
        }
    }

    CategorySalesResult summary(MetricQuery query) {
        return read(() -> tools.categorySales(query.start().toString(), query.end().toString(), query.excludeDeleted()));
    }

    // 总计只允许一次瞬时读失败重试，4 次常规调用 + 1 次重试共用工具预算。
    private <T> T read(Supplier<T> action) {
        try {
            return action.get();
        } catch (TransientDataAccessException e) {
            if (retried) throw e;
            retried = true;
            AnalysisTrace.step("重试","临时读取失败，重试一次");
            return action.get();
        }
    }

    private Map<Long, TopProductStatItem> products(YearMonth month, boolean excludeDeleted, CategorySalesResult summary) {
        var rows = read(() -> tools.monthlyProductSales(month, excludeDeleted));
        if (rows.size() > OrderStatsService.MAX_ANALYSIS_PRODUCTS) {
            throw new Incomplete("TOO_MANY_PRODUCTS", month + " 的商品数超过分析上限，无法核对所有商品。");
        }
        Map<Long, TopProductStatItem> byId = new HashMap<>();
        BigDecimal amount = BigDecimal.ZERO;
        long quantity = 0;
        for (var item : rows) {
            if (item.getProductId() == null || item.getTotalSalesAmount() == null
                    || byId.put(item.getProductId(), item) != null) {
                throw new Incomplete("INVALID_ROWS", month + " 的商品信息缺失或重复。");
            }
            amount = amount.add(item.getTotalSalesAmount());
            quantity += item.getTotalQuantity();
        }
        if (amount.compareTo(summary.getTotalSalesAmount()) != 0 || quantity != summary.getTotalQuantity()) {
            throw new Incomplete("TOTAL_MISMATCH", month + " 的商品金额或件数与品类汇总不一致，请稍后重查。");
        }
        return byId;
    }

    private Report decompose(ChatBiAgentService.SalesChange change, Map<Long, TopProductStatItem> before,
                             Map<Long, TopProductStatItem> after) {
        Set<Long> ids = new HashSet<>(before.keySet());
        ids.addAll(after.keySet());
        List<Contribution> items = new ArrayList<>();
        BigDecimal decrease = BigDecimal.ZERO, increase = BigDecimal.ZERO;
        for (Long id : ids) {
            var a = before.get(id);
            var b = after.get(id);
            BigDecimal base = a == null ? BigDecimal.ZERO : a.getTotalSalesAmount();
            BigDecimal current = b == null ? BigDecimal.ZERO : b.getTotalSalesAmount();
            BigDecimal delta = current.subtract(base);
            if (delta.signum() < 0) decrease = decrease.subtract(delta);
            else increase = increase.add(delta);
            items.add(row(id, (b == null ? a : b).getProductName(), a == null ? 0 : a.getTotalQuantity(),
                    b == null ? 0 : b.getTotalQuantity(), base, current, change.delta()));
        }
        if (increase.subtract(decrease).compareTo(change.delta()) != 0) {
            throw new Incomplete("DELTA_MISMATCH", "商品变动合计与总额差值不一致。");
        }
        // 按净变动方向排序，确保排在第一位的是推动该方向变化的商品。
        Comparator<Contribution> byDelta = Comparator.comparing(Contribution::delta);
        if (change.delta().signum() > 0) byDelta = byDelta.reversed();
        items.sort(byDelta.thenComparing(Contribution::productId));
        if (items.size() > DISPLAY_LIMIT) {
            var rest = items.subList(DISPLAY_LIMIT, items.size());
            var other = row(null, "其余 " + rest.size() + " 款合计",
                    rest.stream().mapToLong(Contribution::baseQuantity).sum(),
                    rest.stream().mapToLong(Contribution::currentQuantity).sum(),
                    rest.stream().map(Contribution::baseAmount).reduce(BigDecimal.ZERO, BigDecimal::add),
                    rest.stream().map(Contribution::currentAmount).reduce(BigDecimal.ZERO, BigDecimal::add), change.delta());
            rest.clear();
            items.add(other);
        }
        return new Report(change, decrease, increase, ids.size(), List.copyOf(items));
    }

    private Contribution row(Long id, String name, long before, long after,
                             BigDecimal base, BigDecimal current, BigDecimal net) {
        BigDecimal delta = current.subtract(base);
        BigDecimal pct = net.signum() == 0 ? null : delta.movePointRight(2).divide(net, 2, RoundingMode.HALF_UP);
        return new Contribution(id, Objects.requireNonNullElse(name, "商品 " + id), before, after, base, current, delta, pct);
    }

    private void render(ChatBiResponse response, Report report) {
        var change = report.change();
        String detail;
        if (report.productCount() == 0) {
            detail = "两个月均无符合条件的商品明细。";
        } else if (change.delta().signum() == 0) {
            detail = "净变化为零，不计算贡献率。";
        } else {
            var first = report.products().get(0);
            String direction = change.delta().signum() < 0 ? "下降" : "增长";
            detail = first.name() + "的估算销售额" + direction + " " + first.delta().abs()
                    + " 元，对净" + direction + "的贡献为 " + first.sharePct() + "%。";
        }
        response.setAnswer(response.getAnswer() + "各商品合计减少 " + report.grossDecrease()
                + " 元，合计增加 " + report.grossIncrease() + " 元。" + detail
                + "订单明细只能说明哪些商品带来变化，无法据此判断缺货、促销或需求变化。");
        response.setStructuredResult(report);
        response.setMetricName("商品销售额变化贡献");
        response.setMetricFormula("净贡献率 = 商品销售额差值 / 全部商品销售额净差值 × 100%，负值表示抵消");
        response.setSecurityAuditNote("两个月的商品金额、件数均与品类汇总一致，已核对净变化。按下单快照计算，未扣优惠和退款。");
        response.setKpiCards(List.of(
                Map.of("label", change.from().toString(), "value", change.baseAmount(), "sub", "基期估算销售额（元）"),
                Map.of("label", change.to().toString(), "value", change.currentAmount(), "sub", "本期估算销售额（元）"),
                Map.of("label", "净变化（元）", "value", change.delta(), "sub", "已核对 " + report.productCount() + " 款商品")));
        response.setColumns(List.of("商品", "基期件数", "本期件数", "基期金额", "本期金额", "变化（元）", "净贡献率"));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var p : report.products()) {
            rows.add(Map.of("商品", p.productId() == null ? p.name() : p.name() + " #" + p.productId(),
                    "基期件数", p.baseQuantity(), "本期件数", p.currentQuantity(),
                    "基期金额", p.baseAmount(), "本期金额", p.currentAmount(), "变化（元）", p.delta(),
                    "净贡献率", p.sharePct() == null ? "—" : p.sharePct() + "%"));
        }
        response.setTableRows(rows);
    }
}
