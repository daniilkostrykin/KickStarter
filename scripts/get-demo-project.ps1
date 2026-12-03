param(
    [Parameter(Mandatory)][Microsoft.PowerShell.Commands.WebRequestSession]$Session,
    [string]$GatewayUrl = 'http://localhost:8088'
)
$ErrorActionPreference = 'Stop'
$projectsResponse = Invoke-RestMethod -WebSession $Session -Uri "$GatewayUrl/api/projects"
$projects = if ($projectsResponse._embedded.projects) {
    $projectsResponse._embedded.projects
} elseif ($projectsResponse._embedded.projectResponseList) {
    $projectsResponse._embedded.projectResponseList
} elseif ($projectsResponse.content) {
    $projectsResponse.content
} else { @() }
if ($projects.Count -eq 0) { throw 'В БД нет ни одного проекта. Создайте проект или дождитесь seed-данных.' }
$projects[0]
