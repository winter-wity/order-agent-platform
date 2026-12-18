package com.fitllm.orderagent.agent;

import com.fitllm.orderagent.domain.vo.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/** 请求级执行器。模型只能提议白名单动作，业务条件和金额由 Java 复核。 */
final class SalesAgentExecutor {
    record Observation(long baseQuantity, long currentQuantity, BigDecimal delta) {
        boolean canSplit() { return baseQuantity>0 && currentQuantity>0; }
    }
    private final SalesAttribution attribution;
    private final SalesToolPlanner planner;

    SalesAgentExecutor(OrderAnalyticsTools tools, SalesToolPlanner planner) {
        this.attribution=new SalesAttribution(tools);
        this.planner=planner;
    }

    void execute(ChatBiResponse out,String question,MetricQuery a,MetricQuery b,SalesPlan plan,
                 List<SalesToolPlanner.Attempt> trace) {
        boolean useModel=planner!=null && plan.dropAbove()==null && plan.goal()!=SalesPlan.Goal.MIX;
        String prefix=useModel ? "MODEL_" : "";
        out.setEngineMode(useModel ? "MODEL_SALES_PLANNER" : "RULE_SALES_PLANNER");
        AnalysisTrace.step("计划",a.start()+" 至 "+b.end()+" · "+plan.goal());
        if (useModel && plan.goal()!=SalesPlan.Goal.DIAGNOSE) {
            planner.choose(question,a,b,plan.goal()==SalesPlan.Goal.PRODUCTS,trace);
        }
        var base=attribution.summary(a);
        var current=attribution.summary(b);
        var change=ChatBiAgentService.SalesChange.of(a,b,base,current);
        var observed=new Observation(base.getTotalQuantity(),current.getTotalQuantity(),change.delta());
        AnalysisTrace.step("汇总","已读取两个月的销售额和销量");
        if (plan.goal()==SalesPlan.Goal.COMPARE || !plan.shouldExpand(change)) {
            out.setEngineMode(prefix+"MONTH_COMPARISON");
            ChatBiAgentService.renderComparison(out,change,a.excludeDeleted(),base,current);
            if (plan.dropAbove()!=null) {
                String reason=change.percent()==null ? "基期金额为零，无法判断降幅" : "降幅未超过 "+plan.dropAbove()+"%";
                AnalysisTrace.step("提前结束",reason);
                out.setAnswer(out.getAnswer()+reason+"，未查询商品明细。");
            }
            return;
        }
        if(plan.goal()==SalesPlan.Goal.MIX) {
            out.setEngineMode("QUANTITY_MIX");
            if(!observed.canSplit()) throw new SalesAttribution.Incomplete("ZERO_UNITS","有月份销量为零，无法进行量价拆解。");
            ChatBiAgentService.renderComparison(out,change,a.excludeDeleted(),base,current);
            split(out,change,observed);
            return;
        }
        if(plan.goal()==SalesPlan.Goal.DIAGNOSE) {
            String next;
            if(useModel) {
                try {
                    next=planner.choose(question,a,b,false,trace,observed);
                } catch(org.springframework.web.server.ResponseStatusException unavailable) {
                    int status=unavailable.getStatusCode().value();
                    if(status!=502 && status!=503 && status!=504) throw unavailable;
                    recover(out,change,observed,base,current,a.excludeDeleted(),"模型服务不可用");
                    return;
                }
            } else {
                next=observed.canSplit()?SalesToolPlanner.MIX:SalesToolPlanner.EXPLAIN;
                AnalysisTrace.step("规则选择",observed.canSplit()?"两个月均有销量，执行量价拆解":"存在零销量月份，核对商品贡献");
            }
            if(SalesToolPlanner.MIX.equals(next)) {
                out.setEngineMode(prefix+"QUANTITY_MIX");
                ChatBiAgentService.renderComparison(out,change,a.excludeDeleted(),base,current);
                split(out,change,observed);
                return;
            }
        }
        AnalysisTrace.step("下钻","按商品汇总并核对两个自然月");
        out.setEngineMode(prefix+"SALES_ATTRIBUTION");
        try {
            attribution.expand(out,a,b,base,current,plan);
        } catch (org.springframework.dao.TransientDataAccessException timeout) {
            if(plan.goal()!=SalesPlan.Goal.DIAGNOSE) throw timeout;
            recover(out,change,observed,base,current,a.excludeDeleted(),"商品明细暂时不可用");
        }
    }

    // 只恢复开放诊断。明确指定商品、预算耗尽、对账失败或非法计划均不可静默换目标。
    private void recover(ChatBiResponse out, ChatBiAgentService.SalesChange change, Observation obs,
                         CategorySalesResult base,CategorySalesResult current,boolean exclude,String reason) {
        AnalysisTrace.step("降级",reason+"，复用已获取的两个月汇总");
        ChatBiAgentService.renderComparison(out,change,exclude,base,current);
        out.setEngineMode(obs.canSplit()?"FALLBACK_QUANTITY_MIX":"FALLBACK_MONTH_COMPARISON");
        if(obs.canSplit()) split(out,change,obs);
        out.setSecurityAuditNote(reason + "，复用两个月的汇总，未提供商品归因");
        out.setAnswer(reason+"，仅按月度汇总计算，未提供商品归因。"+out.getAnswer());
    }

    record Split(ChatBiAgentService.SalesChange change, long baseUnits,long currentUnits,
                 BigDecimal quantityEffect,BigDecimal priceMixEffect) {}

    private void split(ChatBiResponse out,ChatBiAgentService.SalesChange change,Observation obs) {
        if(!obs.canSplit()) throw new SalesAttribution.Incomplete("ZERO_UNITS","销量为零，无法计算平均单价。");
        var volume=change.baseAmount().multiply(BigDecimal.valueOf(obs.currentQuantity()-obs.baseQuantity()))
                .divide(BigDecimal.valueOf(obs.baseQuantity()),2,RoundingMode.HALF_UP);
        var mix=change.delta().subtract(volume);
        out.setStructuredResult(new Split(change,obs.baseQuantity(),obs.currentQuantity(),volume,mix));
        out.setMetricName("销量与平均单价拆解");
        out.setMetricFormula("销量影响 = 基期平均单价 × 销量差；平均单价及结构影响 = 总差额 − 销量影响");
        out.setColumns(List.of("因素","金额变化（元）"));
        out.setTableRows(List.of(Map.of("因素","销量","金额变化（元）",volume),
                Map.of("因素","平均单价及商品结构","金额变化（元）",mix)));
        out.setAnswer(out.getAnswer()+"按基期平均单价计算，销量影响 "+volume+" 元，平均单价及商品结构影响 "+mix+" 元。此拆解不能证明商品调价。");
        AnalysisTrace.step("拆解","两项影响合计 "+volume.add(mix)+" 元");
    }
}
