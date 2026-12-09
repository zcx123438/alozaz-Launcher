#!/bin/bash
# Aloxaz Launcher（macOS）
cd "$(dirname "$0")" || exit 1
if ! command -v python3 >/dev/null 2>&1; then
  echo "没有找到 python3，请先安装 Python 3.9+（https://www.python.org/downloads/）"
  read -r -p "按回车退出..."
  exit 1
fi
python3 main.py "$@"