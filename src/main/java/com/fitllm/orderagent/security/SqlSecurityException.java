package com.fitllm.orderagent.security;

/**
 * SQL 安全校验异常（用于区分业务参数异常与恶意/高危 SQL 拦截）。
 */
public class SqlSecurityException extends RuntimeException {

    private final String violationCode;

    public SqlSecurityException(String violationCode, String message) {
        super(message);
        this.violationCode = violationCode;
    }

    public String getViolationCode() {
        return violationCode;
    }
}
