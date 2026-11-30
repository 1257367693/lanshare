#!/usr/bin/env bash
# 局域网互传 · macOS / Linux 启动脚本
cd "$(dirname "$0")" || exit 1
if command -v python3 >/dev/null 2>&1; then
  exec python3 server.py "$@"
else
  echo "未找到 python3，请先安装 Python 3.8+"
  exit 1
fi
