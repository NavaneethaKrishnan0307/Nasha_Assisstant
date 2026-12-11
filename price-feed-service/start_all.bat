@echo off
REM LoveBot Feed-B + Tunnel launcher
REM Double-click this file. It asks for your API key (nothing is stored in this file),
REM then opens two windows: Feed-B server (port 17861) and the Cloudflare tunnel.
REM Keep both windows open while using live bot prices. Close them (or Ctrl+C) to stop.
title LoveBot Feed-B Launcher
cd /d "%~dp0"

set /p KEY=Enter your Feed-B API key:
if "%KEY%"=="" (
  echo No key entered - starting without key ^(local only, NOT safe for tunnel^).
  set KEY=
)

echo.
echo Starting Feed-B server window...
start "Feed-B Server" powershell -NoExit -ExecutionPolicy Bypass -Command "& '%~dp0start_feed_server.ps1' -ApiKey '%KEY%'"

echo Waiting 4 seconds for the server to come up...
timeout /t 4 /nobreak >nul

echo Starting Cloudflare tunnel window...
start "Feed-B Tunnel" powershell -NoExit -Command "cloudflared tunnel --url http://localhost:17861"

echo.
echo Done. Two windows opened:
echo  1) Feed-B Server - keep it open
echo  2) Feed-B Tunnel  - copy its trycloudflare URL and send it to update Worker secrets if it changed
echo.
pause
