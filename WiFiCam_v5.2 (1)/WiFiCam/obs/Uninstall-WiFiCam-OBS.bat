@echo off
setlocal EnableExtensions
title WiFiCam - Hapus script OBS
set "DESTDIR=%APPDATA%\obs-studio\scripts\wificam"
set "DEST=%DESTDIR%\wificam_setup.lua"
set "SIG=WiFiCam untuk OBS"

echo.
echo === WiFiCam: hapus script OBS ===
echo.
echo Hapus dulu script dari OBS: Tools ^> Scripts ^> pilih wificam_setup.lua ^> tombol minus.
echo Sumber WiFiCam yang sudah dibuat di scene TIDAK ikut terhapus.
echo Yang dihapus di sini hanya file wificam_setup.lua (dan .bak) milik WiFiCam.
echo.
pause

if not exist "%DEST%" goto nofile
findstr /C:"%SIG%" "%DEST%" >nul 2>&1
if errorlevel 1 goto notours

del /F /Q "%DEST%" >nul 2>&1
if exist "%DEST%.bak" findstr /C:"%SIG%" "%DEST%.bak" >nul 2>&1 && del /F /Q "%DEST%.bak" >nul 2>&1
rem rmdir tanpa /S: hanya menghapus folder kalau sudah kosong, file lain milik pengguna aman
rmdir "%DESTDIR%" >nul 2>&1
echo File script WiFiCam dihapus.
goto end

:nofile
echo Tidak ada script WiFiCam yang perlu dihapus.
goto end

:notours
echo File di lokasi itu bukan script WiFiCam yang dikenal, jadi tidak dihapus:
echo   %DEST%

:end
echo.
pause
exit /b 0
