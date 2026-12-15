-- ============================================================================
-- MySQL 8.0 十万级订单数据生成与联合索引 EXPLAIN ANALYZE 前后对照实验脚本
-- 用途：在真实 MySQL 8 环境下复现联合索引 (merchant_id, delete_status, status, create_time)
--       优化前后的扫描行数（rows）与执行耗时（actual time），避免仅凭小样本下结论。
-- ============================================================================

USE order_agent;

DROP PROCEDURE IF EXISTS gen_benchmark_orders_100k;
DELIMITER $$
CREATE PROCEDURE gen_benchmark_orders_100k()
BEGIN
    DECLARE i INT DEFAULT 1;
    DECLARE m_id BIGINT;
    DECLARE st INT;
    DECLARE del_st INT;
    DECLARE ord_time DATETIME;
    DECLARE amt DECIMAL(10, 2);

    SET autocommit = 0;
    WHILE i <= 100000 DO
        -- 模拟 10 个商户均匀分布（1001 ~ 1010）
        SET m_id = 1001 + (i % 10);
        -- 使用 (i DIV 10) % 6 避免与 i % 10 同余，确保每个商户均匀覆盖 0~5 全部 6 种状态
        SET st = (i DIV 10) % 6;
        -- 约 5% 逻辑删除订单（使用素数除数 13 打破周期重合）
        SET del_st = IF((i DIV 13) % 20 = 0, 1, 0);
        -- 分布于 2026 年全年 365 天（素数步长均匀散布全年）
        SET ord_time = DATE_ADD('2026-01-01 00:00:00', INTERVAL ((i * 7919) % 31536000) SECOND);
        SET amt = 50.00 + (i % 950);

        INSERT INTO oms_order (
            merchant_id, order_sn, member_username, total_amount, pay_amount,
            status, delete_status, create_time
        ) VALUES (
            m_id,
            CONCAT('BM2026', LPAD(i, 8, '0')),
            CONCAT('user_', i % 5000),
            amt,
            amt,
            st,
            del_st,
            ord_time
        );

        IF i % 2000 = 0 THEN
            COMMIT;
        END IF;
        SET i = i + 1;
    END WHILE;
    COMMIT;
    SET autocommit = 1;
END$$
DELIMITER ;

-- 1. 执行造数（预计 3~8 秒）
-- CALL gen_benchmark_orders_100k();
-- ANALYZE TABLE oms_order;

-- 2. 实验组 A（无联合索引基线）：先删除联合索引，执行 EXPLAIN ANALYZE 并记录 rows 与耗时
-- ALTER TABLE oms_order DROP INDEX idx_order_merchant_del_status_time;
-- ALTER TABLE oms_order DROP INDEX idx_order_merchant_del_time;
-- EXPLAIN ANALYZE
-- SELECT COUNT(*) AS order_count, COALESCE(SUM(pay_amount), 0) AS total_pay_amount
-- FROM oms_order
-- WHERE merchant_id = 1001
--   AND delete_status = 0
--   AND status = 1
--   AND create_time >= '2026-11-01 00:00:00'
--   AND create_time <  '2026-12-01 00:00:00';

-- 3. 实验组 B（加回联合索引）：重建最左前缀联合索引，执行同一条 SQL 对比扫描行数与耗时
-- ALTER TABLE oms_order ADD INDEX idx_order_merchant_del_status_time (merchant_id, delete_status, status, create_time);
-- ALTER TABLE oms_order ADD INDEX idx_order_merchant_del_time (merchant_id, delete_status, create_time);
-- ANALYZE TABLE oms_order;
-- EXPLAIN ANALYZE
-- SELECT COUNT(*) AS order_count, COALESCE(SUM(pay_amount), 0) AS total_pay_amount
-- FROM oms_order
-- WHERE merchant_id = 1001
--   AND delete_status = 0
--   AND status = 1
--   AND create_time >= '2026-11-01 00:00:00'
--   AND create_time <  '2026-12-01 00:00:00';

-- 4. 负例对照：对索引列使用 DATE(create_time) 导致索引截断
-- EXPLAIN ANALYZE
-- SELECT COUNT(*) FROM oms_order
-- WHERE merchant_id = 1001 AND delete_status = 0 AND status = 1
--   AND DATE(create_time) BETWEEN '2026-11-01' AND '2026-11-30';
