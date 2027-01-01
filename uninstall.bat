@echo off
setlocal
net session >nul 2>&1
if not errorlevel 1 goto elevated
set "SELF=%~f0"
powershell -NoProfile -Command "Start-Process -Verb RunAs -FilePath $env:SELF"
exit /b 0

:elevated
sc stop Bridge >nul 2>&1
timeout /t 3 /nobreak >nul
sc delete Bridge >nul 2>&1
taskkill /f /im Bridge-Receiver.exe >nul 2>&1
reg delete "HKLM\Software\Microsoft\Windows\CurrentVersion\Run" /v BridgeAdb /f >nul 2>&1
reg delete "HKLM\Software\Bridge" /f >nul 2>&1
reg delete "HKCU\Software\Bridge" /f >nul 2>&1
netsh advfirewall firewall delete rule name="Bridge-TCP" >nul 2>&1
netsh advfirewall firewall delete rule name="Bridge-UDP" >nul 2>&1
rmdir /s /q "%ProgramFiles%\Bridge" >nul 2>&1
del /q "%ProgramData%\Microsoft\Windows\Start Menu\Programs\Bridge.lnk" "%PUBLIC%\Desktop\Bridge.lnk" >nul 2>&1
echo Bridge removed.
pause
