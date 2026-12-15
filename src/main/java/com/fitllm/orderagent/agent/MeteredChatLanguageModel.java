package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitllm.orderagent.security.MerchantContextHolder;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * LangChain4j ChatLanguageModel 计量与原子预占预算装饰器。
 *
 * 工程加固特性：
 * 1. 完整委托 defaultRequestParameters / supportedCapabilities / listeners / chat(ChatRequest)，
 *    确保包装 OpenAiChatModel 等真实模型时保留 OpenAiChatRequestParameters，避免参数强转 ClassCastException；
 * 2. 剥离 ToolExecutionRequest JSON 中显式为 null 的参数键，彻底规避 LangChain4j 1.0.0-beta1
 *    DefaultToolExecutor.coerceArgument 在遇到显式 null 时抛出 NullPointerException 的框架缺陷；
 * 3. 调用前原子预占商户当日 Token 配额（超额抛 429），调用后按实耗结算（缺失 usage 时按保守估算兜底），异常自动归还预占。
 */
public class MeteredChatLanguageModel implements ChatLanguageModel {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ChatLanguageModel delegate;
    private final AgentBudgetGuard budgetGuard;

    public MeteredChatLanguageModel(ChatLanguageModel delegate, AgentBudgetGuard budgetGuard) {
        this.delegate = delegate;
        this.budgetGuard = budgetGuard;
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return delegate.defaultRequestParameters();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }

    @Override
    public List<ChatModelListener> listeners() {
        return delegate.listeners();
    }

    @Override
    public ChatResponse chat(ChatRequest chatRequest) {
        return executeMeteredChat(() -> delegate.chat(chatRequest), "LangChain4j");
    }

    @Override
    public ChatResponse doChat(ChatRequest chatRequest) {
        return executeMeteredChat(() -> delegate.doChat(chatRequest), "LangChain4j");
    }

    private ChatResponse executeMeteredChat(Supplier<ChatResponse> call, String providerTag) {
        budgetGuard.rethrowIfRequestTripped();
        long merchantId = MerchantContextHolder.getMerchantId();
        long reserved = budgetGuard.reserveDailyQuota(merchantId);
        boolean settled = false;
        try {
            ChatResponse response = call.get();
            TokenUsage usage = (response != null) ? response.tokenUsage() : null;
            Integer in = (usage != null) ? usage.inputTokenCount() : null;
            Integer out = (usage != null) ? usage.outputTokenCount() : null;
            int fallbackEst = estimateFallbackTokens(response != null && response.aiMessage() != null
                    ? response.aiMessage().text() : null);
            budgetGuard.settleWithUsageFallback(merchantId, reserved, in, out, fallbackEst, providerTag);
            settled = true;
            return stripNullToolArgs(response);
        } finally {
            if (!settled) {
                budgetGuard.releaseQuotaReservation(merchantId, reserved);
            }
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        budgetGuard.rethrowIfRequestTripped();
        long merchantId = MerchantContextHolder.getMerchantId();
        long reserved = budgetGuard.reserveDailyQuota(merchantId);
        boolean settled = false;
        try {
            Response<AiMessage> response = delegate.generate(messages);
            TokenUsage usage = (response != null) ? response.tokenUsage() : null;
            Integer in = (usage != null) ? usage.inputTokenCount() : null;
            Integer out = (usage != null) ? usage.outputTokenCount() : null;
            int fallbackEst = estimateFallbackTokens(response != null && response.content() != null
                    ? response.content().text() : null);
            budgetGuard.settleWithUsageFallback(merchantId, reserved, in, out, fallbackEst, "LangChain4j-legacy");
            settled = true;
            return response;
        } finally {
            if (!settled) {
                budgetGuard.releaseQuotaReservation(merchantId, reserved);
            }
        }
    }

    /**
     * 过滤掉模型在 tool_calls 参数 JSON 中显式输出的 null 值字段（如 {"status": null}），
     * 防止 LangChain4j 1.0.0-beta1 DefaultToolExecutor.coerceArgument 对 null 调 getClass() 报 NPE。
     */
    private ChatResponse stripNullToolArgs(ChatResponse response) {
        if (response == null || response.aiMessage() == null || !response.aiMessage().hasToolExecutionRequests()) {
            return response;
        }
        List<ToolExecutionRequest> original = response.aiMessage().toolExecutionRequests();
        boolean changed = false;
        List<ToolExecutionRequest> sanitized = new ArrayList<>(original.size());
        for (ToolExecutionRequest req : original) {
            String cleanedArgs = removeNullFieldsFromJsonObject(req.arguments());
            if (!cleanedArgs.equals(req.arguments())) {
                changed = true;
                sanitized.add(ToolExecutionRequest.builder()
                        .id(req.id())
                        .name(req.name())
                        .arguments(cleanedArgs)
                        .build());
            } else {
                sanitized.add(req);
            }
        }
        if (!changed) {
            return response;
        }
        AiMessage newMsg = (response.aiMessage().text() != null)
                ? AiMessage.from(response.aiMessage().text(), sanitized)
                : AiMessage.from(sanitized);
        ChatResponse.Builder builder = ChatResponse.builder().aiMessage(newMsg);
        if (response.metadata() != null) {
            builder.metadata(response.metadata());
        } else {
            builder.tokenUsage(response.tokenUsage()).finishReason(response.finishReason());
        }
        return builder.build();
    }

    static String removeNullFieldsFromJsonObject(String rawJson) {
        if (rawJson == null || rawJson.isBlank() || !rawJson.contains("null")) {
            return rawJson == null ? "{}" : rawJson;
        }
        try {
            JsonNode tree = JSON.readTree(rawJson);
            if (!(tree instanceof ObjectNode obj)) {
                return rawJson;
            }
            boolean removed = false;
            Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (e.getValue() == null || e.getValue().isNull()) {
                    it.remove();
                    removed = true;
                }
            }
            return removed ? obj.toString() : rawJson;
        } catch (Exception ignored) {
            return rawJson;
        }
    }

    private int estimateFallbackTokens(String replyText) {
        int replyLen = (replyText == null) ? 0 : replyText.length();
        return Math.max(AgentBudgetGuard.DEFAULT_MISSING_USAGE_FALLBACK_TOKENS, replyLen * 2);
    }
}
