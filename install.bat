@echo off
setlocal
set "DEST=%APPDATA%\MouseBridge"
set "SOURCE=%~dp0MouseBridge-Receiver.exe"
set "TARGET=%DEST%\MouseBridge-Receiver.exe"
if not exist "%SOURCE%" (
  echo MouseBridge-Receiver.exe is missing.
  echo Download the Windows receiver artifact and place it beside this script.
  pause
  exit /b 1
)
if not exist "%DEST%" mkdir "%DEST%"
copy /Y "%SOURCE%" "%TARGET%" >nul || exit /b 1
netsh advfirewall firewall add rule name="MouseBridge-TCP" dir=in action=allow protocol=TCP localport=5000 profile=private >nul
netsh advfirewall firewall add rule name="MouseBridge-UDP" dir=in action=allow protocol=UDP localport=5001 profile=private >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v MouseBridge /t REG_SZ /d "\"%TARGET%\"" /f >nul
start "" "%TARGET%"
echo MouseBridge installed. Firewall rules may require running this script as Administrator.
pause
