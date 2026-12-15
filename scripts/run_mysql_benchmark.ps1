param(
    [Parameter(Mandatory = $true)]
    [string]$RootPassword,
    [string]$AppPassword = $env:DB_APP_PASSWORD,
    [string]$ReadOnlyPassword = $env:DB_RO_PASSWORD,
    [string]$MysqlExe = "C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe",
    [string]$HostName = "127.0.0.1",
    [int]$Port = 3306,
    [switch]$ConfirmTruncate
)

$ErrorActionPreference = "Stop"

# 安全防误删保护：禁止在非本机环境运行，且必须显式传入 -ConfirmTruncate 才允许清空基准表
if ($HostName -notin @("127.0.0.1", "localhost")) {
    throw "安全拒绝：基准造数脚本仅允许在本地测试库（127.0.0.1 / localhost）执行，当前 HostName=$HostName"
}
if (-not $ConfirmTruncate) {
    throw "安全拒绝：该脚本将执行 TRUNCATE TABLE order_agent.oms_order 清空数据，确认目标为隔离基准库后请显式传入 -ConfirmTruncate"
}
if ([string]::IsNullOrWhiteSpace($AppPassword) -or [string]::IsNullOrWhiteSpace($ReadOnlyPassword)) {
    throw "请通过参数 -AppPassword / -ReadOnlyPassword 或环境变量 DB_APP_PASSWORD / DB_RO_PASSWORD 提供账号口令，禁止硬编码明文密码"
}

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectDir = Split-Path -Parent $scriptDir
$initSql = Join-Path $projectDir "src\main\resources\sql\init-mysql.sql"
$benchSql = Join-Path $projectDir "src\main\resources\sql\benchmark-mysql-100k.sql"

function Escape-SqlString([string]$Val) {
    return $Val.Replace("'", "''")
}

function Invoke-MySql([string]$User, [string]$Pass, [string]$Sql, [string]$Db = "") {
    $env:MYSQL_PWD = $Pass
    $argsList = @("-h", $HostName, "-P", "$Port", "-u", $User, "--default-character-set=utf8mb4")
    if ($Db -ne "") { $argsList += $Db }
    $argsList += @("-e", $Sql)
    & $MysqlExe @argsList
}

function Invoke-MySqlFile([string]$User, [string]$Pass, [string]$FilePath) {
    $env:MYSQL_PWD = $Pass
    Get-Content -Raw -Encoding UTF8 $FilePath | & $MysqlExe -h $HostName -P $Port -u $User --default-character-set=utf8mb4
}

$safeAppPwd = Escape-SqlString $AppPassword
$safeRoPwd = Escape-SqlString $ReadOnlyPassword

Write-Host "=== 1. 检查 MySQL 版本 ===" -ForegroundColor Cyan
Invoke-MySql "root" $RootPassword "SELECT VERSION() AS mysql_version;"

Write-Host "`n=== 2. 初始化 order_agent 库表与最小权限只读账号 nl2sql_reader ===" -ForegroundColor Cyan
Invoke-MySqlFile "root" $RootPassword $initSql
Invoke-MySql "root" $RootPassword @"
CREATE USER IF NOT EXISTS 'order_app'@'localhost' IDENTIFIED BY '$safeAppPwd';
CREATE USER IF NOT EXISTS 'order_app'@'127.0.0.1' IDENTIFIED BY '$safeAppPwd';
ALTER USER 'order_app'@'localhost' IDENTIFIED BY '$safeAppPwd';
ALTER USER 'order_app'@'127.0.0.1' IDENTIFIED BY '$safeAppPwd';
GRANT SELECT, INSERT, UPDATE, DELETE ON order_agent.* TO 'order_app'@'localhost';
GRANT SELECT, INSERT, UPDATE, DELETE ON order_agent.* TO 'order_app'@'127.0.0.1';

CREATE USER IF NOT EXISTS 'nl2sql_reader'@'localhost' IDENTIFIED BY '$safeRoPwd';
CREATE USER IF NOT EXISTS 'nl2sql_reader'@'127.0.0.1' IDENTIFIED BY '$safeRoPwd';
ALTER USER 'nl2sql_reader'@'localhost' IDENTIFIED BY '$safeRoPwd';
ALTER USER 'nl2sql_reader'@'127.0.0.1' IDENTIFIED BY '$safeRoPwd';
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'nl2sql_reader'@'localhost';
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'nl2sql_reader'@'127.0.0.1';
GRANT SELECT ON order_agent.oms_order TO 'nl2sql_reader'@'localhost', 'nl2sql_reader'@'127.0.0.1';
GRANT SELECT ON order_agent.oms_order_item TO 'nl2sql_reader'@'localhost', 'nl2sql_reader'@'127.0.0.1';
GRANT SELECT ON order_agent.pms_product TO 'nl2sql_reader'@'localhost', 'nl2sql_reader'@'127.0.0.1';
FLUSH PRIVILEGES;
"@

