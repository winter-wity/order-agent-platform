package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitllm.orderagent.common.BoundedTtlMap;
import com.fitllm.orderagent.common.ConflictException;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.enums.OrderStatusEnum;
import com.fitllm.orderagent.security.MerchantContextHolder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** 每个会话仅保存最近两次可复算的固定查询。新请求一次只覆盖一个明确的条件。 */
@Service
public class ChatBiConversationService {
    private record Key(long merchant, String username, String conversation) {}
    private record History(MetricQuery previous, MetricQuery last) {}
    private static final Pattern MONTH = Pattern.compile("(?:(\\d{4})年)?(\\d{1,2})月份?的?");
    private static final Pattern TOP = Pattern.compile("(?:前|[Tt][Oo][Pp])(\\d{1,4})(?:个|名)?");
    private static final Pattern CHANGE = Pattern.compile("(?:这两个月|两个月|这俩月|销售额)?(?:环比)?(?:变化|下降|增长|增加|减少|相差|差|对比|比较)(?:了)?(?:多少|多少元|多少个点|一下|怎么样|这两个月)?|环比(?:呢|多少|怎么样)?");
    private final BoundedTtlMap<Key, History> history;
    private final Set<Key> busy = ConcurrentHashMap.newKeySet();
    private final long ttlMs;
    private final ChatBiAgentService agent;
    private final ObjectMapper mapper;

    public ChatBiConversationService(ChatBiAgentService agent, ObjectMapper mapper,
            @Value("${ai.conversation.max-entries:1000}") int maxEntries,
            @Value("${ai.conversation.ttl-ms:1800000}") long ttlMs) {
        if (ttlMs <= 0 || maxEntries <= 0) throw new IllegalArgumentException("会话容量和有效期必须为正");
        this.agent = agent;
        this.mapper = mapper;
        this.history = new BoundedTtlMap<>(maxEntries);
        this.ttlMs = ttlMs;
    }

    public ChatBiResponse ask(String question, String conversationId) {
        return ask(question, conversationId, event -> {});
    }

    public ChatBiResponse ask(String question,String conversationId,java.util.function.Consumer<AnalysisTrace.Event> events) {
        if (conversationId != null && !conversationId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("conversationId 仅允许 1 至 64 位字母、数字、下划线或短横线");
        }
        Key key = conversationId == null ? null : new Key(MerchantContextHolder.getMerchantId(),
                MerchantContextHolder.getPrincipalUsername(), conversationId);
        if (key != null && !busy.add(key)) {
            throw new ConflictException("本会话的上一个问题还在处理中，请稍后再试");
        }
        try {
            return AnalysisTrace.run(events, () -> route(question, key));
        } finally {
            if (key != null) busy.remove(key);
        }
    }

    private ChatBiResponse route(String question, Key key) {
        String text = question == null ? "" : question.replaceAll("[\\s，,。？！?!]+", "");
        String fragment = text.replaceFirst("^(?:那就|那么|那|再看|换成|改成|只看|再查)", "")
                .replaceFirst("(?:呢|吧)$", "");
        boolean wantsAnalysis = SalesPlan.requested(fragment) || SalesAnalysisRequest.matches(fragment);
        ChatBiResponse refused = agent.refuseIfCrossMerchant(question);
        if (refused != null) return refused;
        if(question!=null && !question.isBlank()) {
            var knowledge=agent.knowledge(question);
            if(knowledge!=null) return knowledge;
        }
        if (key == null) {
            return wantsAnalysis ? analyze(question, fragment, null, null) : agent.ask(question);
        }
        return routeWithHistory(question, text, fragment, wantsAnalysis, key);
    }

