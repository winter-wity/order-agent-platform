package com.fitllm.orderagent.agent;

import java.util.*;
import java.util.function.Consumer;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;

/** 同步请求内的执行事件，禁止记录模型推理文本、密钥和原始行。 */
public final class AnalysisTrace {
    public record Event(int seq, String stage, String detail, long elapsedMs) {}
    private static final ThreadLocal<AnalysisTrace> CURRENT=new ThreadLocal<>();
    private final long start=System.nanoTime();
    private final List<Event> events=new ArrayList<>();
    private final Consumer<Event> listener;
    private java.util.concurrent.CancellationException cancellation;

    // LangChain4j 可能包装工具异常。后续工具及模型调用仍须服从同一个请求的取消信号。
    static void checkActive() {
        var trace = CURRENT.get();
        if (trace != null && trace.cancellation != null) throw trace.cancellation;
    }

    static boolean cancelled() {
        var trace = CURRENT.get();
        return trace != null && trace.cancellation != null;
    }
    private AnalysisTrace(Consumer<Event> listener){this.listener=listener;}

    public static ChatBiResponse run(Consumer<Event> listener, java.util.function.Supplier<ChatBiResponse> action) {
        var previous=CURRENT.get();
        var trace=new AnalysisTrace(listener);
        CURRENT.set(trace);
        try {
            step("路由","识别问题与会话条件");
            var reply=action.get();
            step("结束",reply.getRouteType());
            reply.setSteps(trace.events);
            return reply;
        } finally {
            if(previous==null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }

    static void step(String stage,String detail) {
        checkActive();
        var trace=CURRENT.get();
        if(trace==null || trace.events.size()>=40) return;
        var e=new Event(trace.events.size()+1,stage,detail,(System.nanoTime()-trace.start)/1_000_000);
        trace.events.add(e);
        try {
            trace.listener.accept(e);
        } catch (java.util.concurrent.CancellationException cancelled) {
            trace.cancellation = cancelled;
            throw cancelled;
        }
    }
}
