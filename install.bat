@echo off
setlocal
if "%~1"=="firewall" goto firewall
set "DEST=%APPDATA%\Bridge"
set "SOURCE=%~dp0Bridge-Receiver.exe"
set "TARGET=%DEST%\Bridge-Receiver.exe"
if not exist "%SOURCE%" (
  echo Bridge-Receiver.exe is missing. Extract the whole zip and run again.
  pause
  exit /b 1
)

rem Remove the older MouseBridge receiver.
taskkill /f /im MouseBridge-Receiver.exe >nul 2>&1
reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v MouseBridge /f >nul 2>&1

if exist "%TARGET%" "%TARGET%" --stop >nul 2>&1
timeout /t 1 /nobreak >nul
taskkill /f /im Bridge-Receiver.exe >nul 2>&1
if not exist "%DEST%" mkdir "%DEST%"
copy /Y "%SOURCE%" "%TARGET%" >nul || (
  echo Could not copy Bridge-Receiver.exe.
  pause
  exit /b 1
)
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v Bridge /t REG_SZ /d "\"%TARGET%\"" /f >nul

echo.
echo Wi-Fi typing is not encrypted. Allow it only for a home network you trust.
choice /c YN /t 30 /d N /m "Allow Wi-Fi connection"
if errorlevel 2 goto start
set "SELF=%~f0"
echo Allow the Windows prompt to open the firewall for your local network.
powershell -NoProfile -Command "Start-Process -Verb RunAs -Wait -FilePath $env:SELF -ArgumentList 'firewall'"
"%TARGET%" --wifi-on

:start
start "" "%TARGET%"
echo Bridge is running and will start automatically with Windows.
timeout /t 5 >nul
exit /b 0

:firewall
set "TARGET=%APPDATA%\Bridge\Bridge-Receiver.exe"
for %%N in (MouseBridge-TCP MouseBridge-UDP Bridge-TCP Bridge-UDP) do netsh advfirewall firewall delete rule name="%%N" >nul 2>&1
netsh advfirewall firewall add rule name="Bridge-TCP" dir=in action=allow program="%TARGET%" protocol=TCP localport=5000 remoteip=localsubnet >nul
netsh advfirewall firewall add rule name="Bridge-UDP" dir=in action=allow program="%TARGET%" protocol=UDP localport=5001 remoteip=localsubnet >nul
exit /b 0
