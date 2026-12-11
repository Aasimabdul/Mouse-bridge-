@echo off
setlocal
set "DEST=%APPDATA%\MouseBridge"
if not exist "%DEST%" mkdir "%DEST%"
if not exist "%~dp0receiver.exe" (
  echo receiver.exe is missing. Build or download it first.
  pause
  exit /b 1
)
copy /Y "%~dp0receiver.exe" "%DEST%\receiver.exe" >nul || exit /b 1
netsh advfirewall firewall add rule name="MouseBridge-TCP" dir=in action=allow protocol=TCP localport=5000 profile=any >nul
netsh advfirewall firewall add rule name="MouseBridge-UDP" dir=in action=allow protocol=UDP localport=5001 profile=any >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v MouseBridge /t REG_SZ /d "\"%DEST%\receiver.exe\"" /f >nul
start "" "%DEST%\receiver.exe"
echo MouseBridge installed. If firewall rules fail, rerun as Administrator.
pause
