@echo off
setlocal
set "TARGET=%APPDATA%\MouseBridge\MouseBridge-Receiver.exe"
if exist "%TARGET%" (
  "%TARGET%" --stop >nul 2>&1
  timeout /t 1 /nobreak >nul
)
taskkill /f /im MouseBridge-Receiver.exe >nul 2>&1
reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v MouseBridge /f >nul 2>&1
netsh advfirewall firewall delete rule name="MouseBridge-TCP" >nul 2>&1
netsh advfirewall firewall delete rule name="MouseBridge-UDP" >nul 2>&1
rmdir /s /q "%APPDATA%\MouseBridge" >nul 2>&1
echo MouseBridge removed.
pause
