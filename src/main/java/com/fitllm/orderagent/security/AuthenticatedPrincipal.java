package com.fitllm.orderagent.security;

import java.util.Set;

/**
 * 服务端认证主体、授权商户集合与能力角色。
 */
public record AuthenticatedPrincipal(
        String username,
        String displayName,
        long defaultMerchantId,
        Set<Long> allowedMerchantIds,
        boolean evalAdmin
) {
    public boolean canAccessMerchant(long merchantId) {
        return allowedMerchantIds != null && allowedMerchantIds.contains(merchantId);
    }

    public boolean canRunEval() {
        return evalAdmin;
    }
}
