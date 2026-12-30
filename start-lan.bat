@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist build\aloxaz-launcher.jar call build.bat
if errorlevel 1 exit /b 1
java -jar build\aloxaz-launcher.jar --lan %*
