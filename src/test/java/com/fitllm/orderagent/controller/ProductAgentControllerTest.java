package com.fitllm.orderagent.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitllm.orderagent.agent.ToolChatClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ProductAgentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private ScriptedChatClient chatClient;

    @Test
    void executesTwoModelSelectedToolsAgainstTheDatabaseAndReturnsTheirEvidence() throws Exception {
        chatClient.expect(
                toolReply("rank", "find_product_declines", """
                        {"previousFrom":"2026-10-01","previousToExclusive":"2026-11-01",
                         "currentFrom":"2026-11-01","currentToExclusive":"2026-12-01","limit":3}
                        """),
                toolReply("status", "get_ranked_product_order_statuses", "{\"productIds\":[101,102,103]}"),
                answer("通勤耳机从 20 件降到 8 件，11 月有 2 条待发货订单。"));

        ask().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.toolCalls.length()").value(2))
                .andExpect(jsonPath("$.data.toolCalls[0].result[0].declineQuantity").value(12))
                .andExpect(jsonPath("$.data.toolCalls[1].arguments.productIds[0]").value(101))
                .andExpect(jsonPath("$.data.toolCalls[1].result[0].orderCount").value(2));
        assertEquals(3, chatClient.calls);
    }

    @Test
    void rejectsStatusLookupForAProductOutsideTheCurrentRanking() throws Exception {
        chatClient.expect(
                toolReply("rank", "find_product_declines", """
                        {"previousFrom":"2026-10-01","previousToExclusive":"2026-11-01",
                         "currentFrom":"2026-11-01","currentToExclusive":"2026-12-01","limit":1}
                        """),
                toolReply("status", "get_ranked_product_order_statuses", "{\"productIds\":[104]}"),
                answer("该商品不在本次排行中。"));

        ask().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.toolCalls[0].success").value(true))
                .andExpect(jsonPath("$.data.toolCalls[1].success").value(false))
                .andExpect(jsonPath("$.data.toolCalls[1].result.error").value("商品 ID 必须来自本轮排行结果"));
    }

    @Test
    void terminatesAfterFiveToolCalls() throws Exception {
        ObjectNode reply = toolReply("status", "get_ranked_product_order_statuses", "{\"productIds\":[101]}");
        chatClient.expect(reply, reply, reply, reply, reply, reply);

        ask().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.toolCalls.length()").value(5))
                .andExpect(jsonPath("$.data.answer").value(org.hamcrest.Matchers.containsString("调用上限")));
        assertEquals(6, chatClient.calls);
    }

    private ResultActions ask() throws Exception {
        return mockMvc.perform(post("/api/agent/ask")
                .header("Authorization", "Bearer token-m1001")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"对比 2026 年 10 月和 11 月，再查排名商品的状态\"}"));
    }

    private ObjectNode answer(String text) {
        return json.createObjectNode().put("role", "assistant").put("content", text);
    }

    private ObjectNode toolReply(String id, String name, String args) {
        ObjectNode message = json.createObjectNode().put("role", "assistant");
        ObjectNode call = message.putArray("tool_calls").addObject().put("id", id).put("type", "function");
        call.putObject("function").put("name", name).put("arguments", args);
        return message;
    }

    @TestConfiguration
    static class ModelStubConfiguration {
        @Bean
        @Primary
        ScriptedChatClient scriptedChatClient() {
            return new ScriptedChatClient();
        }
    }

    static class ScriptedChatClient implements ToolChatClient {
        private final ArrayDeque<ObjectNode> replies = new ArrayDeque<>();
        private int calls;

        void expect(ObjectNode... messages) {
            replies.clear();
            replies.addAll(List.of(messages));
            calls = 0;
        }

        @Override
        public ObjectNode nextMessage(List<ObjectNode> messages, List<Map<String, Object>> tools) {
            calls++;
            return replies.removeFirst();
        }
    }
}
