@echo off
setlocal
if "%~1"=="elevated" goto elevated
if not exist "%~dp0Bridge-Receiver.exe" goto missing
net session >nul 2>&1
if not errorlevel 1 goto elevated
echo Allow the Windows prompt. Bridge installs a service so it also works on the lock screen.
set "SELF=%~f0"
powershell -NoProfile -Command "Start-Process -Verb RunAs -Wait -FilePath $env:SELF -ArgumentList 'elevated'"
if not exist "%ProgramFiles%\Bridge\Bridge-Receiver.exe" goto cancelled
rem Started here, without administrator rights, for USB with adb.
start "" "%ProgramFiles%\Bridge\Bridge-Receiver.exe" --adb
exit /b 0

:elevated
set "DEST=%ProgramFiles%\Bridge"
set "TARGET=%ProgramFiles%\Bridge\Bridge-Receiver.exe"
rem Remove older versions, which ran as an ordinary program.
sc stop Bridge >nul 2>&1
timeout /t 3 /nobreak >nul
taskkill /f /im Bridge-Receiver.exe >nul 2>&1
taskkill /f /im MouseBridge-Receiver.exe >nul 2>&1
reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v Bridge /f >nul 2>&1
reg delete "HKCU\Software\Microsoft\Windows\CurrentVersion\Run" /v MouseBridge /f >nul 2>&1
rmdir /s /q "%APPDATA%\Bridge" >nul 2>&1

if not exist "%DEST%" mkdir "%DEST%"
copy /Y "%~dp0Bridge-Receiver.exe" "%TARGET%" >nul
if errorlevel 1 goto failed
sc query Bridge >nul 2>&1
if errorlevel 1 sc create Bridge binPath= "\"%TARGET%\" --service" start= auto DisplayName= "Bridge receiver" >nul
sc failure Bridge reset= 60 actions= restart/5000 >nul
reg add "HKLM\Software\Microsoft\Windows\CurrentVersion\Run" /v BridgeAdb /t REG_SZ /d "\"%TARGET%\" --adb" /f >nul

for %%N in (MouseBridge-TCP MouseBridge-UDP Bridge-TCP Bridge-UDP) do netsh advfirewall firewall delete rule name="%%N" >nul 2>&1
netsh advfirewall firewall add rule name="Bridge-TCP" dir=in action=allow program="%TARGET%" protocol=TCP localport=5000 remoteip=localsubnet >nul
netsh advfirewall firewall add rule name="Bridge-UDP" dir=in action=allow program="%TARGET%" protocol=UDP localport=5001 remoteip=localsubnet >nul

sc start Bridge >nul
if errorlevel 1 goto failed
rem "Bridge" in the Start menu and on the desktop opens the window with the code.
powershell -NoProfile -Command "$s = New-Object -ComObject WScript.Shell; foreach ($d in 'CommonPrograms', 'CommonDesktopDirectory') { $l = $s.CreateShortcut((Join-Path ([Environment]::GetFolderPath($d)) 'Bridge.lnk')); $l.TargetPath = $env:TARGET; $l.Save() }" >nul 2>&1
start "" "%TARGET%"
echo.
echo Bridge is running. Type the 4-digit code from the Bridge window into your phone.
timeout /t 5 >nul
exit /b 0

:missing
echo Bridge-Receiver.exe is missing. Extract the whole zip and run again.
pause
exit /b 1

:cancelled
echo Bridge was not installed.
pause
exit /b 1

:failed
echo Could not install Bridge.
pause
exit /b 1
