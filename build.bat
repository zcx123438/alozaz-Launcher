@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist build\classes mkdir build\classes
dir /s /b src\*.java > build\sources.txt
javac --release 17 -d build\classes @build\sources.txt
if errorlevel 1 exit /b 1
xcopy /E /I /Y web build\classes\web >nul
jar --create --file build\aloxaz-launcher.jar --main-class com.aloxaz.launcher.Main -C build\classes .
echo 构建完成：build\aloxaz-launcher.jar
