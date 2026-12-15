package com.fitllm.orderagent.domain.vo;

import com.fitllm.orderagent.enums.OrderStatusEnum;

public record ProductStatusCount(long productId, String productName, int status, long orderCount) {

    public String getStatusName() {
        OrderStatusEnum orderStatus = OrderStatusEnum.fromCode(status);
        return orderStatus == null ? "未知状态" : orderStatus.getDesc();
    }
}
