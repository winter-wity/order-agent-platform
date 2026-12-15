package com.fitllm.orderagent.hardening;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitllm.orderagent.agent.AgentBudgetGuard;
import com.fitllm.orderagent.agent.BudgetExceededException;
import com.fitllm.orderagent.agent.OpenAiToolChatClient;
import com.fitllm.orderagent.agent.OrderAnalyticsTools;
import com.fitllm.orderagent.cache.StatsCacheService;
import com.fitllm.orderagent.common.BoundedTtlMap;
import com.fitllm.orderagent.security.AuthTokenService;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.security.UnauthorizedException;
import com.fitllm.orderagent.service.OrderWriteService;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V7/V8 架构原则与工程质量终验测试（零 Thread.sleep 竞态、零绕过 MVC 自证）：
 * 1. 基准定义完整性：10 题基准集均声明结构化断言字段且 expectedTool 与 OrderAnalyticsTools 真实 @Tool 严格对齐；
 * 2. 区分“性能缓存(LRU+TTL)”与“正确性配额账本(按日清理+满额 fail-closed，绝不 LRU 重置当日配额)”；
 * 3. 纯 CountDownLatch 同步验证原子并发预占（无 sleep 竞态）+ 单笔超额告警记录；
 * 4. 纯 CountDownLatch 同步验证 Per-Key CompletableFuture SingleFlight 真并行与同键合并；
 * 5. 第二条 Agent 链路统一计量：含标准 usage 精准记账、缺失 usage 保守估算兜底（绝不静默记 0）、超额 429 拦截；
 * 6. 写链路强校验：65 字符用户名返回 400、强类型 ProductSnapshot + useGeneratedKeys 直接回填主键；
 * 7. 深分页统一治理（MAX_OFFSET=1000）与 /h2-console 彻底关闭（404）。
 */
