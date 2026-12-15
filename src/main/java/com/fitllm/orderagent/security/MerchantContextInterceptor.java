package com.fitllm.orderagent.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 服务端认证与租户授权拦截器（V5 严格版）。
 *
 * 彻底移除无 Token 放行后门：所有受保护接口必须携带有效 Authorization: Bearer <token>，
 * 并由服务端根据已认证主体裁决可访问的商户 ID。
 */
@Component
public class MerchantContextInterceptor implements HandlerInterceptor {

    public static final String HEADER_AUTHORIZATION = "Authorization";
    public static final String HEADER_MERCHANT_ID = "X-Merchant-Id";
    private static final String BEARER_PREFIX = "Bearer ";

    private final AuthTokenService authTokenService;

    public MerchantContextInterceptor(AuthTokenService authTokenService) {
        this.authTokenService = authTokenService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Long requestedMerchantId = parseOptionalMerchantHeader(request.getHeader(HEADER_MERCHANT_ID));
        String authHeader = request.getHeader(HEADER_AUTHORIZATION);

        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            throw new UnauthorizedException("访问受保护接口必须携带有效认证令牌（Authorization: Bearer <token>）");
        }

        String token = authHeader.substring(BEARER_PREFIX.length()).trim();
        AuthenticatedPrincipal principal = authTokenService.verifyToken(token);
        long authorizedMerchantId = authTokenService.resolveAuthorizedMerchant(principal, requestedMerchantId);
        MerchantContextHolder.setContext(authorizedMerchantId, principal);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        MerchantContextHolder.clear();
    }

    private Long parseOptionalMerchantHeader(String headerVal) {
        if (headerVal == null || headerVal.isBlank()) {
            return null;
        }
        try {
            long id = Long.parseLong(headerVal.trim());
            if (id <= 0) {
                throw new IllegalArgumentException("非法的商户 ID：" + headerVal);
            }
            return id;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("请求头 X-Merchant-Id 必须是正整数");
        }
    }
}
