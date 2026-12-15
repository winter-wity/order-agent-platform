package com.fitllm.orderagent.controller;

import com.fitllm.orderagent.common.ApiResponse;
import com.fitllm.orderagent.security.AuthTokenService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 演示环境认证登录入口（仅当 security.auth.demo-auth-enabled=true 时启用，且必须校验口令）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthTokenService authTokenService;

    public AuthController(AuthTokenService authTokenService) {
        this.authTokenService = authTokenService;
    }

    public record LoginRequest(String username, String password) {}

    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody LoginRequest request) {
        String username = (request != null) ? request.username() : null;
        String password = (request != null) ? request.password() : null;
        return ApiResponse.success(authTokenService.issueDemoToken(username, password));
    }
}
