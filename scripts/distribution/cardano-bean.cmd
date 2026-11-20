@echo off
rem Copyright 2026 zw3rk pte. ltd.
rem Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
rem Licensed under the Apache License, Version 2.0; see LICENSE at the distribution root.
rem
rem cardano-bean node distribution launcher (Windows): runs bin\cardano-bean.ps1 with the same
rem arguments and returns its exit code. Windows PowerShell 5.1 ships with Windows 10 and later.
powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0cardano-bean.ps1" %*
exit /b %ERRORLEVEL%
