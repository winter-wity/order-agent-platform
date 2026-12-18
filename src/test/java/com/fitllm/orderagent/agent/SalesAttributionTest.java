package com.fitllm.orderagent.agent;

import com.fitllm.orderagent.domain.vo.CategorySalesResult;
import com.fitllm.orderagent.domain.vo.ChatBiResponse;
import com.fitllm.orderagent.domain.vo.TopProductStatItem;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.service.OrderStatsService;
import com.fitllm.orderagent.service.ToolCallLogService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SalesAttributionTest {
    private final OrderStatsService db = mock(OrderStatsService.class);
    private final ToolCallLogService logs = mock(ToolCallLogService.class);
    private final YearMonth oct = YearMonth.of(2026, 10);
    private final YearMonth nov = oct.plusMonths(1);

    @BeforeEach
    void setup() {
        MerchantContextHolder.setContext(1001, "test");
        when(db.getCategorySales(any())).thenReturn(summary(10, 1), summary(5, 1));
        when(db.getMonthlyProductSales(oct, true)).thenReturn(List.of(item(1, 10)));
        when(db.getMonthlyProductSales(nov, true)).thenReturn(List.of(item(1, 5)));
    }

    @AfterEach
    void cleanUp() {
        MerchantContextHolder.clear();
    }

    private ChatBiResponse openDiagnostic() {
        var guard=new AgentBudgetGuard(5,15000,50000);
        var agent=new ChatBiAgentService(new OrderAnalyticsTools(db,null,guard),null,logs,guard,false,"","","",5);
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        agent.configureSalesPlanner((m,d)->{
            var msg=json.createObjectNode().put("role","assistant");
            msg.putArray("tool_calls").addObject().put("id","1").putObject("function")
                    .put("name","explain_sales").put("arguments","{\"from\":\"2026-10\",\"to\":\"2026-11\",\"excludeDeleted\":true}");
            return msg;
        },json,true);
        return new ChatBiConversationService(agent,json,10,60000).ask("诊断2026年11月销售额环比",null);
    }

    @Test void exhaustedDetailReadFallsBackWithoutRepeatingSummary() {
        when(db.getMonthlyProductSales(oct,true)).thenThrow(new QueryTimeoutException("timeout"));
        var r=openDiagnostic();
        assertTrue(r.isSuccess(),r::getAnswer);
        assertEquals("FALLBACK_QUANTITY_MIX",r.getEngineMode());
        assertEquals(4,r.getAttemptCount());
        verify(db,times(2)).getCategorySales(any());
        verify(db,times(2)).getMonthlyProductSales(oct,true);
        verify(db,never()).getMonthlyProductSales(nov,true);
    }

    @Test void mismatchedDetailMayNeverFallBack() {
        when(db.getMonthlyProductSales(oct,true)).thenReturn(List.of(item(1,11)));
        var r=openDiagnostic();
        assertFalse(r.isSuccess());
        assertNull(r.getStructuredResult());
        assertNull(r.getTableRows());
        assertEquals("ANALYSIS_INCOMPLETE",r.getRouteType());
    }

    private ChatBiResponse run(int maxCalls) {
        var guard = new AgentBudgetGuard(maxCalls, 15000, 50000);
        var tools = new OrderAnalyticsTools(db, null, guard);
        var agent = new ChatBiAgentService(tools, null, logs, guard, false, "", "", "", 5);
        String text = "2026年11月销售额环比分析";
        var plan = SalesAnalysisRequest.parse(text, null, null);
        var reply = agent.explainSales(text, plan.earlier(), plan.later());
        assertNull(guard.currentContext());
        assertTrue(ToolInvocationRecorder.snapshot().isEmpty());
        verify(logs).record(argThat(log -> log.getTraceId().equals(reply.getTraceId())
                && log.getAttemptCount() == reply.getAttemptCount()));
        return reply;
    }

    @Test
    void onlyOneRetryIsAllowedAcrossTheWholeRequest() {
        when(db.getMonthlyProductSales(oct, true)).thenThrow(new QueryTimeoutException("timeout"))
                .thenReturn(List.of(item(1, 10)));
        when(db.getMonthlyProductSales(nov, true)).thenThrow(new QueryTimeoutException("timeout"));
        var result = run(5);
        assertFalse(result.isSuccess());
        assertEquals(5, result.getAttemptCount());
        assertNull(result.getStructuredResult());
        verify(db, times(1)).getMonthlyProductSales(nov, true);
    }

    @Test
    void transientReadCanRecoverWithAuditedRetry() {
        when(db.getMonthlyProductSales(nov, true)).thenThrow(new QueryTimeoutException("timeout"))
                .thenReturn(List.of(item(1, 5)));
        var result = run(5);
        assertTrue(result.isSuccess());
        assertEquals(5, result.getAttemptCount());
        assertFalse(result.getToolInvocations().get(3).success());
        assertTrue(result.getToolInvocations().get(4).success());
    }

    @Test
    void permanentReadFailureDoesNotRetryOrExposeDbErrors() {
        when(db.getMonthlyProductSales(oct, true)).thenThrow(new DataAccessResourceFailureException("db-details"));
        var result = run(5);
        assertFalse(result.isSuccess());
        assertEquals(3, result.getAttemptCount());
        assertFalse(result.getAnswer().contains("db-details"));
        assertFalse(result.getToolInvocations().toString().contains("db-details"));
        assertNull(result.getTableRows());
    }

    @Test
    void stopOnBudgetAndNeverPresentPartialResults() {
        var result = run(3);
        assertEquals("BUDGET_EXCEEDED", result.getRouteType());
        assertEquals(3, result.getAttemptCount());
        assertNull(result.getStructuredResult());
        verify(db, never()).getMonthlyProductSales(nov, true);
    }

    @Test
    void equalDifferencesCannotConcealStaleMonthlyTotals() {
        when(db.getMonthlyProductSales(oct, true)).thenReturn(List.of(item(1, 11)));
        when(db.getMonthlyProductSales(nov, true)).thenReturn(List.of(item(1, 6)));
        var result = run(5);
        assertEquals("ANALYSIS_INCOMPLETE", result.getRouteType());
        assertTrue(result.getSecurityAuditNote().contains("TOTAL_MISMATCH"));
        assertNull(result.getStructuredResult());
        assertNull(result.getTableRows());
        assertFalse(result.getAnswer().contains("%"));
    }

    @Test
    void matchingAmountsDoNotHideQuantityMismatch() {
        when(db.getMonthlyProductSales(nov, true)).thenReturn(List.of(item(1, 3), item(2, 2)));
        assertEquals("ANALYSIS_INCOMPLETE", run(5).getRouteType());
    }

    @Test
    void excessiveProductCountNeverUsesAPartialRanking() {
        when(db.getMonthlyProductSales(oct, true)).thenReturn(
                Collections.nCopies(OrderStatsService.MAX_ANALYSIS_PRODUCTS + 1, item(1, 10)));
        var result = run(5);
        assertFalse(result.isSuccess());
        assertTrue(result.getSecurityAuditNote().contains("TOO_MANY_PRODUCTS"));
    }

    @Test
    void zeroNetAndMoreThanTwentyProductsPreserveTheRemainder() {
        when(db.getCategorySales(any())).thenReturn(summary(22, 22), summary(22, 1));
        when(db.getMonthlyProductSales(oct, true)).thenReturn(
                IntStream.rangeClosed(1, 22).mapToObj(i -> item(i, 1)).toList());
        when(db.getMonthlyProductSales(nov, true)).thenReturn(List.of(item(23, 22)));
        var report = (SalesAttribution.Report) run(5).getStructuredResult();
        assertEquals(23, report.productCount());
        assertEquals(21, report.products().size());
        assertNull(report.products().get(20).productId());
        assertEquals(20, report.products().get(20).delta().intValueExact());
        assertTrue(report.products().stream().allMatch(p -> p.sharePct() == null));
        assertEquals(0, report.products().stream().mapToInt(p -> p.delta().intValueExact()).sum());
    }

    private static CategorySalesResult summary(int amount, int quantity) {
        var result = new CategorySalesResult();
        result.setTotalQuantity(quantity);
        result.setTotalSalesAmount(BigDecimal.valueOf(amount));
        return result;
    }

    private static TopProductStatItem item(long id, int amount) {
        var item = new TopProductStatItem();
        item.setProductId(id);
        item.setTotalSalesAmount(BigDecimal.valueOf(amount));
        item.setTotalQuantity(1);
        return item;
    }
}
