package com.fitllm.orderagent.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 全系统统一的请求级预算与商户日 Token 成本配额守卫（V8 原则收口版）。
 *
 * 相比 V7 修复的核心安全原则：
 * 1. 【绝不用 LRU 淘汰当日配额账本】：日配额属于按自然日生效的正确性约束，不是性能优化缓存！
 *    - 仅在业务日期（Asia/Shanghai）跨天时清理历史日账本；
 *    - 当日活跃商户数达到容量上限（maxLedgerEntries）时采取 fail-closed（拒绝未建账新商户，抛出 LEDGER_CAPACITY_EXCEEDED），
 *      绝不静默淘汰任何当日已有消耗的商户账本，彻底堵死“LRU 淘汰重置配额”的后门；
 * 2. 【保守预占 + 明确软硬边界 + 超额可观测】：
 *    - 默认单次模型调用预占 4,000 tokens（覆盖 System Prompt + 5 工具 Schema + 多轮工具结果回灌的保守上界，
 *      上线后应结合 LiveLlmBenchmarkTest 实测 P95 Token 校准）；
 *    - 若极端单次实际消耗 > 预占导致当日累计突破上限，立即记录 quotaOvershootEvents / quotaOvershootTokens 告警日志，
 *      后续所有请求即刻硬拦截（明确边界：并发准入硬控制，末笔在途误差受控于 max(0, actual - reserved)）；
 * 3. 【上游缺失 usage 绝不静默记 0】：
 *    - 当兼容接口未返回 usage 字段时，记录 WARN 日志、递增 missingUsageFallbackCount，并按字符保守估算值（或保底 1000 tokens）计费扣减配额。
 */
@Component
public class AgentBudgetGuard {

    private static final Logger log = LoggerFactory.getLogger(AgentBudgetGuard.class);

    /** 统一业务切日时区 */
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private static final int DEFAULT_MAX_ACTIVE_LEDGERS_PER_DAY = 10_000;
    /** 单次模型调用（doChat）的保守安全预占上界（注：DeepSeek 10 题整轮含多轮交互实测上限 3,764 tokens，单次预占取 4,000 偏保守安全侧） */
    public static final long DEFAULT_ESTIMATED_TOKENS_PER_CALL = 4000L;
    /** 上游缺失 usage 字段时的保底扣减估算值 */
    public static final int DEFAULT_MISSING_USAGE_FALLBACK_TOKENS = 1000;

    /** 默认估算单价：输入 2.0 元 / 100 万 Token，输出 8.0 元 / 100 万 Token */
    private static final BigDecimal INPUT_PRICE_PER_MILLION = new BigDecimal("2.00");
    private static final BigDecimal OUTPUT_PRICE_PER_MILLION = new BigDecimal("8.00");
    private static final BigDecimal ONE_MILLION = new BigDecimal("1000000");

    public static final class RequestBudgetContext {
        private final long merchantId;
        private final long startTimeMs;
        private final int maxToolCalls;
        private final long maxWallTimeMs;
        private final AtomicInteger toolCallCount = new AtomicInteger(0);
        private final AtomicInteger inputTokens = new AtomicInteger(0);
        private final AtomicInteger outputTokens = new AtomicInteger(0);
        private volatile BudgetExceededException trippedException;

        RequestBudgetContext(long merchantId, int maxToolCalls, long maxWallTimeMs) {
            this.merchantId = merchantId;
            this.startTimeMs = System.currentTimeMillis();
            this.maxToolCalls = maxToolCalls;
            this.maxWallTimeMs = maxWallTimeMs;
        }

        public long getMerchantId() { return merchantId; }
        public int getToolCallCount() { return toolCallCount.get(); }
        public int getInputTokens() { return inputTokens.get(); }
        public int getOutputTokens() { return outputTokens.get(); }
        public int getTotalTokens() { return inputTokens.get() + outputTokens.get(); }
        public BudgetExceededException getTrippedException() { return trippedException; }
        void trip(BudgetExceededException ex) { this.trippedException = ex; }

        public BigDecimal getEstimatedCostYuan() {
            BigDecimal inCost = BigDecimal.valueOf(inputTokens.get())
                    .multiply(INPUT_PRICE_PER_MILLION)
                    .divide(ONE_MILLION, 6, RoundingMode.HALF_UP);
            BigDecimal outCost = BigDecimal.valueOf(outputTokens.get())
                    .multiply(OUTPUT_PRICE_PER_MILLION)
                    .divide(ONE_MILLION, 6, RoundingMode.HALF_UP);
            return inCost.add(outCost).setScale(6, RoundingMode.HALF_UP);
        }
    }

