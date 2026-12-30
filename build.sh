#!/usr/bin/env bash
# 用 JDK 17+ 构建 Aloxaz Launcher（零第三方依赖）
set -e
cd "$(dirname "$0")"
mkdir -p build/classes
javac --release 17 -d build/classes $(find src -name '*.java')
cp -r web build/classes/
jar --create --file build/aloxaz-launcher.jar --main-class com.aloxaz.launcher.Main -C build/classes .
echo "构建完成：build/aloxaz-launcher.jar"
