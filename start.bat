@echo off
chcp 65001 >nul
cd /d "%~dp0"

set PY=python
where python >nul 2>nul
if errorlevel 1 (
    where py >nul 2>nul
    if errorlevel 1 (
        echo [错误] 没有找到 Python。
        echo 请先安装 Python 3.9 或更高版本，安装时勾选 "Add Python to PATH"。
        echo 下载地址：https://www.python.org/downloads/
        pause
        exit /b 1
    )
    set PY=py -3
)

%PY% main.py %*
if errorlevel 1 pause