package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitllm.orderagent.security.MerchantContextHolder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容接口的通信层（V7 全链路统一预算与 Token 计量版）。
 *
 * 与 LangChain4j 链路的 MeteredChatLanguageModel 共享同一套 AgentBudgetGuard：
 * 1. 请求发出前原子预占商户当日 Token 配额（防并发刷穿账单）；
 * 2. 响应返回后提取 OpenAI 标准 usage.prompt_tokens / completion_tokens 完成实耗结算；
 * 3. 网络异常或解析失败时在 finally 自动释放预占额度。
 */
@Component
public class OpenAiToolChatClient implements ToolChatClient {

    private final RestClient client;
    private final String chatUrl;
    private final String apiKey;
    private final String model;
    private final AgentBudgetGuard budgetGuard;

    public OpenAiToolChatClient(RestClient.Builder builder,
                                AgentBudgetGuard budgetGuard,
                                @Value("${ORDER_AGENT_CHAT_URL:}") String chatUrl,
                                @Value("${ORDER_AGENT_API_KEY:}") String apiKey,
                                @Value("${ORDER_AGENT_MODEL:}") String model) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(20000);
        this.client = builder.requestFactory(factory).build();
        this.budgetGuard = budgetGuard;
        this.chatUrl = chatUrl;
        this.apiKey = apiKey;
        this.model = model;
    }

    @Override
    public ObjectNode nextMessage(List<ObjectNode> messages, List<Map<String, Object>> tools) {
        if (chatUrl.isBlank() || apiKey.isBlank() || model.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "订单 Agent 的模型配置尚未填写");
        }
        budgetGuard.rethrowIfRequestTripped();
        long merchantId = MerchantContextHolder.getMerchantId();
        long reserved = budgetGuard.reserveDailyQuota(merchantId);
        boolean settled = false;
        try {
            JsonNode response;
            try {
                response = client.post()
                        .uri(chatUrl)
                        .headers(headers -> headers.setBearerAuth(apiKey))
                        .body(Map.of("model", model, "messages", messages, "tools", tools, "tool_choice", "auto"))
                        .retrieve().body(JsonNode.class);
            } catch (RestClientException e) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型服务调用失败，请稍后重试");
            }
            ObjectNode message = parseAndMeterResponse(merchantId, reserved, response);
            settled = true;
            return message;
        } finally {
            if (!settled) {
                budgetGuard.releaseQuotaReservation(merchantId, reserved);
            }
        }
    }

    /** 解析 OpenAI 兼容响应并结算 Token 消耗（上游缺失 usage 时触发保守估算兜底，绝不静默记 0） */
    public ObjectNode parseAndMeterResponse(long merchantId, long reservedTokens, JsonNode response) {
        if (response != null && response.path("choices").path(0).path("message") instanceof ObjectNode message
                && "assistant".equals(message.path("role").asText())) {
            JsonNode usage = response.path("usage");
            Integer promptTokens = null;
            Integer completionTokens = null;
            if (!usage.isMissingNode() && usage.isObject()) {
                if (usage.has("prompt_tokens")) {
                    promptTokens = usage.path("prompt_tokens").asInt(0);
                } else if (usage.has("input_tokens")) {
                    promptTokens = usage.path("input_tokens").asInt(0);
                }
                if (usage.has("completion_tokens")) {
                    completionTokens = usage.path("completion_tokens").asInt(0);
                } else if (usage.has("output_tokens")) {
                    completionTokens = usage.path("output_tokens").asInt(0);
                }
            }
            int fallbackEst = Math.max(AgentBudgetGuard.DEFAULT_MISSING_USAGE_FALLBACK_TOKENS,
                    message.toString().length() * 2);
            budgetGuard.settleWithUsageFallback(
                    merchantId, reservedTokens, promptTokens, completionTokens, fallbackEst, "OpenAiToolChatClient");
            return message;
        }
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型服务返回了无法解析的消息");
    }
}
