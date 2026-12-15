package com.fitllm.orderagent.hardening;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ChatBiConversationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    private final String id = UUID.randomUUID().toString();

    private JsonNode ask(String token, long merchant, String session, String question) throws Exception {
        var request = json.createObjectNode().put("question", question);
        if (session != null) request.put("conversationId", session);
        var response = mvc.perform(post("/api/chatbi/ask").contentType("application/json")
                        .header("Authorization", "Bearer " + token).header("X-Merchant-Id", merchant)
                        .content(json.writeValueAsBytes(request)))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private JsonNode ask(String question) throws Exception {
        return ask("token-m1001", 1001, id, question);
    }

    @Test
    void monthFollowUpKeepsMetricAndComparesInCalendarOrder() throws Exception {
        var first = ask("帮我查询2026年11月份的销售额");
        assertTrue(first.path("answer").asText().contains("4378.00"));
        var next = ask("那 10 月呢？");
        assertEquals("categorySales", next.path("toolName").asText());
        assertEquals("那 10 月呢？", next.path("question").asText());
        assertTrue(next.path("answer").asText().contains("9154.00"));
        assertEquals("CONTEXT_FOLLOW_UP", next.path("engineMode").asText());
        var change = ask("下降了多少？");
        assertEquals("MONTH_COMPARISON", change.path("engineMode").asText());
        assertTrue(change.path("answer").asText().contains("52.17%"));
        assertTrue(change.path("answer").asText().contains("4776.00"));
        assertEquals(2, change.path("toolInvocations").size());
    }

    @Test
    void preserveYearStatusAndDeletionFilterThenOverrideOnlyStatus() throws Exception {
        ask("2025年11月有多少待发货订单，包含已删除");
        var next = ask("那10月呢");
        JsonNode params = json.readTree(next.path("toolArgs").asText());
        assertEquals("2025-10-01", params.path("startDate").asText());
        assertEquals(1, params.path("status").asInt());
        assertFalse(params.path("excludeDeleted").asBoolean(true));
        assertTrue(ask("换成2026年11月").path("answer").asText().contains("4 笔"));
        assertTrue(ask("那已发货的呢？").path("answer").asText().contains("1 笔"));
        assertTrue(ask("全部状态呢").path("answer").asText().contains("6 笔"));
    }

    @Test
    void noSharingAcrossMerchantsPrincipalsConversationsOrLegacyRequests() throws Exception {
        ask("token-group", 1001, id, "2026年11月各品类销售额");
        assertEquals("CLARIFY", ask("token-group", 1002, id, "那10月呢").path("routeType").asText());
        assertEquals("CLARIFY", ask("那10月呢").path("routeType").asText());
        assertEquals("CLARIFY", ask("token-group", 1001, "new-chat", "那10月呢").path("routeType").asText());
        assertEquals("CLARIFY", ask("token-group", 1001, null, "那10月呢").path("routeType").asText());
        assertTrue(ask("token-group", 1001, id, "那10月呢").path("answer").asText().contains("9154.00"));
    }

    @Test
    void rankingTrendInvalidMonthAndUnsupportedFilters() throws Exception {
        ask("2026年11月最热销的前3个商品");
        assertEquals(2, ask("换成前2名").path("tableRows").size());
        assertEquals("CLARIFY", ask("那13月呢？").path("routeType").asText());
        assertEquals("CLARIFY", ask("那已发货呢？").path("routeType").asText());
        assertEquals(2, ask("那10月呢").path("tableRows").size());
        ask("2026年11月每天的订单趋势");
        assertEquals("dailyOrderTrend", ask("那10月呢").path("toolName").asText());
    }

    @Test
    void noReplayingFreeSqlOrFallingBackToUnboundedQueries() throws Exception {
        assertEquals("CLARIFY", ask("那待发货的呢").path("routeType").asText());
        ask("2026年11月各品类销售额");
        assertEquals("NL2SQL", ask("查看商品库存").path("routeType").asText());
        var noMetric = ask("那10月呢？");
        assertEquals("CLARIFY", noMetric.path("routeType").asText());
        assertEquals("none", noMetric.path("toolName").asText());
    }

    @Test
    void zeroBaseIsNotAPercentageAndNonAdjacentMonthsAreNotMoM() throws Exception {
        ask("2026年9月各品类销售额");
        ask("那11月的呢？");
        assertEquals("CLARIFY", ask("环比增长了多少").path("routeType").asText());
        var result = ask("变化了多少");
        assertEquals("MONTH_COMPARISON", result.path("engineMode").asText());
        assertTrue(result.path("structuredResult").path("percent").isNull());
        assertTrue(result.path("answer").asText().contains("基期为零"));
        assertEquals("CLARIFY", ask("为什么销售额下降了").path("routeType").asText());
    }

    @Test
    void refuseMixedFiltersOrUnknownYearAndKeepLegacyModeStateless() throws Exception {
        ask("2026年11月各品类销售额，包含已删除");
        ask("2026年10月各品类销售额");
        assertEquals("CLARIFY", ask("相差多少").path("routeType").asText());
        assertEquals("CLARIFY", ask("2026年13月订单有多少").path("routeType").asText());
        ask("查订单数量");
        assertEquals("CLARIFY", ask("那10月呢").path("routeType").asText());
        assertEquals("TOOL", ask("换成2026年10月").path("routeType").asText());
        ask("token-m1001", 1001, null, "2026年11月各品类销售额");
        assertEquals("CLARIFY", ask("token-m1001", 1001, null, "那10月呢").path("routeType").asText());
    }

    @Test
    void attributionReconcilesAllProductsIncludingNewAndDisappearingOnes() throws Exception {
        var reply = ask("token-m1001", 1001, null, "为什么11月份销售额比10月份下降了？帮我分析一下。");
        assertEquals("SALES_ATTRIBUTION", reply.path("engineMode").asText(), reply.toString());
        assertTrue(reply.path("success").asBoolean(), reply.toString());
        assertEquals(4, reply.path("toolInvocations").size());
        assertEquals(4, json.readTree(reply.path("toolArgs").asText()).size());
        var report = reply.path("structuredResult");
        assertEquals(-4776, report.at("/change/delta").asInt());
        assertEquals(-52.17, report.at("/change/percent").asDouble());
        assertEquals(5771, report.path("grossDecrease").asInt());
        assertEquals(995, report.path("grossIncrease").asInt());
        assertEquals(5, report.path("productCount").asInt());
        var products = report.path("products");
        assertEquals("通勤耳机", products.at("/0/name").asText());
        assertEquals(50.0, products.at("/0/sharePct").asDouble());
        assertEquals(-2388, products.at("/0/delta").asInt());
        assertEquals(105, products.at("/3/productId").asInt());
        assertEquals(0, products.at("/3/currentQuantity").asInt(-1));
        assertEquals(104, products.at("/4/productId").asInt());
        assertEquals(-20.83, products.at("/4/sharePct").asDouble());
    }

    @Test
    void attributionCanFollowComparisonAndHonorsDeletionFilter() throws Exception {
        ask("2026年11月销售额");
        ask("那10月呢");
        ask("下降了多少");
        var reply = ask("哪些商品贡献了下降？");
        assertEquals(50, reply.at("/structuredResult/products/0/sharePct").asInt());
        assertEquals("CLARIFY", ask("token-group", 1001, id, "为什么下降了").path("routeType").asText());
        assertEquals("CLARIFY", ask("token-group", 1002, id, "为什么下降了").path("routeType").asText());
        var included = ask("2026年11月销售额环比分析，包含已删除订单");
        assertEquals(24278, included.at("/structuredResult/change/currentAmount").asInt());
        assertEquals(108, included.at("/structuredResult/products/0/currentQuantity").asInt());
        assertEquals(15124, ask("变化了多少").at("/structuredResult/delta").asInt());
    }

    @Test
    void attributionHandlesOtherMerchantCrossYearZeroAndUnsupportedScopes() throws Exception {
        var other = ask("token-group", 1002, id, "2026年11月销售额环比分析");
        assertEquals(2, other.at("/structuredResult/productCount").asInt());
        assertEquals(1560, other.at("/structuredResult/change/currentAmount").asInt());
        assertTrue(other.at("/structuredResult/change/percent").isNull());
        assertFalse(other.toString().contains("通勤耳机"));
        var flat = ask("2026年1月销售额环比分析");
        assertEquals("2025-12", flat.at("/structuredResult/change/from").asText());
        assertEquals(0, flat.at("/structuredResult/productCount").asInt(-1));
        for (String q : new String[]{"去年11月销售额为什么下降", "13月和11月销售额归因", "为什么11月实付销售额比10月下降",
                "为什么2026年1月销售额比12月下降", "2026年11月和10月各品类销售额归因",
                "2025年11月和2026年11月销售额环比分析", "11月1日和10月1日销售额归因", "为什么11月销售额下降了"}) {
            var r = ask(q);
            assertEquals("CLARIFY", r.path("routeType").asText(), q);
            assertEquals("none", r.path("toolName").asText());
        }
    }

    @Test
    void invalidSessionIsRejected() throws Exception {
        mvc.perform(post("/api/chatbi/ask").header("Authorization", "Bearer token-m1001")
                .contentType("application/json").content(json.writeValueAsBytes(
                        Map.of("question", "2026年11月订单数", "conversationId", "bad id"))))
                .andExpect(status().isBadRequest());
    }
}
