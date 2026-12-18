package com.fitllm.orderagent.agent;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/** 支持限定动作的分析计划，阈值按未舍入的金额差判断。 */
record SalesPlan(Goal goal, BigDecimal dropAbove, int top, String normalized) {
    enum Goal { COMPARE, PRODUCTS, DIAGNOSE, MIX }
    private static final Pattern CONDITION=Pattern.compile(
            "(?:如果|若)(?:销售额)?(?:降幅|下降幅度|下降|下滑)(?:超过|大于|>)(\\d{1,3}(?:\\.\\d{1,2})?)[%％](?:则|就)?(?:再)?(?:帮我)?(?:分析|找出|查看|拆解|查)(?:造成下降的|拖累最大的|影响最大的)?(?:前([1-9]|1\\d|20|一|二|三|四|五|六|七|八|九|十)(?:名|个|款)?)?商品(?:贡献|归因)?$");
    static boolean requested(String s) {
        return s.startsWith("如果") || s.startsWith("若") || s.contains("量价拆解") ||
                s.contains("销售额") && s.matches(".*(?:如果|若|诊断|复盘|[%％]).*");
    }
    static SalesPlan parse(String s) {
        var m=CONDITION.matcher(s);
        if(m.find()){
            var threshold=new BigDecimal(m.group(1));
            if(threshold.compareTo(BigDecimal.valueOf(100))>=0) return null;
            String n=m.group(2);
            int limit=n==null?20:n.matches("\\d+")?Integer.parseInt(n):"一二三四五六七八九十".indexOf(n)+1;
            return new SalesPlan(Goal.PRODUCTS,threshold,limit,s.substring(0,m.start()));
        }
        if(s.matches(".*(?:如果|若|[%％]).*")) return null;
        if(s.contains("量价拆解")) {
            if(s.contains("商品")) return null;
            return new SalesPlan(Goal.MIX,null,20,s.replace("量价拆解","分析"));
        }
        if(s.contains("诊断") || s.contains("复盘")) {
            if (s.contains("商品")) return null;
            return new SalesPlan(Goal.DIAGNOSE,null,20,s.replace("复盘","分析").replace("诊断","分析"));
        }
        return new SalesPlan(SalesAnalysisRequest.comparison(s)?Goal.COMPARE:Goal.PRODUCTS,null,20,s);
    }
    boolean shouldExpand(ChatBiAgentService.SalesChange c) {
        return dropAbove==null || c.baseAmount().signum()>0 &&
                c.delta().negate().movePointRight(2).compareTo(c.baseAmount().multiply(dropAbove))>0;
    }
}
