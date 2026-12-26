@echo off
title TimoStream Web Server
cd /d "%~dp0"
set PY=C:\Users\Emenjay\AppData\Local\Programs\Python\Python312\python.exe
if exist "%PY%" (
  "%PY%" server.py --port 3000
) else (
  py -3 server.py --port 3000
)
pause
