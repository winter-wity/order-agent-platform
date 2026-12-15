package com.fitllm.orderagent.domain.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 订单实体类（对齐 mall oms_order 核心字段 + merchantId 租户隔离）。
 */
public class OmsOrder {

    private Long id;
    private Long merchantId;
    private String idempotencyKey;
    private String orderSn;
    private String memberUsername;
    private BigDecimal totalAmount;
    private BigDecimal payAmount;
    private Integer status;
    private Integer deleteStatus;
    private LocalDateTime createTime;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getMerchantId() { return merchantId; }
    public void setMerchantId(Long merchantId) { this.merchantId = merchantId; }

    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }

    public String getOrderSn() { return orderSn; }
    public void setOrderSn(String orderSn) { this.orderSn = orderSn; }

    public String getMemberUsername() { return memberUsername; }
    public void setMemberUsername(String memberUsername) { this.memberUsername = memberUsername; }

    public BigDecimal getTotalAmount() { return totalAmount; }
    public void setTotalAmount(BigDecimal totalAmount) { this.totalAmount = totalAmount; }

    public BigDecimal getPayAmount() { return payAmount; }
    public void setPayAmount(BigDecimal payAmount) { this.payAmount = payAmount; }

    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }

    public Integer getDeleteStatus() { return deleteStatus; }
    public void setDeleteStatus(Integer deleteStatus) { this.deleteStatus = deleteStatus; }

    public LocalDateTime getCreateTime() { return createTime; }
    public void setCreateTime(LocalDateTime createTime) { this.createTime = createTime; }
}
