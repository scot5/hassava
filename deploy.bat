@echo off
rem Deploy wrapper for Windows: runs deploy.sh in Git Bash.
rem Usage: deploy.bat <target>   (targets come from deploy-devices.yaml)
rem Example: deploy.bat tablet
setlocal
cd /d "%~dp0"

set "GIT_BASH=C:\Program Files\Git\bin\bash.exe"
if not exist "%GIT_BASH%" set "GIT_BASH=C:\Program Files\Git\usr\bin\bash.exe"
if not exist "%GIT_BASH%" (
  echo Git Bash not found. Install Git for Windows or run deploy.sh from Git Bash. 1>&2
  exit /b 1
)

"%GIT_BASH%" -l ./deploy.sh %*
endlocal
