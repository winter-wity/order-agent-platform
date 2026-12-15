package com.fitllm.orderagent.common;

/**
 * 资源状态冲突异常（如并发重复幂等键写入触发唯一索引冲突），统一映射为 HTTP 409 Conflict。
 */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }

    public ConflictException(String message, Throwable cause) {
        super(message, cause);
    }
}