Write-Host "`n=== 3. 验证 MySQL 8 内核级只读账号权限（实测拒绝 DELETE 与查询审计表） ===" -ForegroundColor Cyan
Invoke-MySql "nl2sql_reader" $ReadOnlyPassword "SELECT 'READ_OMS_ORDER_OK' AS check_item, COUNT(*) AS cnt FROM oms_order;" "order_agent"

$ErrorActionPreference = "Continue"
Write-Host "测试 nl2sql_reader 执行 DELETE（预期被 MySQL 拒绝 ERROR 1142）：" -ForegroundColor Yellow
$env:MYSQL_PWD = $ReadOnlyPassword
& $MysqlExe -h $HostName -P $Port -u nl2sql_reader order_agent -e "DELETE FROM oms_order WHERE id = 1;" 2>&1

Write-Host "测试 nl2sql_reader 查询 ai_tool_call_log（预期被 MySQL 拒绝 ERROR 1142）：" -ForegroundColor Yellow
& $MysqlExe -h $HostName -P $Port -u nl2sql_reader order_agent -e "SELECT * FROM ai_tool_call_log LIMIT 1;" 2>&1
$ErrorActionPreference = "Stop"

Write-Host "`n=== 4. 灌入 100,000 条真实分布订单数据 ===" -ForegroundColor Cyan
Invoke-MySqlFile "root" $RootPassword $benchSql
$sw = [System.Diagnostics.Stopwatch]::StartNew()
Invoke-MySql "root" $RootPassword "TRUNCATE TABLE oms_order; CALL gen_benchmark_orders_100k(); ANALYZE TABLE oms_order;" "order_agent"
$sw.Stop()
Write-Host ("100,000 条订单造数完成，耗时: {0} ms" -f $sw.ElapsedMilliseconds) -ForegroundColor Green
Invoke-MySql "root" $RootPassword "SELECT COUNT(*) AS total_orders, COUNT(DISTINCT merchant_id) AS merchants FROM oms_order;" "order_agent"

$targetSql = @"
SELECT COUNT(*) AS order_count, COALESCE(SUM(pay_amount), 0) AS total_pay_amount
FROM oms_order
WHERE merchant_id = 1001
  AND delete_status = 0
  AND status = 1
  AND create_time >= '2026-11-01 00:00:00'
  AND create_time <  '2026-12-01 00:00:00';
"@

Write-Host "`n=== 5A. 实验组 A：无联合索引（全表扫描基线） ===" -ForegroundColor Cyan
Invoke-MySql "root" $RootPassword "ALTER TABLE oms_order DROP INDEX idx_order_merchant_del_status_time, DROP INDEX idx_order_merchant_del_time; ANALYZE TABLE oms_order;" "order_agent"
Invoke-MySql "root" $RootPassword ("EXPLAIN " + $targetSql) "order_agent"
Invoke-MySql "root" $RootPassword ("EXPLAIN ANALYZE " + $targetSql) "order_agent"

Write-Host "`n=== 5B. 实验组 B：加回联合索引 (merchant_id, delete_status, status, create_time) ===" -ForegroundColor Cyan
Invoke-MySql "root" $RootPassword "ALTER TABLE oms_order ADD INDEX idx_order_merchant_del_status_time (merchant_id, delete_status, status, create_time), ADD INDEX idx_order_merchant_del_time (merchant_id, delete_status, create_time); ANALYZE TABLE oms_order;" "order_agent"
Invoke-MySql "root" $RootPassword ("EXPLAIN " + $targetSql) "order_agent"
Invoke-MySql "root" $RootPassword ("EXPLAIN ANALYZE " + $targetSql) "order_agent"

Write-Host "`n=== 5C. 实验组 C（反面教材）：索引列套 DATE(create_time) 导致范围索引截断 ===" -ForegroundColor Cyan
$badFuncSql = @"
EXPLAIN ANALYZE
SELECT COUNT(*) AS order_count, COALESCE(SUM(pay_amount), 0) AS total_pay_amount
FROM oms_order
WHERE merchant_id = 1001
  AND delete_status = 0
  AND status = 1
  AND DATE(create_time) BETWEEN '2026-11-01' AND '2026-11-30';
"@
Invoke-MySql "root" $RootPassword $badFuncSql "order_agent"

Write-Host "`n=== 实测全部完成！ ===" -ForegroundColor Green
$env:MYSQL_PWD = ""
