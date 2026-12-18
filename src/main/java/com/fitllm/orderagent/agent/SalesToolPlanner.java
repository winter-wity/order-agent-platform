package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitllm.orderagent.security.MerchantContextHolder;

import java.time.YearMonth;
import java.util.*;

/** 模型只选择分析工具和查询参数，不接收原始订单，不生成结论。 */
final class SalesToolPlanner {
    static final String COMPARE = "compare_sales";
    static final String EXPLAIN = "explain_sales";
    private static final List<Map<String,Object>> TOOLS = List.of(
            tool(COMPARE, "对比两个月的估算销售额、差额和变化率。用于询问多少、变化幅度。"),
            tool(EXPLAIN, "分析销售额变化原因、商品贡献和抵消项。用于询问为什么、归因或分析报告。"));

    private static Map<String,Object> tool(String name, String description) {
        var month = Map.of("type", "string", "description", "yyyy-MM");
        return Map.of("type", "function", "function", Map.of("name", name, "description", description,
                "parameters", Map.of("type","object","additionalProperties",false,
                        "properties",Map.of("from",month,"to",month,"excludeDeleted",Map.of("type","boolean")),
                        "required",List.of("from","to","excludeDeleted"))));
    }

    record Attempt(String tool, boolean validArguments, String feedback) {}
    private final ToolChatClient client;
    private final ObjectMapper json;
    private final AgentBudgetGuard guard;

    SalesToolPlanner(ToolChatClient client, ObjectMapper json, AgentBudgetGuard guard) {
        this.client = client;
        this.json = json;
        this.guard = guard;
    }

    String choose(String question, MetricQuery a, MetricQuery b, boolean explain, List<Attempt> trace) {
        return choose(question,a,b,explain,trace,null);
    }

    static final String MIX="quantity_mix";
    private static final List<Map<String,Object>> DIAGNOSTICS = List.of(
            tool(MIX,"量价拆解。两个月销量均为正时按基期件单价拆解销量与均价变化。"),
            tool(EXPLAIN,"商品级核对，分析新增、消失及抵消项，任一月份没有销量时优先使用。"));

    String choose(String question, MetricQuery a, MetricQuery b, boolean explain, List<Attempt> trace,
                  SalesAgentExecutor.Observation observation) {
        boolean diagnostic=observation!=null;
        String from = YearMonth.from(a.start()).toString(), to = YearMonth.from(b.start()).toString();
        var messages = new ArrayList<ObjectNode>();
        messages.add(message("system", "只调用一个最适合用户问题的工具。按时间先后填写月份。"
                + "已确认的范围为 " + from + " 到 " + to + "，excludeDeleted=" + a.excludeDeleted()));
        if (diagnostic) messages.get(0).put("content",messages.get(0).get("content").asText()
                +"。已执行汇总查询，请根据汇总结果选择诊断方法。"+observation);
        messages.add(message("user", question));
        for (int round = 0; round < 2; round++) {
            guard.rethrowIfRequestTripped();
            guard.assertMerchantDailyQuotaAvailable(MerchantContextHolder.getMerchantId());
            var reply = client.nextMessage(List.copyOf(messages), diagnostic ? DIAGNOSTICS : TOOLS);
            var calls = reply.path("tool_calls");
            boolean single = calls.isArray() && calls.size() == 1 && !calls.path(0).path("id").asText("").isBlank();
            var function = calls.path(0).path("function");
            String name = single ? function.path("name").asText() : "";
            boolean known = (diagnostic ? MIX : COMPARE).equals(name) || EXPLAIN.equals(name);
            boolean valid = known && valid(function.path("arguments").asText(), from, to, a.excludeDeleted());
            boolean matches = diagnostic ? EXPLAIN.equals(name) || observation.canSplit()
                    : (explain ? EXPLAIN : COMPARE).equals(name);
            String feedback = !known ? "请只选择一个提供的工具。" : !matches && diagnostic ?
                    "存在零销量月份，无法进行量价拆解，请改用 explain_sales。" : !matches ?
                    (explain ? "用户要求分析商品贡献，请使用 explain_sales。" : "用户仅要求对比金额，请使用 compare_sales。") : valid ? "通过" :
                    "参数不符合范围，请检查 from、to 的先后顺序与 excludeDeleted 布尔值，不得增加其他字段。";
            trace.add(new Attempt(known ? name : "invalid", valid, feedback));
            AnalysisTrace.step(valid && matches ? "模型规划" : "计划驳回",(known ? name : "未知工具")+" · "+feedback);
            if (valid && matches) return name;
            if (single && known) {
                messages.add(reply);
                messages.add(message("tool", feedback).put("tool_call_id", calls.get(0).get("id").asText()));
            } else {
                messages.add(message("user", feedback));
            }
        }
        throw new SalesAttribution.Incomplete("INVALID_PLAN", "两次工具规划均未通过校验。");
    }

    private boolean valid(String args, String from, String to, boolean exclude) {
        try {
            JsonNode n = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(args);
            return n != null && n.isObject() && n.size() == 3 && from.equals(n.path("from").textValue())
                    && to.equals(n.path("to").textValue()) && n.path("excludeDeleted").isBoolean()
                    && n.path("excludeDeleted").booleanValue() == exclude;
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private ObjectNode message(String role, String content) {
        return json.createObjectNode().put("role",role).put("content",content);
    }
}
