param(
    [string]$RestUrl = 'http://localhost:18080',
    [string]$KeycloakTokenUrl = 'http://localhost:8085/realms/kickstarter/protocol/openid-connect/token',
    [string]$AuditManagementUrl = 'http://127.0.0.1:9083',
    [string]$RabbitManagementUrl = 'http://localhost:15672',
    [string]$RabbitUser = 'guest',
    [string]$RabbitPass = 'guest'
)

$ErrorActionPreference = 'Stop'

function Get-CreatorToken {
    $resp = Invoke-RestMethod -Method Post -Uri $KeycloakTokenUrl -Headers @{ Host = 'keycloak:8080' } -ContentType 'application/x-www-form-urlencoded' -Body @{
        grant_type    = 'password'
        client_id     = 'kickstarter-bff'
        client_secret = 'kickstarter-bff-secret'
        username      = 'creator'
        password      = 'creator'
    }
    return $resp.access_token
}

function Get-RabbitHeaders {
    $pair = "${RabbitUser}:${RabbitPass}"
    $bytes = [System.Text.Encoding]::ASCII.GetBytes($pair)
    $b64 = [Convert]::ToBase64String($bytes)
    return @{ Authorization = "Basic $b64" }
}

function Get-OutboxRow([long]$ProjectId) {
    $sql = "SELECT id || '|' || COALESCE(published_at::text, '') || '|' || attempt_count || '|' || replace(payload, E'\n', ' ') FROM outbox_events WHERE payload::jsonb->'payload'->>'projectId' = '$ProjectId' ORDER BY occurred_at DESC LIMIT 1;"
    $raw = (& docker compose exec -T kickstarter-postgres psql -U kickstarter_user -d kickstarter_db -t -A -c $sql).Trim()
    if (-not $raw) { return $null }
    $parts = $raw.Split('|', 4)
    return [pscustomobject]@{
        id            = $parts[0]
        published_at  = $parts[1]
        attempt_count = [int]$parts[2]
        payload       = $parts[3]
    }
}

function Get-AuditCount([string]$EventId) {
    $sql = "SELECT count(*) FROM audit_entries WHERE id = '$EventId';"
    $raw = (& docker compose exec -T kickstarter-audit-postgres psql -U audit -d audit -t -A -c $sql).Trim()
    return [int]$raw
}

function Get-DuplicateCount {
    $prom = Invoke-RestMethod "$AuditManagementUrl/actuator/prometheus"
    $m = [regex]::Match($prom, 'kickstarter_audit_events_total\{[^}]*result="duplicate"[^}]*\}\s+([0-9.]+)')
    if ($m.Success) {
        return [double]$m.Groups[1].Value
    }
    return 0.0
}

function Send-RawEvent([string]$PayloadJson, [string]$RoutingKey = 'project.created') {
    $body = @{
        properties       = @{
            content_type  = 'application/json'
            delivery_mode = 2
        }
        routing_key      = $RoutingKey
        payload          = $PayloadJson
        payload_encoding = 'string'
    } | ConvertTo-Json -Depth 5
    $resp = Invoke-RestMethod -Method Post -Uri "$RabbitManagementUrl/api/exchanges/%2F/kickstarter.events/publish" -Headers (Get-RabbitHeaders) -ContentType 'application/json' -Body $body
    if (-not $resp.routed) {
        throw "Сообщение не смаршрутизировано (routed=false)"
    }
}

function New-DemoProject([string]$Suffix, [string]$Token) {
    $headers = @{
        Authorization     = "Bearer $Token"
        'Idempotency-Key' = [guid]::NewGuid().ToString()
    }
    $body = @{
        title       = "Outbox Lab10 $Suffix"
        description = "Verification project"
        goal        = 10000
        deadline    = (Get-Date).AddMonths(2).ToString('yyyy-MM-ddTHH:mm:sszzz')
        authorId    = 1
    } | ConvertTo-Json
    return Invoke-RestMethod -Method Post -Uri "$RestUrl/api/projects/idempotent" -Headers $headers -ContentType 'application/json' -Body $body
}

function Wait-Delivery([long]$ProjectId) {
    $deadline = [datetime]::UtcNow.AddSeconds(70)
    while ([datetime]::UtcNow -lt $deadline) {
        $ev = Get-OutboxRow $ProjectId
        if ($ev -and $ev.published_at -and (Get-AuditCount $ev.id) -eq 1) {
            return $ev
        }
        Start-Sleep -Seconds 1
    }
    throw "Тайм-аут ожидания доставки для projectId=$ProjectId"
}

Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $token = Get-CreatorToken
    $suffix1 = [guid]::NewGuid().ToString().Substring(0, 8)
    $normal = New-DemoProject $suffix1 $token
    $first = Wait-Delivery $normal.id

    try {
        & docker compose stop kickstarter-rabbitmq | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Не удалось остановить RabbitMQ' }
        $suffix2 = [guid]::NewGuid().ToString().Substring(0, 8)
        $offline = New-DemoProject $suffix2 $token
        Start-Sleep -Seconds 2
        $pending = Get-OutboxRow $offline.id
        if (-not $pending -or $pending.published_at) {
            throw 'Во время остановки брокера ожидалась pending-запись в Outbox'
        }
    } finally {
        & docker compose start kickstarter-rabbitmq | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Не удалось запустить RabbitMQ' }
    }

    $recovered = Wait-Delivery $offline.id

    $dupBefore = Get-DuplicateCount
    Send-RawEvent $recovered.payload
    Send-RawEvent $recovered.payload

    $deadline = [datetime]::UtcNow.AddSeconds(20)
    while ((Get-DuplicateCount) -lt ($dupBefore + 2) -and [datetime]::UtcNow -lt $deadline) {
        Start-Sleep -Milliseconds 500
    }
    if ((Get-DuplicateCount) -lt ($dupBefore + 2) -or (Get-AuditCount $recovered.id) -ne 1) {
        throw 'Повторы не подтверждены или дали более одного эффекта'
    }

    $dlqUrl = "$RabbitManagementUrl/api/queues/%2F/q.audit.events.dlq"
    $dlqBefore = (Invoke-RestMethod $dlqUrl -Headers (Get-RabbitHeaders)).messages
    Send-RawEvent '{"invalid":true}'

    $deadline = [datetime]::UtcNow.AddSeconds(25)
    do {
        Start-Sleep -Seconds 1
        $dlqAfter = (Invoke-RestMethod $dlqUrl -Headers (Get-RabbitHeaders)).messages
    } while ($dlqAfter -le $dlqBefore -and [datetime]::UtcNow -lt $deadline)

    if ($dlqAfter -le $dlqBefore) {
        throw 'Некорректное сообщение не обнаружено в DLQ'
    }

    [pscustomobject]@{
        Status             = 'OK'
        NormalEvent        = $first.id
        RecoveredEvent     = $recovered.id
        OutageProject      = $offline.id
        AuditRows          = (Get-AuditCount $recovered.id)
        DuplicatesObserved = 2
        DlqIncrease        = ($dlqAfter - $dlqBefore)
    }
} finally {
    Pop-Location
}
