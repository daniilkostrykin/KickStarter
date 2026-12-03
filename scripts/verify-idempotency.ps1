param([string]$GatewayUrl = 'http://localhost:8088')
$ErrorActionPreference = 'Stop'
if ($PSVersionTable.PSVersion.Major -lt 7) { throw 'Нужен PowerShell 7.' }

$session = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
$loginPage = Invoke-WebRequest -WebSession $session -Uri "$GatewayUrl/oauth2/authorization/keycloak"
$action = [Net.WebUtility]::HtmlDecode([regex]::Match($loginPage.Content,
    '<form id="kc-form-login"[^>]*action="([^"]+)"').Groups[1].Value)
if (-not $action) { throw 'Не найдена форма входа Keycloak. Проверьте запуск и realm.' }
$loginCookies = ($loginPage.Headers['Set-Cookie'] | ForEach-Object { ($_ -split ';')[0] }) -join '; '
$null = Invoke-WebRequest -WebSession $session -Method Post -Uri $action `
    -Headers @{Cookie=$loginCookies} -ContentType 'application/x-www-form-urlencoded' `
    -Body @{username='creator';password='creator'}
$null = $session.Headers.Remove('Cookie')

$csrf = Invoke-RestMethod -WebSession $session "$GatewayUrl/bff/csrf"
$key = [guid]::NewGuid().ToString()
$title = "Idempotent Project $key"
$deadline = (Get-Date).AddMonths(2).ToString('yyyy-MM-ddTHH:mm:sszzz')

function Send-Project([string]$Title, [string]$Key, [bool]$IncludeCsrf = $true) {
    $headers = @{}
    if ($Key) { $headers['Idempotency-Key'] = $Key }
    if ($IncludeCsrf) { $headers[$csrf.headerName] = $csrf.token }
    $body = @{
        title       = $Title
        description = 'Автопроверка идемпотентности Lab 8'
        goal        = 50000
        deadline    = $deadline
        authorId    = 1
    } | ConvertTo-Json
    try {
        Invoke-WebRequest -WebSession $session -Method Post -Uri "$GatewayUrl/api/projects/idempotent" `
            -ContentType 'application/json' -Headers $headers -Body $body -SkipHttpErrorCheck
    } finally {
        $null = $session.Headers.Remove('Idempotency-Key')
        $null = $session.Headers.Remove($csrf.headerName)
    }
}

$first = Send-Project $title $key
$repeat = Send-Project $title $key
if ($first.StatusCode -ne 201 -or $repeat.StatusCode -ne 201) {
    throw "Первый вызов ($($first.StatusCode)) и повтор ($($repeat.StatusCode)) должны вернуть 201."
}
if ($repeat.Headers['Idempotency-Replayed'] -ne 'true') { throw 'Повтор не распознан (нет Idempotency-Replayed: true).' }

$a = $first.Content | ConvertFrom-Json
$b = $repeat.Content | ConvertFrom-Json
if ($a.id -ne $b.id -or $a.title -ne $b.title) { throw 'Повтор изменил сохранённый результат.' }

if ((Send-Project 'Different project title' $key).StatusCode -ne 422) { throw 'Изменённое тело должно дать 422.' }
if ((Send-Project $title '').StatusCode -ne 400) { throw 'Отсутствующий ключ должен дать 400.' }
if ((Send-Project $title 'bad-key').StatusCode -ne 400) { throw 'Некорректный ключ должен дать 400.' }
if ((Send-Project $title $key $false).StatusCode -ne 403) { throw 'Ключ не должен обходить CSRF.' }

$projectsResponse = Invoke-RestMethod -WebSession $session "$GatewayUrl/api/projects?size=100"
$projects = if ($projectsResponse._embedded.projects) {
    $projectsResponse._embedded.projects
} elseif ($projectsResponse._embedded.projectResponseList) {
    $projectsResponse._embedded.projectResponseList
} elseif ($projectsResponse.content) {
    $projectsResponse.content
} else { @() }

if (@($projects | Where-Object title -eq $title).Count -ne 1) {
    throw 'Создано больше одного проекта с тем же названием.'
}

[pscustomobject]@{
    Status     = 'OK'
    ProjectId  = $a.id
    Key        = $key
    Replayed   = $true
    Mismatch   = 422
    MissingKey = 400
    Csrf       = 403
    Effects    = 1
}