    /** 单个「商户 + 业务日」的原子记账单元，内部同步保护检查-预占-结算原子性 */
    private static final class DailyLedger {
        private final LocalDate bizDate;
        private long inputTokens;
        private long outputTokens;
        private long reservedTokens;

        DailyLedger(LocalDate bizDate) {
            this.bizDate = bizDate;
        }

        synchronized void reserveOrThrow(long merchantId, long reserveAmount, long maxDailyQuota) {
            long committed = inputTokens + outputTokens;
            long occupied = committed + reservedTokens;
            if (occupied >= maxDailyQuota || occupied + reserveAmount > maxDailyQuota) {
                throw new BudgetExceededException("TOKEN_QUOTA_EXCEEDED",
                        "商户 [" + merchantId + "] 今日 Token 配额不足（已耗 " + committed
                                + " + 在途预占 " + reservedTokens + " + 本次预占 " + reserveAmount
                                + " / 日上限 " + maxDailyQuota + "），请明日再试或联系管理员调整预算");
            }
            reservedTokens += reserveAmount;
        }

        synchronized long settleAndReturnOvershoot(long reservedAmount, long actualIn, long actualOut, long maxDailyQuota) {
            long prevCommitted = inputTokens + outputTokens;
            reservedTokens = Math.max(0L, reservedTokens - Math.max(0L, reservedAmount));
            inputTokens += Math.max(0L, actualIn);
            outputTokens += Math.max(0L, actualOut);
            long newCommitted = inputTokens + outputTokens;
            if (newCommitted > maxDailyQuota) {
                return newCommitted - Math.max(prevCommitted, maxDailyQuota);
            }
            return 0L;
        }

        synchronized void releaseReservation(long reservedAmount) {
            reservedTokens = Math.max(0L, reservedTokens - Math.max(0L, reservedAmount));
        }

        synchronized void recordDirect(long actualIn, long actualOut) {
            inputTokens += Math.max(0L, actualIn);
            outputTokens += Math.max(0L, actualOut);
        }

        synchronized long[] snapshot() {
            return new long[]{inputTokens, outputTokens, reservedTokens};
        }
    }

    private static final ThreadLocal<RequestBudgetContext> REQUEST_CTX = new ThreadLocal<>();

    /**
     * 按日滚动 + 满额 fail-closed 的当日商户账本（绝不使用 LRU 淘汰当日活跃配额）。
     */
    private final ConcurrentHashMap<String, DailyLedger> dailyLedgers = new ConcurrentHashMap<>();
    private final Object ledgerCreateLock = new Object();
    private volatile LocalDate lastSweepDate = currentBizDate();

    private final AtomicLong quotaOvershootEvents = new AtomicLong(0);
    private final AtomicLong quotaOvershootTokens = new AtomicLong(0);
    private final AtomicLong missingUsageFallbackCount = new AtomicLong(0);

    private final int maxToolCallsPerRequest;
    private final long maxRequestTimeMs;
    private final long maxDailyTokensPerMerchant;
    private final int maxLedgerEntries;
    private final long defaultEstimatedTokensPerCall;

    @Autowired
    public AgentBudgetGuard(
            @Value("${ai.budget.max-tool-calls-per-request:5}") int maxToolCallsPerRequest,
            @Value("${ai.budget.max-request-time-ms:15000}") long maxRequestTimeMs,
            @Value("${ai.budget.max-daily-tokens-per-merchant:50000}") long maxDailyTokensPerMerchant,
            @Value("${ai.budget.max-ledger-entries:" + DEFAULT_MAX_ACTIVE_LEDGERS_PER_DAY + "}") int maxLedgerEntries,
            @Value("${ai.budget.estimated-tokens-per-call:" + DEFAULT_ESTIMATED_TOKENS_PER_CALL + "}") long estimatedTokensPerCall) {
        this.maxToolCallsPerRequest = Math.max(1, maxToolCallsPerRequest);
        this.maxRequestTimeMs = Math.max(1000L, maxRequestTimeMs);
        this.maxDailyTokensPerMerchant = Math.max(100L, maxDailyTokensPerMerchant);
        this.maxLedgerEntries = Math.max(2, maxLedgerEntries);
        this.defaultEstimatedTokensPerCall = Math.max(1L, estimatedTokensPerCall);
    }

