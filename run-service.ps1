param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('runtime', 'backend', 'frontend')]
    [string]$Service
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path

switch ($Service) {
    'runtime' {
        Set-Location (Join-Path $root 'ai-runtime')
        & (Join-Path $root '.venv\Scripts\python.exe') -m uvicorn app.main:app --host 127.0.0.1 --port 8000
    }
    'backend' {
        Set-Location (Join-Path $root 'backend')
        & '.\mvnw.cmd' spring-boot:run
    }
    'frontend' {
        Set-Location (Join-Path $root 'frontend')
        & npm.cmd run dev -- --host 127.0.0.1 --strictPort
    }
}

if ($LASTEXITCODE -ne 0) {
    Write-Host "$Service exited with code $LASTEXITCODE. Check the error above." -ForegroundColor Red
}
