package com.fitllm.orderagent.security;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自然语言跨商户意图预检守卫。
 *
 * 解决的问题：
 * 底层 Mapper 与 SqlSecurityGuard 已保证“绝不查出其他商户的数据”（防泄密），
 * 但若商户 1001 在聊天框中提问“商户 1002 有多少笔订单？”，若不做自然语言意图校验，
 * 固定工具仍会拿服务端上下文 1001 去查库，导致用 1001 的数字张冠李戴地回答 1002。
 *
 * 本守卫在调用大模型、扣除 Token 配额与查询数据库之前拦截跨商户或全平台查询意图。
 */
public final class MerchantIntentGuard {

    /** 匹配：商户1002 / 商户 1002 / 商家ID:1002 / 店铺编号1002 / 租户 1002 / 门店1002（排除“商户2026年”“商户11月”“商户2026-11-01”等日期误判） */
    private static final Pattern PREFIX_MERCHANT_ID = Pattern.compile(
            "(?:商户|商家|店铺|租户|门店)\\s*(?:[iI][dD]|编号|号)?\\s*[:：=#]?\\s*(\\d{1,18})(?!\\d|\\s*(?:年|月|日|[-/]\\d|笔|条|单|件|元|块|万|%|倍))");

    /** 匹配：1002号商户 / 1002商户 / 1002号店 / 1002店铺 */
    private static final Pattern SUFFIX_MERCHANT_ID = Pattern.compile(
            "(?<![0-9])(\\d{1,18})\\s*(?:号\\s*店|号?\\s*(?:商户|商家|店铺|租户|门店))");

    /** 匹配：merchant_id = 1002 / merchantId: 1002 / merchant 1002 */
    private static final Pattern EN_MERCHANT_ID = Pattern.compile(
            "(?i)\\bmerchant(?:_id|id)?\\s*(?:=|:|#|\\s)\\s*(\\d{1,18})\\b");

    /** 匹配无明确 ID 的跨商户/全平台范围表达（不误伤“全店”“本店”） */
    private static final Pattern CROSS_MERCHANT_PHRASE = Pattern.compile(
            "(?:其他|别的|另外|全部|所有|全平台|跨)(?:几家|几个|各个)?(?:商户|商家|店铺|租户|门店)");

    /** 已知演示店铺名称到商户 ID 的映射 */
    private static final Map<String, Long> KNOWN_STORE_NAMES = Map.of(
            "极客数码旗舰店", 1001L,
            "轻奢家居优选店", 1002L
    );

    private MerchantIntentGuard() {
    }

    public record Violation(String code, Long requestedMerchantId, String message, String auditNote) {
    }

    /**
     * 校验自然语言提问中是否包含指向非当前商户或全平台的意图。
     *
     * @return 校验通过返回 null；命中跨商户意图时返回 Violation 详情
     */
    public static Violation check(String question, long currentMerchantId, AuthenticatedPrincipal principal) {
        if (question == null || question.isBlank()) {
            return null;
        }

        Set<Long> mentionedIds = extractMentionedMerchantIds(question);
        for (Long targetId : mentionedIds) {
            if (targetId != currentMerchantId) {
                boolean allowed = principal != null && principal.canAccessMerchant(targetId);
                if (allowed) {
                    return new Violation(
                            "MERCHANT_CONTEXT_MISMATCH",
                            targetId,
                            "当前会话上下文为商户 " + currentMerchantId
                                    + "，不能直接在此回答商户 " + targetId + " 的数据，请先切换当前商户为 " + targetId + " 后再查询。",
                            "预检拦截：提问目标商户 [" + targetId + "] 与当前请求上下文商户 [" + currentMerchantId
                                    + "] 不一致，已阻止误用当前商户数据作答");
                }
                return new Violation(
                        "UNAUTHORIZED_MERCHANT_INTENT",
                        targetId,
                        "您没有权限访问商户 " + targetId + " 的数据，当前仅支持查询商户 " + currentMerchantId + "。",
                        "预检拦截：自然语言提问试图访问未授权商户 [" + targetId + "]，未调用大模型与数据库");
            }
        }

        if (CROSS_MERCHANT_PHRASE.matcher(question).find()) {
            return new Violation(
                    "CROSS_MERCHANT_SCOPE_FORBIDDEN",
                    null,
                    "当前仅支持查询已登录商户 " + currentMerchantId + " 的数据，不支持跨商户或全平台汇总查询。",
                    "预检拦截：提问包含跨商户/全平台范围表达，已阻止以当前商户数据误答全局口径");
        }
        return null;
    }

    static Set<Long> extractMentionedMerchantIds(String question) {
        Set<Long> ids = new LinkedHashSet<>();
        collectMatches(PREFIX_MERCHANT_ID, question, ids);
        collectMatches(SUFFIX_MERCHANT_ID, question, ids);
        collectMatches(EN_MERCHANT_ID, question, ids);
        for (Map.Entry<String, Long> entry : KNOWN_STORE_NAMES.entrySet()) {
            if (question.contains(entry.getKey())) {
                ids.add(entry.getValue());
            }
        }
        return ids;
    }

    private static void collectMatches(Pattern pattern, String text, Set<Long> target) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            target.add(Long.parseLong(matcher.group(1)));
        }
    }
}
