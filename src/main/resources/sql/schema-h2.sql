-- 多表电商运营 + 商品销量分析 + AI 工具调用追踪审计表结构（H2 MySQL 兼容模式）
DROP TABLE IF EXISTS ai_tool_call_log;
DROP TABLE IF EXISTS oms_order_item;
DROP TABLE IF EXISTS oms_order;
DROP TABLE IF EXISTS pms_product;
DROP TABLE IF EXISTS stats_invalidation;
CREATE TABLE IF NOT EXISTS stats_invalidation (
    merchant_id BIGINT NOT NULL PRIMARY KEY,
    ticket VARCHAR(36) NOT NULL,
    pending INT NOT NULL
);

-- 1. 商品表（对齐 mall pms_product.name + merchant_id 多租户隔离 + 默认值兼容）
CREATE TABLE pms_product (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    merchant_id   BIGINT         NOT NULL DEFAULT 1001,
    name          VARCHAR(128)   NOT NULL,
    category_name VARCHAR(64)    NOT NULL DEFAULT '数码外设',
    price         DECIMAL(10, 2) NOT NULL DEFAULT 199.00,
    stock         INT            NOT NULL DEFAULT 50
);
CREATE INDEX idx_product_merchant ON pms_product (merchant_id, category_name);

-- 2. 订单表（对齐 mall oms_order 核心字段 + merchant_id 多租户隔离 + idempotency_key 幂等防重）
CREATE TABLE oms_order (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    merchant_id     BIGINT         NOT NULL DEFAULT 1001,
    idempotency_key VARCHAR(64)    NULL,
    order_sn        VARCHAR(64)    NOT NULL,
    member_username VARCHAR(64)    NOT NULL,
    total_amount    DECIMAL(10, 2) NOT NULL,
    pay_amount      DECIMAL(10, 2) NOT NULL,
    status          INT            NOT NULL,
    delete_status   INT            NOT NULL DEFAULT 0,
    create_time     DATETIME       NOT NULL,
    CONSTRAINT uk_order_sn UNIQUE (order_sn),
    CONSTRAINT uk_order_merchant_idempotency UNIQUE (merchant_id, idempotency_key)
);
CREATE INDEX idx_order_merchant_del_status_time ON oms_order (merchant_id, delete_status, status, create_time);
CREATE INDEX idx_order_merchant_del_time ON oms_order (merchant_id, delete_status, create_time);

-- 3. 订单商品明细表（兼容简洁插入与多租户扩展字段）
CREATE TABLE oms_order_item (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_id         BIGINT         NOT NULL,
    merchant_id      BIGINT         NOT NULL DEFAULT 1001,
    product_id       BIGINT         NOT NULL,
    product_name     VARCHAR(128)   NOT NULL DEFAULT '',
    product_category VARCHAR(64)    NOT NULL DEFAULT '数码外设',
    product_price    DECIMAL(10, 2) NOT NULL DEFAULT 199.00,
    product_quantity INT            NOT NULL
);
CREATE INDEX idx_item_merchant_order ON oms_order_item (merchant_id, order_id);
CREATE INDEX idx_item_merchant_product ON oms_order_item (merchant_id, product_id);

-- 4. AI 工具调用追踪审计表
CREATE TABLE ai_tool_call_log (
    id                  BIGINT AUTO_INCREMENT PRIMARY KEY,
    trace_id            VARCHAR(64)    NOT NULL,
    merchant_id         BIGINT         NOT NULL,
    user_question       VARCHAR(512)   NOT NULL,
    route_type          VARCHAR(32)    NOT NULL,
    tool_name           VARCHAR(256)   NOT NULL,
    tool_args           VARCHAR(1000),
    executed_sql        VARCHAR(2000),
    attempt_count       INT            NOT NULL DEFAULT 1,
    cache_hit           BOOLEAN        NOT NULL DEFAULT FALSE,
    input_tokens        INT            NOT NULL DEFAULT 0,
    output_tokens       INT            NOT NULL DEFAULT 0,
    total_tokens        INT            NOT NULL DEFAULT 0,
    estimated_cost_yuan DECIMAL(10, 6) NOT NULL DEFAULT 0.000000,
    success             BOOLEAN        NOT NULL,
    latency_ms          BIGINT         NOT NULL,
    error_message       VARCHAR(1000),
    create_time         DATETIME       NOT NULL
);
CREATE INDEX idx_trace_merchant_time ON ai_tool_call_log (merchant_id, create_time);

-- 5. 数据库内核层最小权限只读账号（银行级纵深防御）：
--    注意：H2 JDBC 登录时会将未加引号的 username 转为大写（如 sa -> SA），
--    因此在 DATABASE_TO_LOWER=TRUE 模式下显式使用双引号大写 "NL2SQL_READER" 确保 100% 匹配！
CREATE USER IF NOT EXISTS "NL2SQL_READER" PASSWORD 'ro_pass';
GRANT SELECT ON oms_order TO "NL2SQL_READER";
GRANT SELECT ON oms_order_item TO "NL2SQL_READER";
GRANT SELECT ON pms_product TO "NL2SQL_READER";
