-- 商品分析演示数据，依赖订单演示数据中的 ID 1 至 8。只在演示数据库中执行一次。
INSERT INTO pms_product (id, name) VALUES
(101, '通勤耳机'), (102, '便携音箱'), (103, '桌面支架'), (104, '充电线'), (105, '键盘');

-- 10 月到 11 月：耳机 20 -> 8，音箱 12 -> 3，支架 10 -> 6，键盘 4 -> 0。
-- 耳机在订单 1 有两条明细，查状态分布时必须只计为一笔订单。
INSERT INTO oms_order_item (id, order_id, product_id, product_quantity) VALUES
(1, 8, 101, 20), (2, 8, 102, 12), (3, 8, 103, 10), (4, 8, 105, 4),
(5, 1, 101, 2), (6, 1, 101, 1), (7, 2, 101, 3), (8, 5, 101, 2),
(9, 3, 102, 3), (10, 6, 103, 6), (11, 2, 104, 5),
(12, 4, 101, 100), (13, 7, 101, 100);

-- 仅填充上面这批 H2 样例的下单快照。真实订单在创建时写入快照。
UPDATE oms_order_item i
SET (product_name, product_category, product_price) =
    (SELECT p.name, p.category_name, p.price FROM pms_product p
     WHERE p.id = i.product_id AND p.merchant_id = i.merchant_id)
WHERE i.merchant_id = 1001 AND i.id BETWEEN 1 AND 13;
