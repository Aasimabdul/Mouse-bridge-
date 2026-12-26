@echo off
setlocal
set "DEST=%APPDATA%\MouseBridge"
set "SOURCE=%~dp0MouseBridge-Receiver.exe"
set "TARGET=%DEST%\MouseBridge-Receiver.exe"
if not exist "%SOURCE%" (
  echo MouseBridge-Receiver.exe is missing.
  echo Place MouseBridge-Receiver.exe beside this script and run again.
  pause
  exit /b 1
)
if exist "%TARGET%" (
  "%TARGET%" --stop >nul 2>&1
  timeout /t 1 /nobreak >nul
  taskkill /f /im MouseBridge-Receiver.exe >nul 2>&1
)
if not exist "%DEST%" mkdir "%DEST%"
copy /Y "%SOURCE%" "%TARGET%" >nul || (
  echo Failed to copy MouseBridge-Receiver.exe.
  pause
  exit /b 1
)
rem Replace old rules so USB tethering works even if Windows sets the USB link to Public.
rem The receiver itself rejects Wi-Fi, LAN, and non-USB peers in software.
netsh advfirewall firewall delete rule name="MouseBridge-TCP" >nul 2>&1
netsh advfirewall firewall delete rule name="MouseBridge-UDP" >nul 2>&1
netsh advfirewall firewall add rule name="MouseBridge-TCP" dir=in action=allow program="%TARGET%" protocol=TCP localport=5000 remoteip=localsubnet profile=private,public >nul 2>&1
netsh advfirewall firewall add rule name="MouseBridge-UDP" dir=in action=allow program="%TARGET%" protocol=UDP localport=5001 remoteip=localsubnet profile=private,public >nul 2>&1
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v MouseBridge /t REG_SZ /d "\"%TARGET%\"" /f >nul
start "" "%TARGET%"
echo MouseBridge USB Receiver installed and running silently in the background.
echo Note: ADB reverse over USB requires no firewall rule. USB tethering firewall rules require running as Administrator once.
pause
