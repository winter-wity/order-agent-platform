$ErrorActionPreference='Stop'
Set-Location (Join-Path $PSScriptRoot '..')
Get-Command docker -ErrorAction Stop | Out-Null
if (!(Test-Path .env.demo)) {
    'MYSQL_ROOT_PASSWORD','DB_APP_PASSWORD','DB_RO_PASSWORD' | ForEach-Object {
        "$_=" + [guid]::NewGuid().ToString('N')
    } | Set-Content -Encoding ascii .env.demo
}
docker compose --env-file .env.demo up --build -d --wait
if ($LASTEXITCODE) { throw 'Compose startup failed' }
Write-Output 'Local demo: http://localhost:8080'