    /** 兼容三参构造器（供单元测试构建独立预算守卫） */
    public AgentBudgetGuard(int maxToolCallsPerRequest, long maxRequestTimeMs, long maxDailyTokensPerMerchant) {
        this(maxToolCallsPerRequest, maxRequestTimeMs, maxDailyTokensPerMerchant,
                DEFAULT_MAX_ACTIVE_LEDGERS_PER_DAY, DEFAULT_ESTIMATED_TOKENS_PER_CALL);
    }

    public RequestBudgetContext startRequest(long merchantId) {
        RequestBudgetContext ctx = new RequestBudgetContext(merchantId, maxToolCallsPerRequest, maxRequestTimeMs);
        REQUEST_CTX.set(ctx);
        return ctx;
    }

    public RequestBudgetContext currentContext() {
        return REQUEST_CTX.get();
    }

    public void clearRequest() {
        REQUEST_CTX.remove();
    }

    /** 只读预检商户当日配额（包含在途并发预占） */
    public void assertMerchantDailyQuotaAvailable(long merchantId) {
        sweepExpiredDaysIfNeeded();
        DailyLedger ledger = dailyLedgers.get(dailyKey(merchantId));
        if (ledger == null) {
            return;
        }
        long[] snap = ledger.snapshot();
        long occupied = snap[0] + snap[1] + snap[2];
        if (occupied >= maxDailyTokensPerMerchant) {
            throw new BudgetExceededException("TOKEN_QUOTA_EXCEEDED",
                    "商户 [" + merchantId + "] 今日 Token 配额已用尽（已用 " + (snap[0] + snap[1])
                            + "，在途预占 " + snap[2] + " / 上限 " + maxDailyTokensPerMerchant
                            + "），请明日再试或联系管理员调整预算");
        }
    }

    /**
     * 原子检查并预占单次模型调用的 Token 额度，防止高并发请求同时通过检查把配额刷穿。
     * 调用方务必在 finally 中调用 settleTokenUsage / settleWithUsageFallback 或 releaseQuotaReservation。
     */
    public long reserveDailyQuota(long merchantId) {
        return reserveDailyQuota(merchantId, defaultEstimatedTokensPerCall);
    }

    public long reserveDailyQuota(long merchantId, long estimatedTokens) {
        long reserveAmount = Math.max(1L, Math.min(estimatedTokens, maxDailyTokensPerMerchant));
        DailyLedger ledger = getOrCreateLedgerFailClosed(merchantId);
        ledger.reserveOrThrow(merchantId, reserveAmount, maxDailyTokensPerMerchant);
        return reserveAmount;
    }

    /** 结算一次真实模型调用（明确提供了 usage 时调用）：释放预占额度并累加实际消耗，若超限记录审计告警 */
    public void settleTokenUsage(long merchantId, long reservedAmount, int inputTokens, int outputTokens) {
        int safeIn = Math.max(0, inputTokens);
        int safeOut = Math.max(0, outputTokens);
        RequestBudgetContext ctx = REQUEST_CTX.get();
        if (ctx != null) {
            ctx.inputTokens.addAndGet(safeIn);
            ctx.outputTokens.addAndGet(safeOut);
        }
        DailyLedger ledger = getOrCreateLedgerFailClosed(merchantId);
        long overshoot = ledger.settleAndReturnOvershoot(reservedAmount, safeIn, safeOut, maxDailyTokensPerMerchant);
        if (overshoot > 0L) {
            quotaOvershootEvents.incrementAndGet();
            quotaOvershootTokens.addAndGet(overshoot);
            log.warn("Merchant [{}] single in-flight call overshot daily token quota by {} tokens (quota={}, actualCall={})",
                    merchantId, overshoot, maxDailyTokensPerMerchant, safeIn + safeOut);
        }
    }

