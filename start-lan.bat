@echo off
chcp 65001 >nul
cd /d "%~dp0"
set PY=python
where python >nul 2>nul
if errorlevel 1 (
    where py >nul 2>nul
    if errorlevel 1 (
        echo [错误] 没有找到 Python，请先安装 Python 3.9+。
        pause
        exit /b 1
    )
    set PY=py -3
)
echo 正在以「手机遥控」模式启动：手机连同一个 Wi-Fi，浏览器打开下面打印的地址。
%PY% main.py --lan %*
if errorlevel 1 pause