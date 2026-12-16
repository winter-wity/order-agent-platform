# Supply an absolute path to a trusted local redis-server executable.
param([Parameter(Mandatory)][string]$RedisExe,[switch]$Full,[switch]$WithMySql)
$ErrorActionPreference='Stop'
Set-Location (Join-Path $PSScriptRoot '..')
$env:TEST_REDIS_EXE=(Resolve-Path -LiteralPath $RedisExe).Path
$env:JAVA_HOME=Split-Path -Parent (Split-Path -Parent (Get-Command java.exe).Source)
$env:AI_LLM_API_KEY=$null
$env:ORDER_AGENT_API_KEY=$null
$env:RUN_SALES_LIVE='false'
$env:SPRING_PROFILES_ACTIVE='h2'
$env:AI_LLM_ENABLED='false'
$env:ORDER_AGENT_PLANNER_ENABLED='false'
$dir=(New-Item -ItemType Directory -Path ("target/redis-"+[guid]::NewGuid().ToString('N'))).FullName
$listener=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
$listener.Start()
$port=$listener.LocalEndpoint.Port
$listener.Stop()
$env:TEST_REDIS_URI="redis://127.0.0.1:$port"
$server=Start-Process -FilePath $env:TEST_REDIS_EXE -ArgumentList "--bind 127.0.0.1 --port $port" -WorkingDirectory $dir -PassThru -WindowStyle Hidden
try {
    Start-Sleep -Milliseconds 800
    if ($server.HasExited) {throw 'Test Redis could not start'}
    if ($WithMySql) {
        $env:CACHE_STATS_REDIS_ENABLED='true'
        $env:CACHE_STATS_REDIS_URI=$env:TEST_REDIS_URI
        & pwsh.exe -NoProfile -File scripts/isolated-mysql.ps1
        if ($LASTEXITCODE) {throw 'MySQL + Redis verification failed'}
        return
    }
    $options=if ($Full) {@()} else {'-Dtest=RedisStatsTest,RedisRecoveryTest'}
    & mvn.cmd -o -B test @options
    if ($LASTEXITCODE) {throw 'Redis verification failed'}
} finally {
    if (!$server.HasExited) { $server.Kill(); $server.WaitForExit() }
}
