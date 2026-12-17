param(
    [string]$OutFile = ".\kickstarter-images.tar"
)

$ErrorActionPreference = "Stop"

Write-Host "1. Собираем список всех образов проекта..." -ForegroundColor Cyan
$composeImages = docker compose -f "$PSScriptRoot\..\docker-compose.yml" config --images
$baseImages = @(
    "maven:3.9.9-eclipse-temurin-21",
    "eclipse-temurin:21-jre-alpine",
    "jenkins/jenkins:lts-jdk21"
)

$allImages = ($composeImages + $baseImages) | Select-Object -Unique

Write-Host "2. Проверяем, что базовые образы есть локально..." -ForegroundColor Cyan
foreach ($img in $allImages) {
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    docker image inspect $img *> $null
    $ok = ($LASTEXITCODE -eq 0)
    $ErrorActionPreference = $prevEap
    if (-not $ok) {
        Write-Host "   Скачиваем недостающий образ: $img" -ForegroundColor Yellow
        docker pull $img
    }
}

Write-Host "3. Сохраняем $($allImages.Count) образов в $OutFile (это займет 1-3 минуты)..." -ForegroundColor Cyan
docker save -o $OutFile @allImages

$sizeMB = [math]::Round((Get-Item $OutFile).Length / 1MB, 1)
Write-Host "Готово! Архив: $OutFile ($sizeMB MB)" -ForegroundColor Green
Write-Host "На униковский ПК скопируй папку KickStarter (вместе с .git) и файл $OutFile." -ForegroundColor Green
