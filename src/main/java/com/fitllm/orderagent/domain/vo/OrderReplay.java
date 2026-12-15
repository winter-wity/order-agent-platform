package com.fitllm.orderagent.domain.vo;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 单商品下单重试时核对原始订单和明细，不能使用现价重新计算。 */
public record OrderReplay(long orderId, String orderSn, BigDecimal payAmount,
                          String memberUsername, LocalDateTime createTime,
                          Long productId, Integer quantity) {}
