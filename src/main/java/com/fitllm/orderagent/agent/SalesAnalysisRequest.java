package com.fitllm.orderagent.agent;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.regex.Pattern;

/** 仅解析两个完整自然月的估算销售额。无法确定月份或口径时请用户澄清。 */
record SalesAnalysisRequest(MetricQuery earlier, MetricQuery later) {
    static final String GUIDE = "请给出两个月的估算销售额问题，例如“2026年11月销售额为什么比10月下降了？”或“2026年11月销售额环比分析”。";
    private static final Pattern MONTH = Pattern.compile("(?<!\\d)(?:(\\d{4})年)?(\\d{1,2})月份?");
    private static final Pattern REQUEST = Pattern.compile("为什么|为啥|原因|归因|贡献|拖累|拉动|分析|导致|造成|哪些商品|哪个商品|拆解");
    private static final Pattern WORDS = Pattern.compile(
            "为什么|为啥|原因|归因|贡献率?|拖累|拉动|导致|造成|哪些|哪个|最大|主要|帮我|一下|请|做个|分析|拆解|看看|"
            + "商品|产品|估算|销售额|变化|变动|减少|增加|下降|下滑|增长|上涨|降低|环比|相比|对比|比较|"
            + "跟|和|与|相差|比|较|的|了|是|有|怎么|会|多少|这两个月|这两个|这|从|到|看|按|出|报告");

    static boolean comparison(String text) {
        return text.contains("销售额") && text.contains("月")
                && text.matches(".*(?:对比|比较|相差|环比|比.*多少|变化了多少).*")
                && !REQUEST.matcher(text).find();
    }

    static boolean matches(String text) {
        return comparison(text) || REQUEST.matcher(text).find() && (text.contains("销售额") || text.contains("原因")
                || text.contains("为什么") || text.contains("贡献") || text.contains("归因")
                || text.contains("拖累") || text.contains("拉动") || text.contains("为啥")
                || text.matches(".*(?:哪些商品|哪个商品|分析|拆解).*(?:下降|增长|变化).*"));
    }

    static SalesAnalysisRequest parse(String text, MetricQuery previous, MetricQuery last) {
        var matcher = MONTH.matcher(text);
        var months = new ArrayList<YearMonth>();
        int year = ChatBiAgentService.DEFAULT_YEAR;
        boolean firstYearMissing = false;
        while (matcher.find()) {
            if (months.size() >= 2) return null;
            if (matcher.group(1) != null) {
                if (firstYearMissing) return null;
                year = Integer.parseInt(matcher.group(1));
            } else if (months.isEmpty()) firstYearMissing = true;
            int month = Integer.parseInt(matcher.group(2));
            if (month < 1 || month > 12 || year < 1000 || year > 9998) return null;
            // 1 月与 12 月只写一个年份时，不能确定是同年相隔 11 个月还是跨年相邻。
            if (!months.isEmpty() && matcher.group(1) == null
                    && Math.abs(months.get(0).getMonthValue() - month) == 11) return null;
            months.add(YearMonth.of(year, month));
        }
        String rest = matcher.replaceAll("");
        boolean include = rest.contains("含已删除") || rest.contains("算上已删除");
        rest = rest.replaceFirst("(?:包含|含|算上|排除)已删除(?:的)?(?:订单)?", "");
        if (!WORDS.matcher(rest).replaceAll("").isEmpty()) return null;
        if (months.isEmpty()) {
            if (text.contains("已删除") || !validPair(previous, last)) return null;
            var from = previous.start().isBefore(last.start()) ? previous : last;
            var to = from == previous ? last : previous;
            if (!from.start().plusMonths(1).equals(to.start())
                    && (!text.contains("这两个月") || text.contains("环比"))) return null;
            return new SalesAnalysisRequest(from, to);
        }
        if (!text.contains("销售额")) return null;
        if (months.size() == 1 && text.contains("环比")) months.add(months.get(0).minusMonths(1));
        if (months.size() != 2 || months.get(0).equals(months.get(1))) return null;
        months.sort(null);
        if (text.contains("环比") && !months.get(0).plusMonths(1).equals(months.get(1))) return null;
        return new SalesAnalysisRequest(query(months.get(0), !include), query(months.get(1), !include));
    }

    static boolean validPair(MetricQuery a, MetricQuery b) {
        return a != null && b != null && a.tool().equals("categorySales") && b.tool().equals(a.tool())
                && a.wholeMonth() && b.wholeMonth() && !a.start().equals(b.start())
                && a.excludeDeleted() == b.excludeDeleted();
    }

    private static MetricQuery query(YearMonth month, boolean exclude) {
        return new MetricQuery("categorySales", month.atDay(1), month.atEndOfMonth(), null, exclude, null);
    }
}
