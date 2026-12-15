package com.fitllm.orderagent.domain.vo;

public record ProductQuantityChange(long productId, String productName, long previousQuantity,
                                    long currentQuantity, long declineQuantity) {
}
