@echo off
title filetransfer - Cloudflare Tunnel Quickstart
echo ========================================================
echo   filetransfer - Cloudflare Tunnel (Internet Relay)
echo   Public URL cho 2 thiet bi khac hoan toan mang Wi-Fi / 4G
echo ========================================================
echo.
cd /d "%~dp0"
if not exist cloudflared.exe (
    echo [LOI] Khong tim thay cloudflared.exe trong thu muc server!
    echo Vui long kiem tra lai tep cloudflared.exe.
    pause
    exit /b 1
)

echo [1/2] Kiem tra ket noi Relay Server tai cong 8080...
echo [2/2] Dang khoi tao duong ham Cloudflare Tunnel toi http://localhost:8080...
echo.
echo =========================================================================
echo [HUONG DAN]:
echo 1. Cho mot vai giay de Cloudflare cap phat duong dan TryCloudflare mien phi.
echo 2. Tim dong co dang: https://*.trycloudflare.com
echo 3. Mo App Android -^> Cai dat (Settings) -^> Dan link vao "Custom Relay Host"
echo =========================================================================
echo.

cloudflared.exe tunnel --url http://localhost:8080
pause
