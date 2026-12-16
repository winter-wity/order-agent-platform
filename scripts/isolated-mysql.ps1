# Run in a separate PowerShell process. Only a newly initialized instance is used.
param([string]$Bin = 'C:\Program Files\MySQL\MySQL Server 8.0\bin')
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')
$root = (New-Item -ItemType Directory -Force -Path ("target/mysql-" + [guid]::NewGuid().ToString('N'))).FullName
$dir = Join-Path $root 'db'
$init = Join-Path $root 'init.sql'
$secret = [guid]::NewGuid().ToString('N')
$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
$listener.Start()
$port = $listener.LocalEndpoint.Port
$listener.Stop()
$exe = Join-Path $Bin 'mysqld.exe'
& $exe --no-defaults --initialize-insecure "--datadir=$dir" --innodb-buffer-pool-size=64M --console
if ($LASTEXITCODE) { throw 'MySQL initialization failed' }
[IO.File]::WriteAllText($init,"ALTER USER 'root'@'localhost' IDENTIFIED BY '$secret';")
$log = Join-Path $root 'mysql.log'
$server = Start-Process -WindowStyle Hidden -PassThru -FilePath $exe -ArgumentList @('--no-defaults', "--datadir=$dir", "--init-file=$init", '--bind-address=127.0.0.1', "--port=$port", '--mysqlx=OFF','--skip-log-bin','--innodb-buffer-pool-size=64M','--console') -RedirectStandardError $log
try {
    $env:MYSQL_PWD=$secret
    $opts = @('--no-defaults','--protocol=tcp','-h127.0.0.1',"-P$port",'-uroot')
    for ($i=0;$i -lt 60;$i++) {
        if ($server.HasExited) { Get-Content $log -Tail 10; throw 'Test server stopped' }
        if ((Get-Content $log -Raw) -match 'ready for connections') { break }
        Start-Sleep -Milliseconds 500
    }
    if ($i -eq 60) { throw 'Test server timed out' }
    & (Join-Path $Bin 'mysql.exe') @opts --default-character-set=utf8mb4 '--execute=source src/main/resources/sql/init-mysql.sql'
    if ($LASTEXITCODE) { throw 'Schema initialization failed' }
    $env:SPRING_PROFILES_ACTIVE='mysql'
    $env:SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:$port/order_agent?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai"
    $env:SPRING_READONLY_DATASOURCE_URL=$env:SPRING_DATASOURCE_URL
    $env:DB_APP_USERNAME='root'
    $env:DB_APP_PASSWORD=$secret
    $env:RUN_ISOLATED_MYSQL='true'
    $env:JAVA_HOME=Split-Path -Parent (Split-Path -Parent (Get-Command java.exe).Source)
    & mvn.cmd -o -B test '-Dtest=OrderLoadTest' '-Dmybatis.configuration.log-impl=org.apache.ibatis.logging.nologging.NoLoggingImpl'
    if ($LASTEXITCODE) { throw 'Benchmark failed' }
} finally {
    if (!$server.HasExited) {
        & (Join-Path $Bin 'mysqladmin.exe') @opts shutdown
        if (!$server.WaitForExit(12000)) { $server.Kill() }
    }
    Remove-Item -LiteralPath $init
    Remove-Item Env:MYSQL_PWD, Env:DB_APP_PASSWORD, Env:RUN_ISOLATED_MYSQL -ErrorAction SilentlyContinue
}
