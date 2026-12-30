#!/usr/bin/env bash
cd "$(dirname "$0")"
if [ ! -f build/aloxaz-launcher.jar ]; then
  echo "未找到 jar，正在构建..."
  bash build.sh || exit 1
fi
exec java -jar build/aloxaz-launcher.jar "$@"
