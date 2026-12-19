@echo off
setlocal EnableExtensions
title WiFiCam - Pasang script OBS
set "SRC=%~dp0wificam_setup.lua"
set "DESTDIR=%APPDATA%\obs-studio\scripts\wificam"
set "DEST=%DESTDIR%\wificam_setup.lua"
set "SIG=WiFiCam untuk OBS"

echo.
echo === WiFiCam: pasang script OBS ===
echo.

if not exist "%SRC%" goto nosrc
findstr /C:"%SIG%" "%SRC%" >nul 2>&1
if errorlevel 1 goto badsrc
if not exist "%APPDATA%\obs-studio" goto noobs

if not exist "%DESTDIR%" mkdir "%DESTDIR%" 2>nul
if not exist "%DESTDIR%" goto copyfail

if not exist "%DEST%" goto docopy
fc /b "%SRC%" "%DEST%" >nul 2>&1
if not errorlevel 1 goto uptodate
copy /Y "%DEST%" "%DEST%.bak" >nul 2>&1
echo Versi lama ditemukan, disimpan sebagai wificam_setup.lua.bak lalu diperbarui.

:docopy
copy /Y "%SRC%" "%DEST%" >nul 2>&1
if errorlevel 1 goto copyfail
echo Berhasil disalin ke:
echo   %DEST%
goto next

:uptodate
echo Script sudah terpasang dan sama dengan versi ini. Tidak ada yang diubah.
echo   %DEST%

:next
echo.
echo Langkah terakhir di OBS (cukup sekali):
echo   1. Tools ^> Scripts
echo   2. Klik tombol +  lalu pilih  wificam_setup.lua
echo   3. Isi IP HP, lalu klik "Buat / perbarui sumber"
echo.
echo Installer ini hanya menyentuh satu file milik WiFiCam di folder di atas.
echo Script OBS lain dan pengaturan OBS lo tidak diubah.
echo.
start "" explorer "%DESTDIR%"
pause
exit /b 0

:nosrc
echo [ERROR] File wificam_setup.lua tidak ada di folder ini.
echo Ekstrak seluruh isi zip dulu, lalu jalankan installer lagi.
pause
exit /b 1

:badsrc
echo [ERROR] File wificam_setup.lua di folder ini bukan script WiFiCam yang dikenal. Tidak ada yang disalin.
pause
exit /b 1

:noobs
echo [ERROR] Folder pengaturan OBS tidak ditemukan:
echo   %APPDATA%\obs-studio
echo Buka OBS sekali sampai jendela utamanya muncul, tutup, lalu jalankan installer lagi.
echo Kalau OBS versi portable, salin wificam_setup.lua secara manual lalu pilih lewat Tools ^> Scripts.
pause
exit /b 1

:copyfail
echo [ERROR] Gagal menyalin file. Coba jalankan lagi.
pause
exit /b 1
