@echo off
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-dev.ps1"
if errorlevel 1 (
  echo Startup failed. Read the error above.
  pause
)
