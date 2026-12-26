@echo off
title Allow TimoStream Web (TCP 3000) in Windows Firewall
net session >nul 2>&1
if %errorlevel% neq 0 (
  echo Requesting Administrator permission to add firewall rule for port 3000...
  powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
  exit /b
)
netsh advfirewall firewall delete rule name="TimoStream Web (TCP 3000)" >nul 2>&1
netsh advfirewall firewall add rule name="TimoStream Web (TCP 3000)" dir=in action=allow protocol=TCP localport=3000 profile=any
echo.
echo Done! Android and iPhone on the same Wi-Fi can now open:
echo   http://192.168.1.2:3000
echo.
pause