    private ChatBiResponse routeWithHistory(String question, String text, String fragment,
                                            boolean wantsAnalysis, Key key) {
        History state = history.get(key);
        MetricQuery last = state == null ? null : state.last();
        if (wantsAnalysis) return analyze(question, fragment, state, key);
        if (CHANGE.matcher(fragment).matches()) return compare(question, state);
        if (fragment.matches(".*(?<![0-9])(?:0{1,2}|1[3-9]|[2-9][0-9]|[0-9]{3,})月.*")) {
            return agent.clarify(question, "月份应为 1 至 12，请提供正确的年月。");
        }

        var month = MONTH.matcher(fragment);
        var top = TOP.matcher(fragment);
        String statusName = fragment.replaceFirst("(?:的订单|的|订单)$", "");
        boolean all = statusName.equals("全部状态") || statusName.equals("所有状态");
        OrderStatusEnum status = statusOf(statusName);
        boolean include = fragment.matches("(?:包含|含|算上)已删除(?:的)?(?:订单)?");
        boolean exclude = fragment.matches("(?:排除|不含|不包含)已删除(?:的)?(?:订单)?");
        boolean shortStatus = status != null && (!fragment.endsWith("订单") || !fragment.equals(text));
        boolean followUp = month.matches() || top.matches() || include || exclude || all || shortStatus;
        ChatBiResponse reply;
        if (followUp) {
            if (last == null) return agent.clarify(question, "没有可沿用的查询，请先说明指标和时间，例如“2026年11月各品类销售额”。");
            MetricQuery next;
            if (month.matches()) {
                int m = Integer.parseInt(month.group(2));
                int year = month.group(1) != null ? Integer.parseInt(month.group(1))
                        : last.start() != null && last.end() != null && last.start().getYear() == last.end().getYear()
                          ? last.start().getYear() : 0;
                if (year < 1000 || m < 1 || m > 12) {
                    return agent.clarify(question, "请指定有效的年份和月份，例如“2026年10月”。");
                }
                next = last.inMonth(YearMonth.of(year, m));
            } else if (top.matches()) {
                int limit = Integer.parseInt(top.group(1));
                if (!last.tool().equals("topProducts") || limit < 1 || limit > 20) {
                    return agent.clarify(question, "只有热销商品排行支持调整名次，请指定前 1 至 20 名。");
                }
                next = new MetricQuery(last.tool(), last.start(), last.end(), null, true, limit);
            } else if (include || exclude) {
                if (last.tool().equals("topProducts")) return agent.clarify(question, "热销榜固定排除已删除订单。");
                next = new MetricQuery(last.tool(), last.start(), last.end(), last.status(), exclude, null);
            } else {
                if (!last.tool().equals("dailyOrderTrend") && !last.tool().equals("countAndSumOrders")) {
                    return agent.clarify(question, "当前指标不支持切换订单状态，请指定日期和订单量或订单趋势。");
                }
                next = new MetricQuery(last.tool(), last.start(), last.end(),
                        all ? null : status.getCode(), last.excludeDeleted(), null);
            }
            reply = agent.followUp(question, next);
        } else if (fragment.matches("(?:上个月|上月|上季度|去年|去年双十一|昨天|上周)")) {
            return agent.clarify(question, "请给出明确的年月，例如“2026年10月”。");
        } else if (fragment.matches(".*(?:环比|同比|相比|对比|比较|下降了多少|变化了多少).*")) {
            return agent.clarify(question, "请分别查询两个月的品类销售额，再问“变化了多少”。");
        } else {
            reply = agent.ask(question);
        }
        MetricQuery current = MetricQuery.fromResult(reply, mapper);
        if (current != null) {
            history.put(key, new History(last, current), ttlMs);
        } else {
            history.remove(key);
        }
        return reply;
    }

    private ChatBiResponse analyze(String question, String fragment, History state, Key key) {
        var goal=SalesPlan.parse(fragment);
        if (goal==null) return agent.clarify(question,"请明确分析条件，例如：对比10月和11月销售额，如果降幅超过20%再分析前3个商品。");
        var plan = SalesAnalysisRequest.parse(goal.normalized(), state == null ? null : state.previous(),
                state == null ? null : state.last());
        if (plan == null) return agent.clarify(question, SalesAnalysisRequest.GUIDE);
        var response = agent.planSales(question, plan.earlier(), plan.later(), goal);
        if (key != null && response.isSuccess()) {
            history.put(key, new History(plan.earlier(), plan.later()), ttlMs);
        }
        return response;
    }

    private OrderStatusEnum statusOf(String text) {
        for (var state : OrderStatusEnum.values()) {
            if (state.getDesc().equals(text) || (state == OrderStatusEnum.INVALID && text.equals("无效"))) return state;
        }
        return null;
    }

    private ChatBiResponse compare(String question, History state) {
        MetricQuery a = state == null ? null : state.previous();
        MetricQuery b = state == null ? null : state.last();
        if (!SalesAnalysisRequest.validPair(a, b)) {
            return agent.clarify(question, "请先查询两个不同自然月的品类销售额，并保持相同的删除过滤条件。");
        }
        MetricQuery earlier = a.start().isBefore(b.start()) ? a : b;
        MetricQuery later = earlier == a ? b : a;
        if (question.contains("环比") && !earlier.start().plusMonths(1).equals(later.start())) {
            return agent.clarify(question, "环比需要连续两个月的数据。可改问“相差多少”。");
        }
        return agent.planSales(question, earlier, later, false);
    }
}
