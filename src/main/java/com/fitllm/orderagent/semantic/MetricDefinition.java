package com.fitllm.orderagent.semantic;

/**
 * 指标语义定义（参考 SuperSonic Headless BI 语义层）。
 *
 * 作用：
 * 1. 让前端“查了什么 / 按什么口径算”卡片清晰展示给业务人员看；
 * 2. 注入大模型 System Prompt，减少大模型对“GMV”“有效订单”等口径的幻觉。
 */
public class MetricDefinition {

    private String code;
    private String name;
    private String sourceTables;
    private String formula;
    private String defaultFilters;
    private String description;

    public MetricDefinition(String code, String name, String sourceTables,
                            String formula, String defaultFilters, String description) {
        this.code = code;
        this.name = name;
        this.sourceTables = sourceTables;
        this.formula = formula;
        this.defaultFilters = defaultFilters;
        this.description = description;
    }

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public String getSourceTables() {
        return sourceTables;
    }

    public String getFormula() {
        return formula;
    }

    public String getDefaultFilters() {
        return defaultFilters;
    }

    public String getDescription() {
        return description;
    }
}
