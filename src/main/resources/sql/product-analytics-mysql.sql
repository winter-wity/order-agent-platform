-- 在已有 order_agent 库中新增商品分析所需的表，保留现有订单数据。
USE order_agent;

CREATE TABLE IF NOT EXISTS pms_product (
    id   BIGINT       PRIMARY KEY,
    name VARCHAR(120) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS oms_order_item (
    id               BIGINT PRIMARY KEY,
    order_id         BIGINT NOT NULL,
    product_id       BIGINT NOT NULL,
    product_quantity INT    NOT NULL CHECK (product_quantity > 0),
    KEY idx_order_item_order_product (order_id, product_id),
    KEY idx_order_item_product_order (product_id, order_id),
    CONSTRAINT fk_order_item_order FOREIGN KEY (order_id) REFERENCES oms_order(id),
    CONSTRAINT fk_order_item_product FOREIGN KEY (product_id) REFERENCES pms_product(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
