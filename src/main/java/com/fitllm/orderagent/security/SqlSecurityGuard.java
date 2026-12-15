package com.fitllm.orderagent.security;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.*;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 基于 JSqlParser 4.8 AST 的 SQL 安全校验与语义保真改写守卫（V5 外连接保真版）。
 *
 * 相比 V3/V4 新增关键修复：
 * - 【LEFT JOIN 外连接语义保真】：LEFT JOIN 右表的 merchant_id 与 oms_order.delete_status 过滤条件
 *   不再错误塞进外层 WHERE（避免将左表未匹配的零销量商品滤掉），而是精准追加到该 LEFT JOIN 的 ON 子句中！
 * - 【限制连接类型】：显式拒绝易导致租户边界错乱的 RIGHT JOIN / FULL JOIN。
 */
@Component
public class SqlSecurityGuard {

    private static final Set<String> ALLOWED_TABLES = Set.of(
            "oms_order", "oms_order_item", "pms_product"
    );

    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
            "sleep", "benchmark", "load_file", "pg_sleep", "waitfor", "file_read", "file_write"
    );

    private final int maxLimit;

    public SqlSecurityGuard(@Value("${ai.sql-guard.max-limit:100}") int maxLimit) {
        this.maxLimit = maxLimit;
    }

    public String validateAndRewrite(String rawSql, long merchantId) {
        if (rawSql == null || rawSql.isBlank()) {
            throw new SqlSecurityException("EMPTY_SQL", "SQL 不能为空");
        }
        String cleaned = rawSql.trim();
        if (cleaned.endsWith(";")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        if (cleaned.contains(";")) {
            throw new SqlSecurityException("MULTI_STATEMENT", "安全拦截：禁止包含多条 SQL 语句（检测到分号）");
        }

        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(cleaned);
        } catch (Exception ex) {
            throw new SqlSecurityException("SQL_PARSE_ERROR", "SQL 语法解析失败：" + ex.getMessage());
        }

        if (statements.getStatements().size() != 1) {
            throw new SqlSecurityException("MULTI_STATEMENT", "安全拦截：只允许执行单条 SELECT 语句");
        }

        Statement stmt = statements.getStatements().get(0);
        if (!(stmt instanceof Select select)) {
            throw new SqlSecurityException("NON_SELECT_FORBIDDEN",
                    "安全拦截：禁止执行非查询语句（检测到 " + stmt.getClass().getSimpleName() + "）");
        }

        Set<String> cteNames = new HashSet<>();
        if (select.getWithItemsList() != null) {
            for (WithItem withItem : select.getWithItemsList()) {
                if (withItem.getAlias() != null && withItem.getAlias().getName() != null) {
                    cteNames.add(normalizeIdent(withItem.getAlias().getName()));
                }
            }
        }

        TablesNamesFinder finder = new TablesNamesFinder();
        Set<String> tables = finder.getTables(stmt);
        if (tables.isEmpty()) {
            throw new SqlSecurityException("NO_TABLE", "安全拦截：查询必须指定合法业务表");
        }
        for (String table : tables) {
            String normalized = normalizeIdent(table);
            if (!ALLOWED_TABLES.contains(normalized) && !cteNames.contains(normalized)) {
                throw new SqlSecurityException("TABLE_NOT_ALLOWED",
                        "安全拦截：禁止访问非白名单表 [" + table + "]，允许访问的表仅限 " + ALLOWED_TABLES);
            }
        }

        if (select.getWithItemsList() != null) {
            for (WithItem withItem : select.getWithItemsList()) {
                if (withItem.getSelect() != null) {
                    processSelect(withItem.getSelect(), merchantId, cteNames, false);
                }
            }
        }
        processSelect(select, merchantId, cteNames, true);

        return select.toString();
    }

    private void processSelect(Select select, long merchantId, Set<String> cteNames, boolean enforceTopLimit) {
        if (select instanceof PlainSelect plainSelect) {
            processPlainSelect(plainSelect, merchantId, cteNames, enforceTopLimit);
        } else if (select instanceof SetOperationList setOpList) {
            if (setOpList.getSelects() != null) {
                for (Select branch : setOpList.getSelects()) {
                    processSelect(branch, merchantId, cteNames, false);
                }
            }
            if (enforceTopLimit) {
                setOpList.setLimit(buildOrClampLimit(setOpList.getLimit()));
            }
        } else if (select instanceof ParenthesedSelect parenthesedSelect) {
            if (parenthesedSelect.getSelect() != null) {
                processSelect(parenthesedSelect.getSelect(), merchantId, cteNames, enforceTopLimit);
            }
        } else {
            throw new SqlSecurityException("UNSUPPORTED_SELECT_TYPE",
                    "安全拦截：不支持的查询语法结构 " + select.getClass().getSimpleName());
        }
    }

    private void processPlainSelect(PlainSelect plainSelect, long merchantId,
                                    Set<String> cteNames, boolean enforceLimit) {
        if (plainSelect.getIntoTables() != null && !plainSelect.getIntoTables().isEmpty()) {
            throw new SqlSecurityException("SELECT_INTO_FORBIDDEN", "安全拦截：禁止使用 SELECT INTO 写入数据");
        }

        ExpressionSecurityVisitor visitor = new ExpressionSecurityVisitor(merchantId, cteNames);
        if (plainSelect.getSelectItems() != null) {
            for (SelectItem<?> item : plainSelect.getSelectItems()) {
                if (item.getExpression() != null) {
                    item.getExpression().accept(visitor);
                }
            }
        }
        if (plainSelect.getWhere() != null) {
            plainSelect.getWhere().accept(visitor);
        }
        if (plainSelect.getHaving() != null) {
            plainSelect.getHaving().accept(visitor);
        }

        // 需要放进 WHERE 的表（FROM 主表 + INNER JOIN 表）
        List<Table> whereTables = new ArrayList<>();
        collectFromItem(plainSelect.getFromItem(), whereTables, merchantId, cteNames);

        if (plainSelect.getJoins() != null) {
            for (Join join : plainSelect.getJoins()) {
                if (join.isRight() || join.isFull()) {
                    throw new SqlSecurityException("UNSUPPORTED_JOIN_TYPE",
                            "安全拦截：为保证外连接租户语义准确，暂仅支持 INNER JOIN 与 LEFT JOIN，请改写 RIGHT/FULL JOIN");
                }
                if (join.getOnExpressions() != null) {
                    for (Expression onExpr : join.getOnExpressions()) {
                        onExpr.accept(visitor);
                    }
                }

                if (join.isLeft()) {
                    // LEFT JOIN 语义保真：右表的租户与逻辑删除条件必须写入 ON 子句，严禁放入 WHERE！
                    List<Table> leftJoinRightTables = new ArrayList<>();
                    collectFromItem(join.getFromItem(), leftJoinRightTables, merchantId, cteNames);
                    Expression rightFilter = buildTableFilters(leftJoinRightTables, merchantId);
                    if (rightFilter != null) {
                        appendFilterToJoinOn(join, rightFilter);
                    }
                } else {
                    collectFromItem(join.getFromItem(), whereTables, merchantId, cteNames);
                }
            }
        }

        Expression whereFilter = buildTableFilters(whereTables, merchantId);
        if (whereFilter != null) {
            Expression existingWhere = plainSelect.getWhere();
            if (existingWhere == null) {
                plainSelect.setWhere(whereFilter);
            } else {
                plainSelect.setWhere(new AndExpression(new Parenthesis(existingWhere), whereFilter));
            }
        }

        if (enforceLimit) {
            validateOffsetClause(plainSelect.getOffset());
            plainSelect.setLimit(buildOrClampLimit(plainSelect.getLimit()));
        }
    }

    private void appendFilterToJoinOn(Join join, Expression rightFilter) {
        Collection<Expression> onExpressions = join.getOnExpressions();
        if (onExpressions == null || onExpressions.isEmpty()) {
            join.setOnExpressions(new ArrayList<>(List.of(rightFilter)));
            return;
        }
        List<Expression> list = new ArrayList<>(onExpressions);
        Expression combinedOn = list.get(0);
        for (int i = 1; i < list.size(); i++) {
            combinedOn = new AndExpression(combinedOn, list.get(i));
        }
        Expression finalOn = new AndExpression(new Parenthesis(combinedOn), rightFilter);
        join.setOnExpressions(new ArrayList<>(List.of(finalOn)));
    }

    private Expression buildTableFilters(List<Table> physicalTables, long merchantId) {
        List<Expression> filters = new ArrayList<>();
        for (Table table : physicalTables) {
            String baseName = normalizeIdent(table.getName());
            if (!ALLOWED_TABLES.contains(baseName)) {
                continue;
            }
            Table qualifier = (table.getAlias() != null && table.getAlias().getName() != null)
                    ? new Table(table.getAlias().getName())
                    : new Table(table.getName());

            EqualsTo merchantEq = new EqualsTo();
            merchantEq.setLeftExpression(new Column(qualifier, "merchant_id"));
            merchantEq.setRightExpression(new LongValue(merchantId));
            filters.add(merchantEq);

            if ("oms_order".equals(baseName)) {
                EqualsTo notDeleted = new EqualsTo();
                notDeleted.setLeftExpression(new Column(qualifier, "delete_status"));
                notDeleted.setRightExpression(new LongValue(0L));
                filters.add(notDeleted);
            }
        }
        if (filters.isEmpty()) {
            return null;
        }
        Expression combined = filters.get(0);
        for (int i = 1; i < filters.size(); i++) {
            combined = new AndExpression(combined, filters.get(i));
        }
        return combined;
    }

    private void collectFromItem(FromItem fromItem, List<Table> physicalTables,
                                 long merchantId, Set<String> cteNames) {
        if (fromItem == null) {
            return;
        }
        if (fromItem instanceof Table table) {
            String normalized = normalizeIdent(table.getName());
            if (!cteNames.contains(normalized)) {
                physicalTables.add(table);
            }
        } else if (fromItem instanceof ParenthesedSelect derived) {
            if (derived.getSelect() != null) {
                processSelect(derived.getSelect(), merchantId, cteNames, false);
            }
        } else if (fromItem instanceof Select subSelect) {
            processSelect(subSelect, merchantId, cteNames, false);
        }
    }

    private static final long MAX_OFFSET = 1000L;

    private Limit buildOrClampLimit(Limit existing) {
        if (existing == null || existing.getRowCount() == null) {
            Limit enforced = new Limit();
            enforced.setRowCount(new LongValue(maxLimit));
            return enforced;
        }
        if (!(existing.getRowCount() instanceof LongValue rowCountVal)) {
            throw new SqlSecurityException("INVALID_LIMIT",
                    "安全拦截：LIMIT 行数仅允许使用正整数常量，禁止参数占位符或表达式");
        }
        if (rowCountVal.getValue() <= 0) {
            throw new SqlSecurityException("INVALID_LIMIT",
                    "安全拦截：LIMIT 行数必须为正整数");
        }
        if (rowCountVal.getValue() > maxLimit) {
            existing.setRowCount(new LongValue(maxLimit));
        }
        if (existing.getOffset() != null) {
            if (!(existing.getOffset() instanceof LongValue offsetVal)) {
                throw new SqlSecurityException("INVALID_OFFSET",
                        "安全拦截：OFFSET 仅允许使用非负整数常量");
            }
            if (offsetVal.getValue() < 0 || offsetVal.getValue() > MAX_OFFSET) {
                throw new SqlSecurityException("EXCESSIVE_OFFSET",
                        "安全拦截：OFFSET 超出允许范围（0~" + MAX_OFFSET + "），禁止深分页扫描");
            }
        }
        return existing;
    }

    private void validateOffsetClause(Offset offset) {
        if (offset == null || offset.getOffset() == null) {
            return;
        }
        if (!(offset.getOffset() instanceof LongValue offsetVal)) {
            throw new SqlSecurityException("INVALID_OFFSET",
                    "安全拦截：OFFSET 子句仅允许使用非负整数常量");
        }
        if (offsetVal.getValue() < 0 || offsetVal.getValue() > MAX_OFFSET) {
            throw new SqlSecurityException("EXCESSIVE_OFFSET",
                    "安全拦截：OFFSET 超出允许范围（0~" + MAX_OFFSET + "），禁止深分页扫描");
        }
    }

    private String normalizeIdent(String ident) {
        if (ident == null) return "";
        String s = ident.replace("`", "").replace("\"", "").trim().toLowerCase(Locale.ROOT);
        int dotIdx = s.lastIndexOf('.');
        return dotIdx >= 0 ? s.substring(dotIdx + 1) : s;
    }

    private class ExpressionSecurityVisitor extends ExpressionVisitorAdapter {
        private final long merchantId;
        private final Set<String> cteNames;

        private ExpressionSecurityVisitor(long merchantId, Set<String> cteNames) {
            this.merchantId = merchantId;
            this.cteNames = cteNames;
        }

        @Override
        public void visit(Function function) {
            String fnName = function.getName() != null ? function.getName().toLowerCase(Locale.ROOT) : "";
            if (FORBIDDEN_FUNCTIONS.contains(fnName)) {
                throw new SqlSecurityException("FORBIDDEN_FUNCTION",
                        "安全拦截：禁止调用高危/阻塞函数 [" + function.getName() + "]");
            }
            super.visit(function);
        }

        @Override
        public void visit(ParenthesedSelect selectBody) {
            if (selectBody.getSelect() != null) {
                processSelect(selectBody.getSelect(), merchantId, cteNames, false);
            }
        }

        @Override
        public void visit(Select selectBody) {
            processSelect(selectBody, merchantId, cteNames, false);
        }
    }
}
