param(
    [string]$GatewayUrl = 'http://localhost:8088',
    [string]$TempoUrl = 'http://localhost:3200'
)
$ErrorActionPreference = 'Stop'
if ($PSVersionTable.PSVersion.Major -lt 7) { throw 'Нужен PowerShell 7.' }

function Assert-Status($Response, [int]$Expected, [string]$Label) {
    if ([int]$Response.StatusCode -ne $Expected) {
        throw "$Label : ожидался $Expected, получен $($Response.StatusCode)"
    }
}

# 1. Проходим тот же Authorization Code flow, что и браузер. Токены BFF не читаются клиентом.
$browser = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
$loginPage = Invoke-WebRequest -WebSession $browser -Uri "$GatewayUrl/oauth2/authorization/keycloak"
$action = [Net.WebUtility]::HtmlDecode([regex]::Match($loginPage.Content,
    '<form id="kc-form-login"[^>]*action="([^"]+)"').Groups[1].Value)
if (-not $action) { throw 'Не найдена форма входа Keycloak. Проверьте запуск и realm.' }

$loginCookies = ($loginPage.Headers['Set-Cookie'] | ForEach-Object { ($_ -split ';')[0] }) -join '; '
$null = Invoke-WebRequest -WebSession $browser -Method Post -Uri $action `
    -Headers @{Cookie=$loginCookies} -ContentType 'application/x-www-form-urlencoded' `
    -Body @{username='creator';password='creator'}
$null = $browser.Headers.Remove('Cookie')
$me = Invoke-RestMethod -WebSession $browser -Uri "$GatewayUrl/bff/me"
if ($me.name -ne 'creator') { throw 'Вход creator не завершился.' }

# 2. Получаем существующий проект
$projectsResponse = Invoke-RestMethod -WebSession $browser -Uri "$GatewayUrl/api/projects"
$projects = if ($projectsResponse._embedded.projects) {
    $projectsResponse._embedded.projects
} elseif ($projectsResponse._embedded.projectResponseList) {
    $projectsResponse._embedded.projectResponseList
} elseif ($projectsResponse.content) {
    $projectsResponse.content
} else {
    @()
}

if ($projects.Count -eq 0) {
    $csrf = Invoke-RestMethod -WebSession $browser -Uri "$GatewayUrl/bff/csrf"
    $headers = @{$csrf.headerName=$csrf.token}
    $projectBody = @{
        title='Trace Demo Project ' + (Get-Random -Minimum 1000 -Maximum 9999);
        description='Demo description for tracing test';
        goal=50000;
        deadline=(Get-Date).AddMonths(1).ToString('yyyy-MM-ddTHH:mm:sszzz');
        authorId=1
    } | ConvertTo-Json
    $project = Invoke-RestMethod -WebSession $browser -Method Post -Uri "$GatewayUrl/api/projects" `
        -ContentType 'application/json' -Headers $headers -Body $projectBody
    $null = $browser.Headers.Remove($csrf.headerName)
} else {
    $project = $projects[0]
}

# 3. Запрос по всей цепочке (Gateway -> kickstarter-rest -> kickstarter-audit-service)
$requestId = [guid]::NewGuid().ToString()
$traceId = [guid]::NewGuid().ToString('N')
$response = Invoke-WebRequest -WebSession $browser -Uri "$GatewayUrl/api/projects/$($project.id)/audit" `
    -Headers @{'X-Request-ID'=$requestId;traceparent="00-$traceId-00f067aa0ba902b7-01"} `
    -SkipHttpErrorCheck
Assert-Status $response 200 'Цепочка аудита'
if (@($response.Headers['X-Request-ID']).Count -ne 1 -or $response.Headers['X-Request-ID'] -ne $requestId) {
    throw 'Request ID потерян или продублирован в ответе.'
}
if (($response.Content | ConvertFrom-Json).projectId -ne $project.id) { throw 'Неверный ответ аудита.' }
$null = $browser.Headers.Remove('traceparent')
$null = $browser.Headers.Remove('X-Request-ID')

# 4. Проверка нормализации невалидного Request ID (замена на полный UUID)
$invalid = Invoke-WebRequest -WebSession $browser -Uri "$GatewayUrl/bff/me" `
    -Headers @{'X-Request-ID'='1-1-1-1-1'} -SkipHttpErrorCheck
Assert-Status $invalid 200 'Локальный endpoint BFF'
if ([string]$invalid.Headers['X-Request-ID'] -notmatch '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$') {
    throw 'Некорректный ID не заменен полным UUID.'
}
$null = $browser.Headers.Remove('X-Request-ID')

# 5. Проверка сохранения Request ID при отказе безопасности (CSRF 403)
$denied = Invoke-WebRequest -WebSession $browser -Method Post -Uri "$GatewayUrl/api/projects" `
    -ContentType 'application/json' -Body '{"title":"No CSRF"}' -SkipHttpErrorCheck
Assert-Status $denied 403 'CSRF'
if (-not $denied.Headers['X-Request-ID']) { throw 'На отказе безопасности нет Request ID.' }

# 6. Проверка раннего отсечения при отсутствии проекта (404 без downstream-вызова)
$missingRequestId = [guid]::NewGuid().ToString()
$missingProjectId = 999999
$missing = Invoke-WebRequest -WebSession $browser `
    -Uri "$GatewayUrl/api/projects/$missingProjectId/audit" `
    -Headers @{'X-Request-ID'=$missingRequestId} -SkipHttpErrorCheck
Assert-Status $missing 404 'Несуществующий проект'
$null = $browser.Headers.Remove('X-Request-ID')

# 7. Запрос трейса из Tempo (ожидание пакетов до 30 секунд)
$trace = $null
for ($attempt=0; $attempt -lt 15; $attempt++) {
    $result = Invoke-WebRequest -Uri "$TempoUrl/api/traces/$traceId" `
        -Headers @{Accept='application/json'} -SkipHttpErrorCheck
    if ($result.StatusCode -eq 200) {
        $trace = $result.Content | ConvertFrom-Json
        $batches = @($trace.batches) + @($trace.resourceSpans)
        $services = @($batches | ForEach-Object { $_.resource.attributes } |
            Where-Object {$_.key -eq 'service.name'} | ForEach-Object {$_.value.stringValue} | Sort-Object -Unique)
        $httpCount = @($batches | ForEach-Object { @($_.scopeSpans) + @($_.instrumentationLibrarySpans) } |
            ForEach-Object { $_.spans } | Where-Object { $_.name -match '(?i)^http ' }).Count
        if (@('kickstarter-gateway','kickstarter-rest','kickstarter-audit-service' |
                Where-Object {$_ -notin $services}).Count -eq 0 -and $httpCount -ge 5) { break }
    }
    Start-Sleep -Seconds 2
}
if (-not $trace -or @('kickstarter-gateway','kickstarter-rest','kickstarter-audit-service' |
        Where-Object {$_ -notin $services}).Count -gt 0) { throw 'Tempo не получил spans всех трех сервисов.' }

