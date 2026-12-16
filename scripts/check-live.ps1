# Run in a new pwsh process. Never pass credentials as CLI arguments.
param([switch]$UseRawchat,[switch]$DeepSeek,[switch]$QuestionsOnly)
$ErrorActionPreference='Stop'
Set-Location (Join-Path $PSScriptRoot '..')
if ($UseRawchat -and $DeepSeek) { throw 'Select only one gateway.' }
if ($DeepSeek) {
    $env:AI_LLM_BASE_URL='https://api.deepseek.com/v1'
    $env:AI_LLM_MODEL_NAME='deepseek-flash'
    $env:AI_LLM_API_KEY=Read-Host 'DeepSeek API key (hidden, this process only)' -MaskInput
}
if ($UseRawchat) {
    if (([uri]$env:OPENAI_BASE_URL).Host -ne 'rawchat.cn') {throw 'Unexpected gateway'}
    $env:AI_LLM_API_KEY=$env:OPENAI_API_KEY
    $env:AI_LLM_BASE_URL='https://rawchat.cn/v1'
    $env:AI_LLM_MODEL_NAME='deepseek-chat'
}
if (!$env:AI_LLM_API_KEY -or !$env:AI_LLM_MODEL_NAME -or !$env:AI_LLM_BASE_URL) {
    throw 'Set AI_LLM_API_KEY, AI_LLM_BASE_URL and AI_LLM_MODEL_NAME in the local environment.'
}
$base=$env:AI_LLM_BASE_URL.TrimEnd('/')
$url=[uri]$base
if ($url.Scheme -ne 'https' -or $url.UserInfo -or $url.Query -or $url.Fragment) {throw 'Expected HTTPS API base URL'}
$env:ORDER_AGENT_CHAT_URL="$base/chat/completions"
$env:ORDER_AGENT_API_KEY=$env:AI_LLM_API_KEY
$env:ORDER_AGENT_MODEL=$env:AI_LLM_MODEL_NAME
$payload=@{model=$env:ORDER_AGENT_MODEL;messages=@(@{role='user';content='Reply OK'});max_tokens=5}
if ($DeepSeek) { $payload.thinking=@{type='disabled'} }
$probe=$payload | ConvertTo-Json -Depth 4
try {
    $reply=Invoke-RestMethod -Method Post -Uri $env:ORDER_AGENT_CHAT_URL -ContentType 'application/json' -Body $probe -Headers @{Authorization="Bearer $env:AI_LLM_API_KEY"} -MaximumRedirection 0 -TimeoutSec 20
} catch {
    throw "Gateway preflight failed ($($_.Exception.GetType().Name) $($_.Exception.Response.StatusCode)). Benchmark stopped."
}
if (!$reply.choices[0].message) { throw 'No Chat Completions response. Stopped.' }
$env:JAVA_HOME=Split-Path -Parent (Split-Path -Parent (Get-Command java.exe).Source)
$env:SPRING_PROFILES_ACTIVE='h2'
$env:AI_LLM_ENABLED='false'
$env:ORDER_AGENT_PLANNER_ENABLED='false'
$env:RUN_SALES_LIVE='true'
$tests='LiveLlmBenchmarkTest#runLiveLlm10CaseBenchmark'
$reports=@('hardening.LiveLlmBenchmarkTest')
if (!$QuestionsOnly) {
    $tests+=',SalesPlannerTest#liveComparison'
    $reports+='agent.SalesPlannerTest'
}
& mvn.cmd -o -B test "-Dtest=$tests" '-Dsurefire.failIfNoSpecifiedTests=true'
if ($LASTEXITCODE) {throw 'Benchmark failed. See target/surefire-reports.'}
foreach ($name in $reports) {
    $xml=[xml](Get-Content -Raw -Encoding UTF8 "target/surefire-reports/TEST-com.fitllm.orderagent.$name.xml")
    if ($xml.testsuite.tests -ne '1' -or $xml.testsuite.skipped -ne '0') {throw "Test skipped: $name"}
}
if (!$QuestionsOnly) {Get-Content target/sales-live.txt}
