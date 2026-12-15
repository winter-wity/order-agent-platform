package com.fitllm.orderagent.agent;

/**
 * 429 预算/配额超限异常（单请求工具调用超步数、单请求超时预算或商户日 Token 配额耗尽）。
 */
public class BudgetExceededException extends RuntimeException {

    private final String budgetCode;

    public BudgetExceededException(String budgetCode, String message) {
        super(message);
        this.budgetCode = budgetCode;
    }

    public String getBudgetCode() {
        return budgetCode;
    }
}
