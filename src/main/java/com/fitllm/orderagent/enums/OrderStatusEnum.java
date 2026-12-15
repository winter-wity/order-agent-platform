package com.fitllm.orderagent.enums;

/**
 * 订单状态枚举。
 *
 * 状态码定义完全对齐 mall 项目的 oms_order.status 字段：
 * 0 -> 待付款
 * 1 -> 待发货
 * 2 -> 已发货
 * 3 -> 已完成
 * 4 -> 已关闭
 * 5 -> 无效订单
 */
public enum OrderStatusEnum {

    PENDING_PAYMENT(0, "待付款"),
    PENDING_SHIPMENT(1, "待发货"),
    SHIPPED(2, "已发货"),
    COMPLETED(3, "已完成"),
    CLOSED(4, "已关闭"),
    INVALID(5, "无效订单");

    private final int code;
    private final String desc;

    OrderStatusEnum(int code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public int getCode() {
        return code;
    }

    public String getDesc() {
        return desc;
    }

    /**
     * 根据整数状态码查找对应的枚举；找不到则返回 null。
     * 用于 Service 层做参数合法性校验（防止传入 99、-1 这种非法状态）。
     */
    public static OrderStatusEnum fromCode(Integer code) {
        if (code == null) {
            return null;
        }
        for (OrderStatusEnum value : values()) {
            if (value.code == code) {
                return value;
            }
        }
        return null;
    }
}
