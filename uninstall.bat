@echo off
setlocal
set "TARGET=%APPDATA%\Bridge\Bridge-Receiver.exe"
if exist "%TARGET%" "%TARGET%" --stop >nul 2>&1
timeout /t 1 /nobreak >nul
taskkill /f /im Bridge-Receiver.exe >nul 2>&1
reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v Bridge /f >nul 2>&1
reg delete "HKCU\Software\Bridge" /f >nul 2>&1
rmdir /s /q "%APPDATA%\Bridge" >nul 2>&1
echo Bridge removed. Firewall rules named Bridge-TCP and Bridge-UDP can be deleted as Administrator.
pause
