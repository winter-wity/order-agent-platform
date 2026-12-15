package com.fitllm.orderagent.domain.vo;

import java.math.BigDecimal;

/**
 * 下单链路使用的强类型商品快照 VO（替代脆弱的 Map + 忽略大小写取值，统一 H2/MySQL 映射）。
 */
public class ProductSnapshot {

    private Long id;
    private Long merchantId;
    private String name;
    private String categoryName;
    private BigDecimal price;
    private Integer stock;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getMerchantId() { return merchantId; }
    public void setMerchantId(Long merchantId) { this.merchantId = merchantId; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getCategoryName() { return categoryName; }
    public void setCategoryName(String categoryName) { this.categoryName = categoryName; }

    public BigDecimal getPrice() { return price; }
    public void setPrice(BigDecimal price) { this.price = price; }

    public Integer getStock() { return stock; }
    public void setStock(Integer stock) { this.stock = stock; }
}