    /**
     * 结算模型调用并处理上游缺失 usage 字段的场景：
     * - 若上游返回有效 usage，按实耗精准结算；
     * - 若上游省略 usage（null 或双 0），绝不静默记 0，而是记 WARN 日志、递增缺失计数并按保守估算扣减配额！
     */
    public void settleWithUsageFallback(long merchantId, long reservedAmount,
                                        Integer reportedInputTokens, Integer reportedOutputTokens,
                                        int fallbackEstimatedTokens, String providerTag) {
        boolean usagePresent = (reportedInputTokens != null && reportedInputTokens > 0)
                || (reportedOutputTokens != null && reportedOutputTokens > 0);
        if (usagePresent) {
            settleTokenUsage(merchantId, reservedAmount,
                    reportedInputTokens != null ? reportedInputTokens : 0,
                    reportedOutputTokens != null ? reportedOutputTokens : 0);
            return;
        }
        int conservativeFallback = Math.max(1, fallbackEstimatedTokens > 0
                ? fallbackEstimatedTokens : DEFAULT_MISSING_USAGE_FALLBACK_TOKENS);
        missingUsageFallbackCount.incrementAndGet();
        log.warn("Upstream [{}] omitted token usage for merchant [{}]; charging conservative fallback={} tokens instead of 0",
                providerTag, merchantId, conservativeFallback);
        settleTokenUsage(merchantId, reservedAmount, conservativeFallback, 0);
    }

    /** 模型调用异常未产生实耗时，归还预占额度 */
    public void releaseQuotaReservation(long merchantId, long reservedAmount) {
        DailyLedger ledger = dailyLedgers.get(dailyKey(merchantId));
        if (ledger != null) {
            ledger.releaseReservation(reservedAmount);
        }
    }

    /** 若当前请求已触发单请求熔断（如工具调用超步数），直接硬中断后续模型交互，不再浪费 Token */
    public void rethrowIfRequestTripped() {
        AnalysisTrace.checkActive();
        RequestBudgetContext ctx = REQUEST_CTX.get();
        if (ctx != null && ctx.getTrippedException() != null) {
            throw ctx.getTrippedException();
        }
    }

    /** 每次工具被调用前检查单请求步数与耗时预算 */
    public void consumeToolCallBudget(String toolName) {
        AnalysisTrace.checkActive();
        RequestBudgetContext ctx = REQUEST_CTX.get();
        if (ctx == null) {
            return;
        }
        long elapsed = System.currentTimeMillis() - ctx.startTimeMs;
        if (elapsed > ctx.maxWallTimeMs) {
            BudgetExceededException ex = new BudgetExceededException("REQUEST_TIME_BUDGET_EXCEEDED",
                    "单次问数已超过最大耗时预算（" + ctx.maxWallTimeMs + "ms），触发熔断终止后续工具调用：" + toolName);
            ctx.trip(ex);
            throw ex;
        }
        int next = ctx.toolCallCount.incrementAndGet();
        if (next > ctx.maxToolCalls) {
            BudgetExceededException ex = new BudgetExceededException("TOOL_CALL_BUDGET_EXCEEDED",
                    "单次问数工具调用次数超过预算上限（最多 " + ctx.maxToolCalls + " 次），触发熔断防死循环");
            ctx.trip(ex);
            throw ex;
        }
    }

    /** 直接记录真实大模型返回的 Token 消耗（兼容外部直记与测试造数） */
    public void recordTokenUsage(long merchantId, int inputTokens, int outputTokens) {
        int safeIn = Math.max(0, inputTokens);
        int safeOut = Math.max(0, outputTokens);
        RequestBudgetContext ctx = REQUEST_CTX.get();
        if (ctx != null) {
            ctx.inputTokens.addAndGet(safeIn);
            ctx.outputTokens.addAndGet(safeOut);
        }
        DailyLedger ledger = getOrCreateLedgerFailClosed(merchantId);
        ledger.recordDirect(safeIn, safeOut);
    }

    public long getDailyTotalTokens(long merchantId) {
        DailyLedger ledger = dailyLedgers.get(dailyKey(merchantId));
        if (ledger == null) {
            return 0L;
        }
        long[] snap = ledger.snapshot();
        return snap[0] + snap[1];
    }

    public long getDailyReservedTokens(long merchantId) {
        DailyLedger ledger = dailyLedgers.get(dailyKey(merchantId));
        if (ledger == null) {
            return 0L;
        }
        return ledger.snapshot()[2];
    }

    public long getQuotaOvershootEvents() {
        return quotaOvershootEvents.get();
    }

    public long getQuotaOvershootTokens() {
        return quotaOvershootTokens.get();
    }

    public long getMissingUsageFallbackCount() {
        return missingUsageFallbackCount.get();
    }

