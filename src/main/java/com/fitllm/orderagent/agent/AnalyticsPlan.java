package com.fitllm.orderagent.agent;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 从已识别的业务条件编译只读查询。用户原文和模型输出均不得用作 SQL 标识符。 */
record AnalyticsPlan(Metric metric, LocalDate start, LocalDate end, Integer status,
                     boolean descending, int limit) {
    enum Metric { STOCK, MEMBER_SPEND, STATUS_COUNT }
    static final class Unsupported extends RuntimeException {
        Unsupported(String message) { super(message); }
    }
    private static final Pattern SIZE = Pattern.compile("(?i)(?:前|后|倒数|top)\\s*([0-9]+|[一二两三四五六七八九十]+)");
    private static final Pattern ASC = Pattern.compile("最低|最少|从低到高|从少到多|从小到大|升序|倒数|后\\s*\\d");
    private static final Pattern DESC = Pattern.compile("最高|最多|从高到低|从多到少|从大到小|降序");

    static Metric identify(String q) {
        if (q.contains("库存") || q.contains("商品列表")) return Metric.STOCK;
        if (q.contains("会员消费") || q.contains("消费最高") || q.contains("消费最低") || q.contains("按会员"))
            return Metric.MEMBER_SPEND;
        return q.contains("按状态分布") ? Metric.STATUS_COUNT : null;
    }

    static boolean ranked(String q) {
        return SIZE.matcher(q).find() || DESC.matcher(q).find() || q.matches(".*最[低少].*");
    }

    static AnalyticsPlan parse(String q, LocalDate[] range, Integer status) {
        Metric metric = identify(q);
        if (metric == null) throw new Unsupported("请指定可用的查询指标。");
        if (!ChatBiAgentService.excludeDeleted(q)) throw new Unsupported("该查询只允许未删除数据。");
        if (metric == Metric.STOCK && (range[0]!=null || status!=null || q.contains("已删除")))
            throw new Unsupported("商品库存为当前快照，无法按历史时间或订单状态查询。");
        if (q.matches(".*(?:大于|小于|高于|低于|不少于|至少|至多|超过|[<>≥≤]).*"))
            throw new Unsupported("暂不支持数值筛选，请改用排名。");
        boolean asc=ASC.matcher(q).find(), desc=DESC.matcher(q).find();
        if (asc && desc) throw new Unsupported("请只指定一个排序方向。");
        var size=SIZE.matcher(q);
        int n=100;
        if (size.find()) {
            String number=size.group(1);
            if (!number.matches("[1-9][0-9]?|100") || size.find())
                throw new Unsupported("请用 1 到 100 的数字指定一个排名数量。");
            n=Integer.parseInt(number);
        } else if (q.matches(".*最[高低多少].*")) n=1;
        if (metric==Metric.STATUS_COUNT && (asc || desc || SIZE.matcher(q).find()))
            throw new Unsupported("状态分布暂不支持排名。");
        boolean highFirst = desc || (!asc && (metric==Metric.MEMBER_SPEND || SIZE.matcher(q).find()));
        return new AnalyticsPlan(metric,range[0],range[1],status,highFirst,n);
    }

    String describe() {
        String title=switch(metric) {case STOCK -> "当前库存"; case MEMBER_SPEND -> "会员消费金额"; case STATUS_COUNT -> "订单状态";};
        return title + (descending ? "降序" : "升序") + "，最多 " + limit + " 行"
                + (start==null ? "" : "，"+start+" 至 "+end) + (status==null ? "" : "，状态 "+status);
    }

    String sql() {
        String direction=descending ? " DESC" : " ASC";
        String filters=" WHERE delete_status = 0";
        if (start!=null) filters+=" AND create_time >= '"+start+"' AND create_time < '"+end.plusDays(1)+"'";
        if (status!=null) filters+=" AND status = "+status;
        return switch (metric) {
            case STOCK -> "SELECT name AS product_name, category_name, price, stock FROM pms_product ORDER BY stock"
                    +direction+", id ASC";
            case MEMBER_SPEND -> "SELECT member_username, COUNT(*) AS order_cnt, SUM(pay_amount) AS total_spent FROM oms_order"
                    +filters+" GROUP BY member_username ORDER BY total_spent"+direction+", member_username ASC";
            case STATUS_COUNT -> "SELECT status, COUNT(*) AS order_cnt, SUM(pay_amount) AS total_gmv FROM oms_order"
                    +filters+" GROUP BY status ORDER BY status ASC";
        } + " LIMIT "+limit;
    }

    void verify(List<Map<String,Object>> rows) {
        if (rows.size()>limit) throw new IllegalStateException("返回数量超出查询计划");
        String key=switch(metric) { case STOCK -> "stock"; case MEMBER_SPEND -> "total_spent"; case STATUS_COUNT -> "status"; };
        BigDecimal prev=null;
        for (var row: rows) {
            Object raw=row.entrySet().stream().filter(e -> key.equalsIgnoreCase(e.getKey()))
                    .map(Map.Entry::getValue).filter(Number.class::isInstance).findFirst()
                    .orElseThrow(()->new IllegalStateException("查询结果缺少数值列 "+key));
            BigDecimal value=new BigDecimal(raw.toString());
            if (prev!=null && (descending ? value.compareTo(prev)>0 : value.compareTo(prev)<0))
                throw new IllegalStateException("返回顺序与查询计划不一致");
            prev=value;
        }
    }
}
