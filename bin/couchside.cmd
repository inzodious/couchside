@echo off
rem couchside on Windows: runs couchside.ps1 beside this file (put bin\ on PATH to type "couchside uplink").
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0couchside.ps1" %*
