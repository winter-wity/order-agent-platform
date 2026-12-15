package com.fitllm.orderagent.security;

/** 403 越权访问异常：当前登录身份无权访问目标商户数据 */
public class ForbiddenException extends RuntimeException {
    public ForbiddenException(String message) {
        super(message);
    }
}
