param(
    [string]$TarFile = ".\kickstarter-images.tar"
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $TarFile)) {
    throw "Не найден файл образов: $TarFile"
}

Write-Host "1. Загружаем Docker-образы из $TarFile (интернет не нужен)..." -ForegroundColor Cyan
docker load -i $TarFile

Write-Host "2. Запускаем все сервисы, Grafana и Jenkins..." -ForegroundColor Cyan
docker compose -f "$PSScriptRoot\..\docker-compose.yml" up -d

Write-Host "Готово! Основные адреса:" -ForegroundColor Green
Write-Host "  Jenkins:  http://localhost:8090  (admin / admin-dev-only)"
Write-Host "  Grafana:  http://localhost:3000  (admin / admin-dev-only)"
Write-Host "  Gateway:  http://localhost:8088"
Write-Host "  REST API: http://localhost:8080"
