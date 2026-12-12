@echo off
title filetransfer - Zero-Knowledge Relay Server
echo ========================================================
echo   filetransfer - May chu chuyen tiep Zero-Knowledge Relay
echo   Cam ket bao mat: Chuyen tiep RAM, khong ghi dia
echo ========================================================
echo.
cd /d "%~dp0"
where go >nul 2>nul
if %errorlevel%==0 (
    echo Dang bien dich ban moi nhat tu source Go...
    go build -o relay.exe ./cmd/relay
    if %errorlevel% neq 0 (
        echo [CANH BAO] Bien dich that bai, thu chay go run...
        go run cmd/relay/main.go -addr :8080
        pause
        exit /b
    )
)
if exist relay.exe (
    echo Dang khoi dong relay.exe tren cong 8080 ^(UDP discovery: 8081^)...
    relay.exe -addr :8080
) else (
    echo Khong tim thay relay.exe hoac trinh bien dich Go!
)
pause