function Convert-HexId([string]$Encoded) {
    [Convert]::ToHexString([Convert]::FromBase64String($Encoded)).ToLowerInvariant()
}
$httpSpans = @(foreach ($batch in $batches) {
    $service = ($batch.resource.attributes | Where-Object {$_.key -eq 'service.name'}).value.stringValue
    foreach ($scope in (@($batch.scopeSpans) + @($batch.instrumentationLibrarySpans))) {
        foreach ($span in $scope.spans) {
            if ($span.name -match '(?i)^http ') {
                if ((Convert-HexId $span.traceId) -ne $traceId) { throw 'В дереве разные trace ID.' }
                [pscustomobject]@{Service=$service;Kind=$span.kind;Id=$span.spanId;Parent=$span.parentSpanId}
            }
        }
    }
})
if (($httpSpans.Id | Sort-Object -Unique).Count -ne $httpSpans.Count) { throw 'Span ID дублируются.' }

$gatewayServer = $httpSpans | Where-Object {$_.Service -eq 'kickstarter-gateway' -and $_.Kind -eq 'SPAN_KIND_SERVER'}
$gatewayClient = $httpSpans | Where-Object {$_.Service -eq 'kickstarter-gateway' -and $_.Kind -eq 'SPAN_KIND_CLIENT'}
$restServer = $httpSpans | Where-Object {$_.Service -eq 'kickstarter-rest' -and $_.Kind -eq 'SPAN_KIND_SERVER'}
$restClient = $httpSpans | Where-Object {$_.Service -eq 'kickstarter-rest' -and $_.Kind -eq 'SPAN_KIND_CLIENT'}
$auditServer = $httpSpans | Where-Object {$_.Service -eq 'kickstarter-audit-service' -and $_.Kind -eq 'SPAN_KIND_SERVER'}

if ($httpSpans.Count -ne 5 -or (Convert-HexId $gatewayServer.Parent) -ne '00f067aa0ba902b7' -or
    $gatewayClient.Parent -ne $gatewayServer.Id -or $restServer.Parent -ne $gatewayClient.Id -or
    $restClient.Parent -ne $restServer.Id -or $auditServer.Parent -ne $restClient.Id) {
    throw 'Нарушена parent-child цепочка пяти HTTP spans.'
}

# 8. Проверка структурированных логов
$logDirectory = Join-Path (Split-Path $PSScriptRoot -Parent) 'runtime-logs'
foreach ($service in @('kickstarter-gateway','kickstarter-rest','kickstarter-audit-service')) {
    $path = Join-Path $logDirectory "$service.log"
    if (Test-Path $path) {
        $lines = @(Get-Content -LiteralPath $path | Where-Object {
            $entry = $_ | ConvertFrom-Json
            $entry.requestId -eq $requestId -and $entry.traceId -eq $traceId
        })
        if ($lines.Count -eq 0) { throw "В логах $service нет общего trace ID и request ID." }
    }
}
if (Test-Path (Join-Path $logDirectory 'kickstarter-audit-service.log')) {
    if (Select-String -LiteralPath (Join-Path $logDirectory 'kickstarter-audit-service.log') `
            -SimpleMatch $missingRequestId -Quiet) { throw 'Отсутствующий проект вызвал downstream.' }
}

[pscustomobject]@{
    Status='OK';
    RequestId=$requestId;
    TraceId=$traceId;
    HttpSpans=$httpSpans.Count;
    Services=($services -join ', ')
}
