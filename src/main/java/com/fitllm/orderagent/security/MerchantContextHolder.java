package com.fitllm.orderagent.security;

/**
 * 商户租户与身份主体上下文（基于 ThreadLocal）。
 *
 * V5：保存完整可信主体（含 evalAdmin 权限位），无上下文时严禁静默回退，直接抛出 UnauthorizedException。
 */
public final class MerchantContextHolder {

    private static final ThreadLocal<Long> CURRENT_MERCHANT = new ThreadLocal<>();
    private static final ThreadLocal<AuthenticatedPrincipal> CURRENT_PRINCIPAL = new ThreadLocal<>();

    private MerchantContextHolder() {
    }

    public static void setContext(long merchantId, AuthenticatedPrincipal principal) {
        if (merchantId <= 0) {
            throw new IllegalArgumentException("非法的商户 ID：" + merchantId);
        }
        CURRENT_MERCHANT.set(merchantId);
        CURRENT_PRINCIPAL.set(principal);
    }

    /** 供单元测试显式设置租户上下文 */
    public static void setContext(long merchantId, String principalUsername) {
        setContext(merchantId, new AuthenticatedPrincipal(
                principalUsername, principalUsername, merchantId, java.util.Set.of(merchantId), false));
    }

    public static void setMerchantId(Long merchantId) {
        if (merchantId == null || merchantId <= 0) {
            throw new IllegalArgumentException("非法的商户 ID：" + merchantId);
        }
        CURRENT_MERCHANT.set(merchantId);
    }

    public static long getMerchantId() {
        Long id = CURRENT_MERCHANT.get();
        if (id == null) {
            throw new UnauthorizedException("缺失已认证的商户上下文，拒绝执行数据查询");
        }
        return id;
    }

    public static AuthenticatedPrincipal getPrincipal() {
        return CURRENT_PRINCIPAL.get();
    }

    public static String getPrincipalUsername() {
        AuthenticatedPrincipal p = CURRENT_PRINCIPAL.get();
        return p != null ? p.username() : "anonymous";
    }

    public static boolean isEvalAdmin() {
        AuthenticatedPrincipal p = CURRENT_PRINCIPAL.get();
        return p != null && p.canRunEval();
    }

    public static String getMerchantName(long merchantId) {
        if (merchantId == 1001L) {
            return "极客数码旗舰店 (1001)";
        }
        if (merchantId == 1002L) {
            return "轻奢家居优选店 (1002)";
        }
        return "商户 " + merchantId;
    }

    public static void clear() {
        CURRENT_MERCHANT.remove();
        CURRENT_PRINCIPAL.remove();
    }
}
