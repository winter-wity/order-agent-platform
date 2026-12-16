#!/bin/sh
(
set -eu
case "$DB_APP_PASSWORD$DB_RO_PASSWORD" in *[!a-zA-Z0-9]*) exit 1;; esac
export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"
mysql -uroot --default-character-set=utf8mb4 order_agent < /seed/orders.sql
mysql -uroot --default-character-set=utf8mb4 order_agent <<SQL
INSERT INTO pms_product(id,merchant_id,name,category_name,price,stock) VALUES
(101,1001,'通勤耳机','数码外设',199,50),(102,1001,'便携音箱','数码外设',199,50),
(103,1001,'桌面支架','数码外设',199,50),(104,1001,'充电线','数码外设',199,50),(105,1001,'键盘','数码外设',199,50);
INSERT INTO oms_order_item(order_id,merchant_id,product_id,product_name,product_category,product_price,product_quantity)
SELECT t.oid,1001,p.id,p.name,p.category_name,p.price,t.qty FROM (
SELECT 8 oid,101 pid,20 qty UNION ALL SELECT 8,102,12 UNION ALL SELECT 8,103,10 UNION ALL SELECT 8,105,4
UNION ALL SELECT 1,101,2 UNION ALL SELECT 1,101,1 UNION ALL SELECT 2,101,3 UNION ALL SELECT 5,101,2
UNION ALL SELECT 3,102,3 UNION ALL SELECT 6,103,6 UNION ALL SELECT 2,104,5 UNION ALL SELECT 4,101,100 UNION ALL SELECT 7,101,100
) t JOIN pms_product p ON p.id=t.pid;
CREATE USER 'order_app'@'%' IDENTIFIED BY '$DB_APP_PASSWORD';
CREATE USER 'nl2sql_reader'@'%' IDENTIFIED BY '$DB_RO_PASSWORD';
GRANT SELECT,INSERT,UPDATE ON order_agent.* TO 'order_app'@'%';
GRANT SELECT ON order_agent.oms_order TO 'nl2sql_reader'@'%';
GRANT SELECT ON order_agent.oms_order_item TO 'nl2sql_reader'@'%';
GRANT SELECT ON order_agent.pms_product TO 'nl2sql_reader'@'%';
SQL
)
