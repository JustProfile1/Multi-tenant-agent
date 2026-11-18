param(
    [switch]$NoBrowser
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$processFile = Join-Path $root '.data\workbench-dev-pids.json'

function Test-Port([int]$Port) {
    return @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue).Count -gt 0
}

$occupied = (Test-Port 8000) -or (Test-Port 8080) -or (Test-Port 5173)
if ($occupied) {
    Write-Host 'Port 8000, 8080, or 5173 is already in use. Stop the one-click services with stop-dev.ps1, or stop manually started services with Ctrl+C.' -ForegroundColor Yellow
    exit 1
}

$python = Join-Path $root '.venv\Scripts\python.exe'
$npmCommand = Get-Command npm.cmd -ErrorAction SilentlyContinue
if (-not $npmCommand) { throw 'npm.cmd was not found. Install Node.js first.' }
if (-not (Test-Path (Join-Path $root '.env'))) {
    Copy-Item (Join-Path $root '.env.example') (Join-Path $root '.env')
    Write-Host 'Created .env from .env.example. Add the API keys you need.' -ForegroundColor Yellow
}
if (-not (Test-Path $python)) {
    if (Get-Command py -ErrorAction SilentlyContinue) { & py -3.12 -m venv (Join-Path $root '.venv') }
    elseif (Get-Command python -ErrorAction SilentlyContinue) { & python -m venv (Join-Path $root '.venv') }
    else { throw 'Python was not found. Install Python 3.12 and try again.' }
}
if (-not (Test-Path $python)) { throw 'Could not create the Python virtual environment.' }
& $python -c 'import fastapi, uvicorn'
if ($LASTEXITCODE -ne 0) {
    Write-Host 'Installing Python dependencies...' -ForegroundColor Cyan
    & $python -m pip install -r (Join-Path $root 'ai-runtime\requirements-dev.txt')
    if ($LASTEXITCODE -ne 0) { throw 'Python dependency installation failed.' }
}
if (-not (Test-Path (Join-Path $root 'frontend\node_modules'))) {
    Write-Host 'Installing frontend dependencies...' -ForegroundColor Cyan
    Push-Location (Join-Path $root 'frontend')
    try { & $npmCommand.Source install; if ($LASTEXITCODE -ne 0) { throw 'Frontend dependency installation failed.' } }
    finally { Pop-Location }
}

$javaCandidates = @()
if ($env:JAVA_HOME) { $javaCandidates += $env:JAVA_HOME }
$javaRoots = @(
    (Join-Path $root '.tools'),
    (Join-Path $env:USERPROFILE 'OneDrive\Desktop\githubAgent\.tools'),
    (Join-Path $env:USERPROFILE '.jdks'),
    'C:\Program Files\Java',
    'C:\Program Files\Eclipse Adoptium',
    'C:\Program Files\Microsoft'
)
foreach ($javaRoot in $javaRoots) {
    if (Test-Path $javaRoot) {
        $javaCandidates += Get-ChildItem $javaRoot -Filter javac.exe -File -Recurse -ErrorAction SilentlyContinue |
            ForEach-Object { Split-Path -Parent (Split-Path -Parent $_.FullName) }
    }
}
foreach ($candidate in ($javaCandidates | Select-Object -Unique)) {
    $java = Join-Path $candidate 'bin\java.exe'
    $javac = Join-Path $candidate 'bin\javac.exe'
    if ((Test-Path $java) -and (Test-Path $javac)) {
        # java -version writes to stderr. Windows PowerShell 5.1 turns native
        # stderr into an ErrorRecord, which becomes terminating under Stop.
        # Capture it through .NET so normal version output is not treated as a failure.
        $versionProcess = New-Object System.Diagnostics.Process
        $versionProcess.StartInfo = New-Object System.Diagnostics.ProcessStartInfo
        $versionProcess.StartInfo.FileName = $java
        $versionProcess.StartInfo.Arguments = '-version'
        $versionProcess.StartInfo.UseShellExecute = $false
        $versionProcess.StartInfo.RedirectStandardError = $true
        $versionProcess.StartInfo.RedirectStandardOutput = $true
        $versionProcess.StartInfo.CreateNoWindow = $true
        $null = $versionProcess.Start()
        $versionOutput = $versionProcess.StandardError.ReadToEnd() + $versionProcess.StandardOutput.ReadToEnd()
        $versionProcess.WaitForExit()
        $versionLine = ($versionOutput -split "`r?`n" | Select-Object -First 1).Trim()
        if ($versionLine -match 'version "(\d+)') {
            if ([int]$Matches[1] -ge 17) { $env:JAVA_HOME = $candidate; break }
        }
    }
}
if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) {
    throw 'A valid JDK 17+ was not found. Set JAVA_HOME to an installed JDK and try again.'
}

$processIds = @()
$serviceScript = Join-Path $root 'run-service.ps1'
$runtimeArgs = '-NoExit -ExecutionPolicy Bypass -File "{0}" -Service runtime' -f $serviceScript
$runtimeProcess = Start-Process powershell.exe -PassThru -ArgumentList $runtimeArgs
$processIds += $runtimeProcess.Id
$backendArgs = '-NoExit -ExecutionPolicy Bypass -File "{0}" -Service backend' -f $serviceScript
$backendProcess = Start-Process powershell.exe -PassThru -ArgumentList $backendArgs
$processIds += $backendProcess.Id
$frontendArgs = '-NoExit -ExecutionPolicy Bypass -File "{0}" -Service frontend' -f $serviceScript
$frontendProcess = Start-Process powershell.exe -PassThru -ArgumentList $frontendArgs
$processIds += $frontendProcess.Id
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $processFile) | Out-Null
$processIds | ConvertTo-Json | Set-Content -LiteralPath $processFile

Write-Host 'Started Python Runtime (8000), Java API (8080), and frontend (5173).' -ForegroundColor Green
Write-Host 'Waiting for services before opening http://localhost:5173' -ForegroundColor Cyan
if (-not $NoBrowser) {
    $uiReady = $false
    $apiPortReady = $false
    $runtimePortReady = $false
    for ($attempt = 0; $attempt -lt 120; $attempt++) {
        $uiReady = Test-Port 5173
        $apiPortReady = Test-Port 8080
        $runtimePortReady = Test-Port 8000
        if ($uiReady -and $apiPortReady -and $runtimePortReady) {
            Start-Process 'http://localhost:5173'
            break
        }
        Start-Sleep -Seconds 1
    }
    if (-not ($uiReady -and $apiPortReady -and $runtimePortReady)) {
        Write-Host 'Not all services are ready. Check the PowerShell windows for startup errors.' -ForegroundColor Yellow
    } else {
        Write-Host 'All three services are running.' -ForegroundColor Green
    }
}
