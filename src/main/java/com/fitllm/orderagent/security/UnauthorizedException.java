package com.fitllm.orderagent.security;

/** 401 未认证异常：缺失或无效的服务端令牌 */
public class UnauthorizedException extends RuntimeException {
    public UnauthorizedException(String message) {
        super(message);
    }
}