    public Map<String, Object> getMerchantUsageSnapshot(long merchantId) {
        sweepExpiredDaysIfNeeded();
        DailyLedger ledger = dailyLedgers.get(dailyKey(merchantId));
        long[] snap = ledger == null ? new long[]{0L, 0L, 0L} : ledger.snapshot();
        long in = snap[0];
        long out = snap[1];
        long reserved = snap[2];
        long total = in + out;
        BigDecimal cost = BigDecimal.valueOf(in).multiply(INPUT_PRICE_PER_MILLION)
                .add(BigDecimal.valueOf(out).multiply(OUTPUT_PRICE_PER_MILLION))
                .divide(ONE_MILLION, 6, RoundingMode.HALF_UP);

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("merchantId", merchantId);
        map.put("date", currentBizDate().toString());
        map.put("timezone", BUSINESS_ZONE.getId());
        map.put("dailyInputTokens", in);
        map.put("dailyOutputTokens", out);
        map.put("dailyTotalTokens", total);
        map.put("inFlightReservedTokens", reserved);
        map.put("defaultReservePerCall", defaultEstimatedTokensPerCall);
        map.put("dailyTokenQuota", maxDailyTokensPerMerchant);
        map.put("remainingTokens", Math.max(0L, maxDailyTokensPerMerchant - total - reserved));
        map.put("estimatedDailyCostYuan", cost);
        map.put("maxToolCallsPerRequest", maxToolCallsPerRequest);
        map.put("maxRequestTimeMs", maxRequestTimeMs);
        map.put("ledgerEntries", dailyLedgers.size());
        map.put("maxLedgerEntries", maxLedgerEntries);
        map.put("evictionPolicy", "DATE_ROLLOVER_FAIL_CLOSED_NO_LRU");
        map.put("quotaOvershootEvents", quotaOvershootEvents.get());
        map.put("quotaOvershootTokens", quotaOvershootTokens.get());
        map.put("missingUsageFallbackCount", missingUsageFallbackCount.get());
        map.put("scope", "SINGLE_JVM_IN_MEMORY");
        return map;
    }

    /** 供自动化测试重置指定商户配额 */
    public void resetMerchantDailyUsage(long merchantId) {
        dailyLedgers.remove(dailyKey(merchantId));
    }

    /** 供自动化测试显式触发过期日账本清理 */
    public int evictExpiredDays(LocalDate activeBizDate) {
        int removed = 0;
        for (Map.Entry<String, DailyLedger> e : dailyLedgers.entrySet()) {
            if (!activeBizDate.equals(e.getValue().bizDate)) {
                if (dailyLedgers.remove(e.getKey(), e.getValue())) {
                    removed++;
                }
            }
        }
        return removed;
    }

    public long getMaxDailyTokensPerMerchant() {
        return maxDailyTokensPerMerchant;
    }

    public int getMaxToolCallsPerRequest() {
        return maxToolCallsPerRequest;
    }

    public long getDefaultEstimatedTokensPerCall() {
        return defaultEstimatedTokensPerCall;
    }

    public int ledgerSize() {
        return dailyLedgers.size();
    }

    public int maxLedgerEntries() {
        return maxLedgerEntries;
    }

    private DailyLedger getOrCreateLedgerFailClosed(long merchantId) {
        sweepExpiredDaysIfNeeded();
        LocalDate today = currentBizDate();
        String key = merchantId + ":" + today;
        DailyLedger existing = dailyLedgers.get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (ledgerCreateLock) {
            DailyLedger doubleCheck = dailyLedgers.get(key);
            if (doubleCheck != null) {
                return doubleCheck;
            }
            // 先清理历史日账本，绝不淘汰当日活跃商户账本！
            evictExpiredDays(today);
            if (dailyLedgers.size() >= maxLedgerEntries) {
                throw new BudgetExceededException("LEDGER_CAPACITY_EXCEEDED",
                        "当日活跃配额账本已达内存容量上限（" + maxLedgerEntries
                                + "），为防止淘汰已有商户配额导致绕过，触发 fail-closed 拒绝新商户接入");
            }
            DailyLedger created = new DailyLedger(today);
            dailyLedgers.put(key, created);
            return created;
        }
    }

    private void sweepExpiredDaysIfNeeded() {
        LocalDate today = currentBizDate();
        if (!today.equals(lastSweepDate)) {
            synchronized (ledgerCreateLock) {
                if (!today.equals(lastSweepDate)) {
                    evictExpiredDays(today);
                    lastSweepDate = today;
                }
            }
        }
    }

    private LocalDate currentBizDate() {
        return LocalDate.now(BUSINESS_ZONE);
    }

    private String dailyKey(long merchantId) {
        return merchantId + ":" + currentBizDate();
    }
}
