param([string]$GatewayUrl = 'http://localhost:8088')
$ErrorActionPreference = 'Stop'
if ($PSVersionTable.PSVersion.Major -lt 7) { throw 'Нужен PowerShell 7.' }
$session = & "$PSScriptRoot/open-kickstarter-session.ps1" -GatewayUrl $GatewayUrl
$project = & "$PSScriptRoot/get-demo-project.ps1" -GatewayUrl $GatewayUrl -Session $session
$null = & "$PSScriptRoot/set-network-fault.ps1" -Mode NORMAL
$null = & "$PSScriptRoot/set-diagnostic-mode.ps1" -Mode NORMAL
$results = @(foreach ($i in 1..8) {
    & "$PSScriptRoot/invoke-audit.ps1" -GatewayUrl $GatewayUrl -Session $session -ProjectId $project.id
})
$limited = @($results | Where-Object { $_.StatusCode -eq 200 -and $_.Body.reason -eq 'RATE_LIMIT' }).Count
if ($limited -eq 0) { throw 'Ожидался RATE_LIMIT. Запустите только kickstarter-rest с профилем limiter-demo.' }
# Пропускаем полный период. Точное число допусков в коротком опыте зависит от границы периодов.
Start-Sleep -Seconds 31
$recovered = & "$PSScriptRoot/invoke-audit.ps1" -GatewayUrl $GatewayUrl -Session $session -ProjectId $project.id
if ($recovered.StatusCode -ne 200 -or $recovered.Body.degraded) {
    throw 'После обновления разрешений нормальный ответ не восстановился.'
}
[pscustomobject]@{
    Status      = 'OK'
    RateLimited = $limited
    Recovered   = $recovered.StatusCode
    Degraded    = $recovered.Body.degraded
}
