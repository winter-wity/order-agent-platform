package com.fitllm.orderagent.service;

import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.security.SqlSecurityException;
import com.fitllm.orderagent.security.SqlSecurityGuard;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 受控只读 SQL 执行 + 规则列名纠错重试 + EXPLAIN 诊断服务（V4 独立只读数据源版）。
 *
 * 纵深防御三层护栏：
 * 1. 应用层 AST 守卫（SqlSecurityGuard）：仅允许单条 SELECT、白名单表、递归注入租户与删除口径、LIMIT 限流；
 * 2. 独立只读连接池（nl2sqlReadOnlyJdbcTemplate）：使用最小权限数据库账号 nl2sql_reader，
 *    数据库内核层直接拒绝任何 DML/DDL 及非白名单表（如审计表）访问；
 * 3. QueryTimeout (3s) + MaxRows (100) 防止慢 SQL 拖垮数据库或大结果集打爆 JVM 内存。
 */
@Service
public class SafeSqlQueryService {

    /** 常见幻觉列名 -> 真实表列名映射表（诚实命名为：规则列名纠错重试） */
    private static final Map<String, String> RULE_COLUMN_FIXES = Map.of(
            "product_name", "name",
            "actual_amount", "pay_amount",
            "order_time", "create_time",
            "buyer_name", "member_username"
    );

    private final SqlSecurityGuard sqlSecurityGuard;
    private final JdbcTemplate readOnlyJdbcTemplate;
    private final int maxRetryAttempts;

    public SafeSqlQueryService(
            SqlSecurityGuard sqlSecurityGuard,
            @Qualifier("nl2sqlReadOnlyJdbcTemplate") JdbcTemplate readOnlyJdbcTemplate,
            @Value("${ai.sql-guard.max-retry-attempts:3}") int maxRetryAttempts) {
        this.sqlSecurityGuard = sqlSecurityGuard;
        this.readOnlyJdbcTemplate = readOnlyJdbcTemplate;
        this.maxRetryAttempts = Math.max(1, maxRetryAttempts);
    }

    public record SafeSqlExecutionResult(
            String rewrittenSql,
            List<Map<String, Object>> rows,
            int attemptCount,
            String retryStrategy,
            List<String> correctionNotes) {}

    public SafeSqlExecutionResult executeSafeSql(String candidateSql) {
        long merchantId = MerchantContextHolder.getMerchantId();
        String currentSql = candidateSql;
        List<String> notes = new ArrayList<>();

        for (int attempt = 1; attempt <= maxRetryAttempts; attempt++) {
            // 安全违规立刻阻断，绝不重试
            String safeSql = sqlSecurityGuard.validateAndRewrite(currentSql, merchantId);
            try {
                List<Map<String, Object>> rows = readOnlyJdbcTemplate.queryForList(safeSql);
                String strategy = notes.isEmpty() ? "DIRECT_SUCCESS" : "RULE_COLUMN_RETRY";
                return new SafeSqlExecutionResult(safeSql, rows, attempt, strategy, notes);
            } catch (BadSqlGrammarException ex) {
                String rootMsg = ex.getMostSpecificCause() != null
                        ? ex.getMostSpecificCause().getMessage()
                        : ex.getMessage();
                if (attempt >= maxRetryAttempts) {
                    throw new IllegalStateException(
                            "SQL 经过 " + attempt + " 次规则列名纠错重试后仍失败：" + rootMsg, ex);
                }
                String fixed = attemptRuleColumnFix(currentSql, rootMsg);
                if (fixed.equals(currentSql)) {
                    throw new IllegalStateException("SQL 执行失败且无法通过列名规则自动修复：" + rootMsg, ex);
                }
                notes.add("第" + attempt + "次报错[" + abbreviate(rootMsg, 80) + "] -> 触发规则列名纠错重试");
                currentSql = fixed;
            }
        }
        throw new SqlSecurityException("RETRY_EXHAUSTED", "超出最大重试次数");
    }

    /**
     * 执行 EXPLAIN 计划诊断（注意：在 H2 模式下仅作语法与索引结构示意，真实性能收益需在 MySQL 8 实测）。
     */
    public Map<String, Object> explainSafeSql(String candidateSql) {
        long merchantId = MerchantContextHolder.getMerchantId();
        String safeSql = sqlSecurityGuard.validateAndRewrite(candidateSql, merchantId);
        List<Map<String, Object>> planRows = readOnlyJdbcTemplate.queryForList("EXPLAIN " + safeSql);

        StringBuilder planText = new StringBuilder();
        for (Map<String, Object> row : planRows) {
            for (Object val : row.values()) {
                planText.append(val).append("\n");
            }
        }
        String fullPlan = planText.toString();
        boolean indexUsed = fullPlan.toUpperCase(Locale.ROOT).contains("IDX_")
                || fullPlan.toUpperCase(Locale.ROOT).contains("PRIMARY_KEY");
        boolean fullTableScan = fullPlan.toUpperCase(Locale.ROOT).contains("TABLESCAN");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("merchantId", merchantId);
        result.put("rewrittenSql", safeSql);
        result.put("indexUsed", indexUsed);
        result.put("fullTableScan", fullTableScan);
        result.put("plan", fullPlan.trim());
        result.put("caveat", "当前结果来自所连数据库引擎的 EXPLAIN；若当前为 H2 演示库，生产级扫描行数与耗时对比请在 MySQL 8 上执行。");
        return result;
    }

    private String attemptRuleColumnFix(String sql, String errorMsg) {
        String lowerErr = errorMsg == null ? "" : errorMsg.toLowerCase(Locale.ROOT);
        String updated = sql;
        for (Map.Entry<String, String> entry : RULE_COLUMN_FIXES.entrySet()) {
            String wrongCol = entry.getKey();
            String rightCol = entry.getValue();
            if (lowerErr.contains(wrongCol) && updated.toLowerCase(Locale.ROOT).contains(wrongCol)) {
                updated = updated.replaceAll("(?i)\\b" + wrongCol + "\\b", rightCol);
                break;
            }
        }
        return updated;
    }

    private String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
