package com.fitllm.orderagent.security;

import com.fitllm.orderagent.common.BoundedTtlMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 服务端身份认证与商户授权服务（V7 有界 TTL 会话存储版）。
 *
 * 安全与内存边界原则：
 * 1. 演示账号、演示登录与固定测试令牌严格受控于独立配置 security.auth.demo-auth-enabled（默认 false，仅在 H2 demo/test 环境开启）；
 * 2. 即使在 demo 环境，登录也必须校验口令（不再仅凭用户名发令牌）；
 * 3. 令牌表统一采用 BoundedTtlMap（默认上限 2000 个活跃会话，动态签发令牌默认 2 小时 TTL 自动过期），
 *    杜绝反复登录导致的内存无界增长；多副本集群应使用 Redis 会话或无状态 JWT 验签。
 */
@Service
public class AuthTokenService {

    private static final int DEFAULT_MAX_ACTIVE_TOKENS = 2000;
    private static final long DEFAULT_TOKEN_TTL_MS = 2 * 60 * 60 * 1000L; // 2 小时

    private record DemoAccount(AuthenticatedPrincipal principal, String password) {}

    private static final Map<String, DemoAccount> DEMO_ACCOUNTS = Map.of(
            "merchant_1001", new DemoAccount(
                    new AuthenticatedPrincipal("merchant_1001", "极客数码旗舰店运营", 1001L, Set.of(1001L), false),
                    "demo1001"),
            "merchant_1002", new DemoAccount(
                    new AuthenticatedPrincipal("merchant_1002", "轻奢家居优选店运营", 1002L, Set.of(1002L), false),
                    "demo1002"),
            "group_analyst", new DemoAccount(
                    new AuthenticatedPrincipal("group_analyst", "集团评测管理员(双店权限)", 1001L, Set.of(1001L, 1002L), true),
                    "demoAdmin")
    );

    private final boolean demoAuthEnabled;
    private final long tokenTtlMs;
    private final BoundedTtlMap<String, AuthenticatedPrincipal> activeTokens;

    @Autowired
    public AuthTokenService(
            @Value("${security.auth.demo-auth-enabled:false}") boolean demoAuthEnabled,
            @Value("${security.auth.max-active-tokens:" + DEFAULT_MAX_ACTIVE_TOKENS + "}") int maxActiveTokens,
            @Value("${security.auth.token-ttl-ms:" + DEFAULT_TOKEN_TTL_MS + "}") long tokenTtlMs) {
        this.demoAuthEnabled = demoAuthEnabled;
        this.tokenTtlMs = Math.max(100L, tokenTtlMs);
        this.activeTokens = new BoundedTtlMap<>(Math.max(4, maxActiveTokens));
        if (demoAuthEnabled) {
            // 仅在显式开启的 demo/test 环境下注册固定自动化测试令牌（永不过期但仍受容量约束）
            activeTokens.put("token-m1001", DEMO_ACCOUNTS.get("merchant_1001").principal(), 0L);
            activeTokens.put("token-m1002", DEMO_ACCOUNTS.get("merchant_1002").principal(), 0L);
            activeTokens.put("token-group", DEMO_ACCOUNTS.get("group_analyst").principal(), 0L);
        }
    }

    /** 兼容单参构造器（供单元测试快速构建） */
    public AuthTokenService(boolean demoAuthEnabled) {
        this(demoAuthEnabled, DEFAULT_MAX_ACTIVE_TOKENS, DEFAULT_TOKEN_TTL_MS);
    }

    /** 演示环境登录（必须开启 demo-auth-enabled 且通过凭据口令校验） */
    public Map<String, Object> issueDemoToken(String username, String password) {
        if (!demoAuthEnabled) {
            throw new ForbiddenException("当前环境已禁用演示登录入口，请通过企业统一认证源获取令牌");
        }
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new UnauthorizedException("用户名和口令不能为空");
        }
        DemoAccount account = DEMO_ACCOUNTS.get(username.trim());
        if (account == null || !account.password().equals(password)) {
            throw new UnauthorizedException("认证失败：用户名或口令错误");
        }
        String token = "tk-" + UUID.randomUUID().toString().replace("-", "");
        activeTokens.put(token, account.principal(), tokenTtlMs);
        return Map.of(
                "token", token,
                "username", account.principal().username(),
                "displayName", account.principal().displayName(),
                "defaultMerchantId", account.principal().defaultMerchantId(),
                "allowedMerchantIds", account.principal().allowedMerchantIds(),
                "evalAdmin", account.principal().canRunEval(),
                "expiresInSeconds", tokenTtlMs / 1000L
        );
    }

    public AuthenticatedPrincipal verifyToken(String token) {
        if (token == null || token.isBlank()) {
            throw new UnauthorizedException("未提供认证令牌（请携带请求头 Authorization: Bearer <token>）");
        }
        AuthenticatedPrincipal principal = activeTokens.get(token.trim());
        if (principal == null) {
            throw new UnauthorizedException("无效或已过期的认证令牌");
        }
        return principal;
    }

    public long resolveAuthorizedMerchant(AuthenticatedPrincipal principal, Long requestedMerchantId) {
        long target = (requestedMerchantId != null) ? requestedMerchantId : principal.defaultMerchantId();
        if (!principal.canAccessMerchant(target)) {
            throw new ForbiddenException(
                    "越权拒绝：账号 [" + principal.username() + "] 无权访问商户 [" + target
                            + "]，仅授权访问 " + principal.allowedMerchantIds());
        }
        return target;
    }

    public boolean isDemoAuthEnabled() {
        return demoAuthEnabled;
    }

    public int activeTokenCount() {
        return activeTokens.size();
    }

    public int maxActiveTokens() {
        return activeTokens.getMaxEntries();
    }
}
