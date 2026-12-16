-- 真实 MySQL 8.x 初始化脚本（多表 + 联合索引 + 多租户测试数据）
CREATE DATABASE IF NOT EXISTS order_agent
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_general_ci;

USE order_agent;

DROP TABLE IF EXISTS ai_tool_call_log;
DROP TABLE IF EXISTS oms_order_item;
DROP TABLE IF EXISTS oms_order;
DROP TABLE IF EXISTS pms_product;

CREATE TABLE IF NOT EXISTS stats_invalidation (
    merchant_id BIGINT NOT NULL PRIMARY KEY,
    ticket VARCHAR(36) NOT NULL,
    pending INT NOT NULL
);

CREATE TABLE pms_product (
    id            BIGINT         NOT NULL AUTO_INCREMENT COMMENT '商品ID',
    merchant_id   BIGINT         NOT NULL COMMENT '商户租户ID',
    name          VARCHAR(128)   NOT NULL COMMENT '商品名称',
    category_name VARCHAR(64)    NOT NULL COMMENT '商品类目',
    price         DECIMAL(10, 2) NOT NULL COMMENT '商品单价',
    stock         INT            NOT NULL DEFAULT 0 COMMENT '库存',
    PRIMARY KEY (id),
    KEY idx_product_merchant (merchant_id, category_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商品表';

CREATE TABLE oms_order (
    id              BIGINT         NOT NULL AUTO_INCREMENT COMMENT '订单主键ID',
    merchant_id     BIGINT         NOT NULL COMMENT '商户租户ID',
    idempotency_key VARCHAR(64)    DEFAULT NULL COMMENT '下单幂等键（同商户唯一防重）',
    order_sn        VARCHAR(64)    NOT NULL COMMENT '订单编号',
    member_username VARCHAR(64)    NOT NULL COMMENT '会员用户名',
    total_amount    DECIMAL(10, 2) NOT NULL COMMENT '订单总金额',
    pay_amount      DECIMAL(10, 2) NOT NULL COMMENT '应付/实付金额',
    status          INT            NOT NULL COMMENT '订单状态：0待付款 1待发货 2已发货 3已完成 4已关闭 5无效',
    delete_status   INT            NOT NULL DEFAULT 0 COMMENT '删除状态：0未删除 1已删除',
    create_time     DATETIME       NOT NULL COMMENT '下单时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_sn (order_sn),
    UNIQUE KEY uk_order_merchant_idempotency (merchant_id, idempotency_key),
    KEY idx_order_merchant_del_status_time (merchant_id, delete_status, status, create_time, pay_amount),
    KEY idx_order_merchant_del_time (merchant_id, delete_status, create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='订单表';

CREATE TABLE oms_order_item (
    id               BIGINT         NOT NULL AUTO_INCREMENT COMMENT '明细ID',
    order_id         BIGINT         NOT NULL COMMENT '关联订单ID',
    merchant_id      BIGINT         NOT NULL COMMENT '商户租户ID',
    product_id       BIGINT         NOT NULL COMMENT '商品ID',
    product_name     VARCHAR(128)   NOT NULL COMMENT '商品名称',
    product_category VARCHAR(64)    NOT NULL COMMENT '商品类目',
    product_price    DECIMAL(10, 2) NOT NULL COMMENT '下单单价',
    product_quantity INT            NOT NULL COMMENT '购买数量',
    PRIMARY KEY (id),
    KEY idx_item_merchant_order (merchant_id, order_id),
    KEY idx_item_merchant_product (merchant_id, product_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='订单商品明细表';

CREATE TABLE ai_tool_call_log (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '审计ID',
    trace_id       VARCHAR(64)   NOT NULL COMMENT '链路追踪ID',
    merchant_id    BIGINT        NOT NULL COMMENT '商户租户ID',
    user_question  VARCHAR(512)  NOT NULL COMMENT '用户自然语言提问',
    route_type     VARCHAR(32)   NOT NULL COMMENT '路由模式：TOOL / NL2SQL / BLOCKED / CLARIFY / BUDGET_EXCEEDED',
    tool_name      VARCHAR(256)  NOT NULL COMMENT '调用工具名称',
    tool_args      VARCHAR(1000) DEFAULT NULL COMMENT '参数JSON',
    executed_sql   VARCHAR(2000) DEFAULT NULL COMMENT '实际执行SQL',
    attempt_count       INT            NOT NULL DEFAULT 1 COMMENT '执行/纠错尝试次数',
    cache_hit           TINYINT(1)     NOT NULL DEFAULT 0 COMMENT '是否命中缓存',
    input_tokens        INT            NOT NULL DEFAULT 0 COMMENT '大模型输入Token数',
    output_tokens       INT            NOT NULL DEFAULT 0 COMMENT '大模型输出Token数',
    total_tokens        INT            NOT NULL DEFAULT 0 COMMENT '大模型总Token数',
    estimated_cost_yuan DECIMAL(10, 6) NOT NULL DEFAULT 0.000000 COMMENT '估算调用费用(元)',
    success             TINYINT(1)     NOT NULL COMMENT '是否成功',
    latency_ms     BIGINT        NOT NULL COMMENT '耗时(ms)',
    error_message  VARCHAR(1000) DEFAULT NULL COMMENT '失败或拦截原因',
    create_time    DATETIME      NOT NULL COMMENT '记录时间',
    PRIMARY KEY (id),
    KEY idx_trace_merchant_time (merchant_id, create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI工具调用追踪审计表';

-- 最小权限账号分离（禁止生产使用 root！）：
-- 1) 应用业务账号：仅授予 order_agent 库常规读写权限（按需调整密码与主机）
-- CREATE USER IF NOT EXISTS 'order_app'@'%' IDENTIFIED BY 'ChangeMe_AppPass_2026!';
-- GRANT SELECT, INSERT, UPDATE, DELETE ON order_agent.* TO 'order_app'@'%';
--
-- 2) AI 问数专用只读账号：仅授予 3 张白名单业务表的 SELECT 权限，绝不授予审计表或任何写/DDL权限
-- CREATE USER IF NOT EXISTS 'nl2sql_reader'@'%' IDENTIFIED BY 'ChangeMe_RoPass_2026!';
-- GRANT SELECT ON order_agent.oms_order TO 'nl2sql_reader'@'%';
-- GRANT SELECT ON order_agent.oms_order_item TO 'nl2sql_reader'@'%';
-- GRANT SELECT ON order_agent.pms_product TO 'nl2sql_reader'@'%';
-- FLUSH PRIVILEGES;
