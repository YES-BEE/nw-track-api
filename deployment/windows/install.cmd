@echo off
rem start installs/starts services; support exports logs; backup exports the database.
setlocal
set "ACTION=%~1"
if "%ACTION%"=="" set "ACTION=start"
if exist "%LOCALAPPDATA%\Programs\DockerDesktop\resources\bin\docker.exe" set "PATH=%LOCALAPPDATA%\Programs\DockerDesktop\resources\bin;%PATH%"
if exist "%ProgramFiles%\Docker\Docker\resources\bin\docker.exe" set "PATH=%ProgramFiles%\Docker\Docker\resources\bin;%PATH%"
if /I "%ACTION%"=="backup" goto run_backup

if /I "%ACTION%"=="start" goto require_admin
if /I "%ACTION%"=="configure" goto require_admin
if /I "%ACTION%"=="remove" goto require_admin
goto run_script

:require_admin
net session >nul 2>&1
if %errorlevel% equ 0 goto run_script
set "NWTRACK_TAILSCALE_PREPARED="
if /I "%ACTION%"=="start" goto prepare_tailscale
if /I not "%ACTION%"=="remove" goto request_admin
:prepare_tailscale
if not exist "%ProgramFiles%\Tailscale\tailscale.exe" goto request_admin
echo Preparing Tailscale in the signed-in Windows session...
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install.ps1" %* -TailscaleUserSetup
if errorlevel 1 (
  echo Tailscale setup failed. Review the error above and retry from the Windows account signed in to Tailscale.
  exit /b 1
)
set "NWTRACK_TAILSCALE_PREPARED=-TailscalePrepared"
:request_admin
echo Requesting Windows Administrator approval...
set "NWTRACK_INSTALL_ADMIN=%~dp0install-admin.cmd"
set "NWTRACK_INSTALL_ARGS=%* %NWTRACK_TAILSCALE_PREPARED%"
powershell.exe -NoProfile -ExecutionPolicy Bypass -Command "$launch = @{FilePath=$env:NWTRACK_INSTALL_ADMIN; Verb='RunAs'; Wait=$true; PassThru=$true}; if (-not [string]::IsNullOrWhiteSpace($env:NWTRACK_INSTALL_ARGS)) { $launch.ArgumentList=$env:NWTRACK_INSTALL_ARGS }; $process=Start-Process @launch; exit $process.ExitCode"
if errorlevel 1 (
  echo Administrator setup failed or approval was cancelled. Review the administrator window above.
  exit /b 1
)
if defined NWTRACK_TAILSCALE_PREPARED if /I "%ACTION%"=="start" (
  echo Finishing Tailscale setup in the signed-in Windows session...
  powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install.ps1" %* -TailscaleUserFinalize
  if errorlevel 1 (
    echo Tailscale setup failed. Review the error above.
    exit /b 1
  )
  echo Tailscale setup completed. Press any key to close this window.
  pause >nul
)
exit /b 0

:run_script
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install.ps1" %*
exit /b %errorlevel%

:run_backup
rem Pass the directory as data, avoiding Windows native quoting of a trailing \.
set "NWTRACK_BACKUP_DIRECTORY="
if "%~2"=="" goto execute_backup
if /I not "%~2"=="-BackupDirectory" goto backup_usage
if "%~3"=="" goto backup_usage
if not "%~4"=="" goto backup_usage
set "NWTRACK_BACKUP_DIRECTORY=%~3"
:execute_backup
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install.ps1" backup
exit /b %errorlevel%
:backup_usage
echo Usage: install.cmd backup [-BackupDirectory "E:\NWTrack-Backups"]
exit /b 1
