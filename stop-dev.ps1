$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$processFile = Join-Path $root '.data\workbench-dev-pids.json'
if (-not (Test-Path $processFile)) {
    Write-Host 'No one-click service record found. No processes were stopped.' -ForegroundColor Yellow
    exit 0
}
$processIds = @(Get-Content -LiteralPath $processFile -Raw | ConvertFrom-Json)
foreach ($processId in $processIds) {
    $process = Get-CimInstance Win32_Process -Filter "ProcessId = $processId" -ErrorAction SilentlyContinue
    if ($process -and $process.Name -match 'powershell' -and
        $process.CommandLine -match 'run-service\.ps1.*-Service (runtime|backend|frontend)') {
        & taskkill.exe /PID $processId /T /F | Out-Null
    }
}
Remove-Item -LiteralPath $processFile -Force -ErrorAction SilentlyContinue
Write-Host 'Stopped the development services started by the launcher.' -ForegroundColor Green