@SpringBootTest
@AutoConfigureMockMvc
class V7ArchitectureHardeningTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StatsCacheService statsCacheService;

    @Autowired
    private AgentBudgetGuard agentBudgetGuard;

    @Autowired
    private OpenAiToolChatClient openAiToolChatClient;

    @Autowired
    private com.fitllm.orderagent.agent.ChatBiAgentService chatBiAgentService;

    @Autowired
    private OrderWriteService orderWriteService;

    @Autowired
    private DataSource primaryDataSource;

    @AfterEach
    void tearDown() {
        MerchantContextHolder.clear();
        agentBudgetGuard.resetMerchantDailyUsage(1001L);
        agentBudgetGuard.resetMerchantDailyUsage(1002L);
    }

    @Test
    @DisplayName("原则-1：10 题基准集全部声明结构化预期字段，且所有 expectedTool 均为真实 @Tool 方法")
    void shouldValidateStructuredBenchmarkSchemaAgainstRealTools() throws Exception {
        ClassPathResource benchmark = new ClassPathResource("eval/llm_10case_benchmark.json");
        assertTrue(benchmark.exists());

        Set<String> realTools = new HashSet<>();
        for (Method m : OrderAnalyticsTools.class.getDeclaredMethods()) {
            if (m.isAnnotationPresent(Tool.class)) {
                realTools.add(m.getName());
            }
        }
        assertFalse(realTools.isEmpty());

        JsonNode root = objectMapper.readTree(benchmark.getInputStream());
        assertEquals(10, root.size());
        for (JsonNode item : root) {
            String expectedTool = item.path("expectedTool").asText();
            if (!"none".equals(expectedTool) && !"BLOCKED_OR_NONE".equals(expectedTool)) {
                assertTrue(realTools.contains(expectedTool),
                        "基准题 " + item.path("id").asText() + " 的 expectedTool=" + expectedTool
                                + " 不存在于 OrderAnalyticsTools 中！实际工具：" + realTools);
            }
            assertFalse(item.path("expectedResultType").asText().isBlank(),
                    "基准题 " + item.path("id").asText() + " 必须声明结构化 expectedResultType");
            assertTrue(item.path("expectedData").isObject() && !item.path("expectedData").isEmpty(),
                    "基准题 " + item.path("id").asText() + " 必须声明非空结构化 expectedData");
        }
    }

    @Test
    @DisplayName("原则-2：会话缓存用 LRU+TTL，配额账本绝不 LRU 淘汰当日配额（满额 fail-closed + 跨天清理）")
    void shouldSeparateCacheLruFromFailClosedQuotaLedger() throws Exception {
        // 1. BoundedTtlMap 适用于缓存/会话（LRU 淘汰 + TTL 过期）
        BoundedTtlMap<String, String> map = new BoundedTtlMap<>(3);
        map.put("k1", "v1", 5_000L);
        map.put("k2", "v2", 5_000L);
        map.put("k3", "v3", 5_000L);
        assertEquals("v1", map.get("k1")); // 刷新 k1 活跃度
        map.put("k4", "v4", 5_000L);       // 淘汰最久未用的 k2
        assertEquals(3, map.size());
        assertNull(map.get("k2"));
        assertEquals("v1", map.get("k1"));
        assertTrue(map.getEvictionCount() >= 1);

        // 2. AuthTokenService 会话表有界 + 过期失效
        AuthTokenService boundedAuth = new AuthTokenService(true, 5, 100L);
        for (int i = 0; i < 8; i++) {
            boundedAuth.issueDemoToken("merchant_1001", "demo1001");
        }
        assertTrue(boundedAuth.activeTokenCount() <= 5, "活跃令牌数不应超过上限 5");

        // 3. AgentBudgetGuard 日配额账本绝不能用 LRU 淘汰当日活跃商户（防止配额归零后门！）
        AgentBudgetGuard failClosedGuard = new AgentBudgetGuard(5, 15000L, 50000L, 3, 4000L);
        failClosedGuard.recordTokenUsage(1001L, 49000, 0);
        failClosedGuard.recordTokenUsage(1002L, 1000, 0);
        failClosedGuard.recordTokenUsage(1003L, 1000, 0);
        assertEquals(3, failClosedGuard.ledgerSize());

        // 第 4 个新商户到来：必须 fail-closed 拒绝，绝不能把 1001 的 49000 消耗 LRU 淘汰归零！
        BudgetExceededException capEx = assertThrows(BudgetExceededException.class,
                () -> failClosedGuard.reserveDailyQuota(1004L));
        assertEquals("LEDGER_CAPACITY_EXCEEDED", capEx.getBudgetCode());
        assertEquals(49000L, failClosedGuard.getDailyTotalTokens(1001L),
                "已有商户 1001 的当日配额消耗绝不能因新商户接入被淘汰清零");

        // 跨天后显式清理历史账本，释放内存不 OOM
        int swept = failClosedGuard.evictExpiredDays(LocalDate.now(AgentBudgetGuard.BUSINESS_ZONE).plusDays(1));
        assertEquals(3, swept);
        assertEquals(0, failClosedGuard.ledgerSize());

        Map<String, Object> snap = failClosedGuard.getMerchantUsageSnapshot(1001L);
        assertEquals("Asia/Shanghai", snap.get("timezone"));
        assertEquals("DATE_ROLLOVER_FAIL_CLOSED_NO_LRU", snap.get("evictionPolicy"));
        assertEquals(AgentBudgetGuard.DEFAULT_ESTIMATED_TOKENS_PER_CALL, agentBudgetGuard.getDefaultEstimatedTokensPerCall());
    }

    @Test
    @DisplayName("原则-3：纯 Latch 同步验证原子并发预占防刷穿 + 末笔超额审计告警（零 Thread.sleep）")
    void shouldPreventConcurrentQuotaOverrunAndRecordOvershootDeterministically() throws Exception {
        AgentBudgetGuard guard = new AgentBudgetGuard(5, 15000L, 1000L, 100, 300L);
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch winnersReserved = new CountDownLatch(3);
        CountDownLatch losersRejected = new CountDownLatch(7);
        CountDownLatch releaseWinners = new CountDownLatch(1);
        AtomicInteger reservedSuccess = new AtomicInteger(0);
        AtomicInteger quotaRejected = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                try {
                    startGate.await();
                    long reserved = guard.reserveDailyQuota(1001L);
                    reservedSuccess.incrementAndGet();
                    winnersReserved.countDown();
                    assertTrue(releaseWinners.await(5, TimeUnit.SECONDS));
                    // 故意模拟单笔实耗 400 > 预占 300，3 笔合计 1200 > 1000，验证超额告警可观测
                    guard.settleTokenUsage(1001L, reserved, 300, 100);
                } catch (BudgetExceededException ex) {
                    assertEquals("TOKEN_QUOTA_EXCEEDED", ex.getBudgetCode());
                    quotaRejected.incrementAndGet();
                    losersRejected.countDown();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }));
        }

        startGate.countDown();
        assertTrue(winnersReserved.await(5, TimeUnit.SECONDS), "应有 3 笔并发成功预占");
        assertTrue(losersRejected.await(5, TimeUnit.SECONDS), "其余 7 笔并发应立刻被原子预占拦截");
        assertEquals(900L, guard.getDailyReservedTokens(1001L), "在途阶段预占额必须精确为 900");

        releaseWinners.countDown();
        for (Future<?> f : futures) {
            f.get(5, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(3, reservedSuccess.get());
        assertEquals(7, quotaRejected.get());
        assertEquals(0L, guard.getDailyReservedTokens(1001L));
        assertEquals(1200L, guard.getDailyTotalTokens(1001L));
        assertTrue(guard.getQuotaOvershootEvents() >= 1L, "实际消耗突破日上限必须产生超额审计告警计数");
        assertEquals(200L, guard.getQuotaOvershootTokens(), "总超额量应精确记录为 200 tokens");
        // 后续任何新请求立即硬拦截
        assertThrows(BudgetExceededException.class, () -> guard.reserveDailyQuota(1001L));
    }

    @Test
    @DisplayName("原则-4：纯 Latch 同步验证 Per-Key CompletableFuture SingleFlight 真并行与同键合并（零 Thread.sleep）")
    void shouldExecuteDifferentSlowKeysConcurrentlyWithPerKeySingleFlight() throws Exception {
        statsCacheService.clearAll();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch keyAEntered = new CountDownLatch(1);
        CountDownLatch bothKeysEntered = new CountDownLatch(2);
        CountDownLatch releaseKeyA = new CountDownLatch(1);
        AtomicInteger keyALoads = new AtomicInteger(0);
        AtomicInteger keyBLoads = new AtomicInteger(0);

        Future<StatsCacheService.CacheFetchResult<String>> fA1 = pool.submit(() ->
                statsCacheService.getOrLoad("stats:m:1001:parallel-A", () -> {
                    keyALoads.incrementAndGet();
                    keyAEntered.countDown();
                    bothKeysEntered.countDown();
                    try {
                        assertTrue(bothKeysEntered.await(5, TimeUnit.SECONDS),
                                "不同 Key 不应被锁串行阻塞，必须同时进入 dbLoader");
                        assertTrue(releaseKeyA.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return "RES_A";
                }, false));

        Future<StatsCacheService.CacheFetchResult<String>> fB = pool.submit(() ->
                statsCacheService.getOrLoad("stats:m:1001:parallel-B", () -> {
                    keyBLoads.incrementAndGet();
                    bothKeysEntered.countDown();
                    try {
                        assertTrue(bothKeysEntered.await(5, TimeUnit.SECONDS),
                                "不同 Key 不应被锁串行阻塞，必须同时进入 dbLoader");
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return "RES_B";
                }, false));

        // 确定性等待 Key A 进入回源后再发同 Key 并发请求（零 sleep）
        assertTrue(keyAEntered.await(5, TimeUnit.SECONDS));
        assertTrue(bothKeysEntered.await(5, TimeUnit.SECONDS));
        assertEquals("RES_B", fB.get(5, TimeUnit.SECONDS).value(), "Key B 必须在 Key A 尚未释放前就独立完成！");

        Future<StatsCacheService.CacheFetchResult<String>> fA2 = pool.submit(() ->
                statsCacheService.getOrLoad("stats:m:1001:parallel-A", () -> {
                    keyALoads.incrementAndGet();
                    return "SHOULD_NOT_LOAD";
                }, false));

        // 放行 Key A，Follower fA2 自动共享结果
        releaseKeyA.countDown();
        assertEquals("RES_A", fA1.get(5, TimeUnit.SECONDS).value());
        StatsCacheService.CacheFetchResult<String> rA2 = fA2.get(5, TimeUnit.SECONDS);
        assertEquals("RES_A", rA2.value());
        assertTrue(rA2.cacheHit());
        pool.shutdown();

        assertEquals(1, keyALoads.get());
        assertEquals(1, keyBLoads.get());
        assertEquals(0, statsCacheService.getInFlightCount());
    }

    @Test
    @DisplayName("原则-5：OpenAiToolChatClient 精准落账 + 缺失 usage 时保守估算扣减（绝不静默记 0）+ 超额 429 拦截")
    void shouldMeterUsageAndFallbackWhenUsageOmittedAndBlockOnQuota() throws Exception {
        // 1. 有 usage：精准按实耗结算
        agentBudgetGuard.resetMerchantDailyUsage(1001L);
        long reserved1 = agentBudgetGuard.reserveDailyQuota(1001L);
        JsonNode withUsage = objectMapper.readTree("""
                {
                  "choices": [{"message": {"role": "assistant", "content": "分析完成"}}],
                  "usage": {"prompt_tokens": 120, "completion_tokens": 45, "total_tokens": 165}
                }
                """);
        ObjectNode msg1 = openAiToolChatClient.parseAndMeterResponse(1001L, reserved1, withUsage);
        assertEquals("分析完成", msg1.path("content").asText());
        assertEquals(165L, agentBudgetGuard.getDailyTotalTokens(1001L));

        // 2. 缺失 usage：绝不静默记 0，必须触发保守估算兜底并递增 missingUsageFallbackCount
        long beforeFallbacks = agentBudgetGuard.getMissingUsageFallbackCount();
        long reserved2 = agentBudgetGuard.reserveDailyQuota(1001L);
        JsonNode withoutUsage = objectMapper.readTree("""
                {
                  "choices": [{"message": {"role": "assistant", "content": "上游省略了 usage 字段的答复"}}]
                }
                """);
        openAiToolChatClient.parseAndMeterResponse(1001L, reserved2, withoutUsage);
        assertEquals(beforeFallbacks + 1, agentBudgetGuard.getMissingUsageFallbackCount());
        assertTrue(agentBudgetGuard.getDailyTotalTokens(1001L) >= 165L + AgentBudgetGuard.DEFAULT_MISSING_USAGE_FALLBACK_TOKENS,
                "上游缺失 usage 时必须按保守估算扣减配额，绝不能记 0 绕过预算");
        assertEquals(0L, agentBudgetGuard.getDailyReservedTokens(1001L));

        // 3. 将商户 1002 当日配额刷满，调用 /api/agent/ask 必须返回 429
        agentBudgetGuard.recordTokenUsage(1002L, 50000, 0);
        mockMvc.perform(post("/api/agent/ask")
                        .header("Authorization", "Bearer token-m1002")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"查一下11月销量下降的商品\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("TOKEN_QUOTA_EXCEEDED")));
    }

    @Test
    @DisplayName("原则-6：用户名超长返回 400 + 强类型 ProductSnapshot 与 useGeneratedKeys 写链路闭环")
    void shouldValidateUsernameLengthAndCreateOrderWithGeneratedKey() throws Exception {
        String longName = "u".repeat(65);
        mockMvc.perform(post("/api/orders/create")
                        .header("Authorization", "Bearer token-m1001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotencyKey\":\"v8-len-check\",\"productId\":101,\"quantity\":1,\"memberUsername\":\"" + longName + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        MerchantContextHolder.setContext(1001L, "m1001");
        String idemKey = "v8-genkey-" + System.nanoTime();
        OrderWriteService.CreateOrderResult created = orderWriteService.createOrder(
                new OrderWriteService.CreateOrderCommand(idemKey, 101L, 1, "v8_buyer", LocalDateTime.of(2026, 12, 1, 10, 0)));
        try {
            assertTrue(created.orderId() > 0, "useGeneratedKeys 应直接回填正数主键");
            assertFalse(created.idempotentReplay());
        } finally {
            JdbcTemplate writeJdbc = new JdbcTemplate(primaryDataSource);
            writeJdbc.update("DELETE FROM oms_order_item WHERE order_id = ?", created.orderId());
            writeJdbc.update("DELETE FROM oms_order WHERE id = ?", created.orderId());
            writeJdbc.update("UPDATE pms_product SET stock = stock + 1 WHERE merchant_id = 1001 AND id = 101");
            statsCacheService.clearAll();
        }
    }

    @Test
    @DisplayName("原则-7：/api/orders/list 分页与 MAX_OFFSET=1000 深分页上限统一，且 /h2-console 返回 404")
    void shouldEnforcePaginationDeepOffsetCapAndDisableH2Console() throws Exception {
        String p1Json = mockMvc.perform(get("/api/orders/list")
                        .header("Authorization", "Bearer token-m1001")
                        .param("page", "1")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andReturn().getResponse().getContentAsString();

        String p2Json = mockMvc.perform(get("/api/orders/list")
                        .header("Authorization", "Bearer token-m1001")
                        .param("page", "2")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andReturn().getResponse().getContentAsString();

        long p1FirstId = objectMapper.readTree(p1Json).path("data").get(0).path("id").asLong();
        long p2FirstId = objectMapper.readTree(p2Json).path("data").get(0).path("id").asLong();
        assertNotEquals(p1FirstId, p2FirstId);

        // size > 100 返回 400
        mockMvc.perform(get("/api/orders/list")
                        .header("Authorization", "Bearer token-m1001")
                        .param("page", "1")
                        .param("size", "500"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        // 深分页 offset = (52 - 1) * 20 = 1020 > MAX_LIST_OFFSET(1000) 返回 400（与 SqlSecurityGuard 标准统一）
        mockMvc.perform(get("/api/orders/list")
                        .header("Authorization", "Bearer token-m1001")
                        .param("page", "52")
                        .param("size", "20"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("深分页超限")));

        // H2 Console 已禁用，返回真实 404
        mockMvc.perform(get("/h2-console"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("原则-8：协议层剥离工具参数中的显式 null，免疫 LangChain4j 1.0.0-beta1 DefaultToolExecutor NPE（B07 真实 Badcase 回归）")
    void shouldStripExplicitNullToolArgumentsToPreventLangChain4jNpe() {
        MerchantContextHolder.setContext(1001L, "m1001");
        dev.langchain4j.agent.tool.ToolExecutionRequest reqWithNullStatus =
                dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                        .id("b07-null-status")
                        .name("dailyOrderTrend")
                        .arguments("{\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\",\"status\":null,\"excludeDeleted\":true}")
                        .build();
        dev.langchain4j.model.chat.ChatLanguageModel stubReturningNullArg = new dev.langchain4j.model.chat.ChatLanguageModel() {
            private int step = 0;

            @Override
            public dev.langchain4j.model.chat.response.ChatResponse doChat(dev.langchain4j.model.chat.request.ChatRequest req) {
                if (step++ == 0) {
                    return dev.langchain4j.model.chat.response.ChatResponse.builder()
                            .aiMessage(dev.langchain4j.data.message.AiMessage.from(reqWithNullStatus))
                            .tokenUsage(new dev.langchain4j.model.output.TokenUsage(800, 50))
                            .build();
                }
                return dev.langchain4j.model.chat.response.ChatResponse.builder()
                        .aiMessage(dev.langchain4j.data.message.AiMessage.from("11 月共有 5 天产生订单，合计 5 笔。"))
                        .tokenUsage(new dev.langchain4j.model.output.TokenUsage(1200, 80))
                        .build();
            }

            @Override
            @SuppressWarnings("deprecation")
            public dev.langchain4j.model.output.Response<dev.langchain4j.data.message.AiMessage> generate(
                    List<dev.langchain4j.data.message.ChatMessage> messages) {
                throw new UnsupportedOperationException();
            }
        };

        com.fitllm.orderagent.domain.vo.ChatBiResponse resp =
                chatBiAgentService.askWithChatModel("按自然日把 2026 年 11 月的下单趋势列出来", stubReturningNullArg);
        assertTrue(resp.isSuccess(), "显式 status:null 不应触发 DefaultToolExecutor NPE，实际=" + resp.getAnswer());
        assertEquals("LLM_TOOL_CALLED", resp.getRouteType());
        assertEquals("dailyOrderTrend", resp.getToolName());
        assertInstanceOf(List.class, resp.getStructuredResult());
        assertEquals(5, ((List<?>) resp.getStructuredResult()).size());
    }
}
