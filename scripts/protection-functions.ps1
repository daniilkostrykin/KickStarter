function Get-ProtectionState {
    $text = (Invoke-WebRequest http://localhost:9080/actuator/prometheus).Content
    foreach ($state in @('closed','open','half_open')) {
        if ($text -match ('(?m)^kickstarter_audit_breaker_state\{[^}]*state="'+$state+'"[^}]*\}\s+1(?:\.0)?\s*$')) {
            return $state
        }
    }
    throw 'Нет состояния breaker в метриках. Проверьте запуск kickstarter-rest.'
}

function Get-JourneyAttempts([string]$RequestId) {
    $file = Join-Path (Split-Path $PSScriptRoot -Parent) 'runtime-logs/kickstarter-rest.log'
    @(Get-Content -LiteralPath $file | ForEach-Object { $_ | ConvertFrom-Json } |
        Where-Object { $_.requestId -eq $RequestId -and $_.event -eq 'audit.attempt' }).Count
}

function Wait-ProtectionRecovery {
    param([string]$GatewayUrl, $Session, [string]$ProjectId)
    for ($i = 0; $i -lt 20; $i++) {
        $value = & "$PSScriptRoot/invoke-audit.ps1" -GatewayUrl $GatewayUrl -Session $Session -ProjectId $ProjectId
        if ($value.StatusCode -eq 200 -and -not $value.Body.degraded -and (Get-ProtectionState) -eq 'closed') {
            return $value
        }
        Start-Sleep -Seconds 1
    }
    throw 'Защита не вернулась в CLOSED. Проверьте NORMAL, сеть и профиль приложения.'
}
