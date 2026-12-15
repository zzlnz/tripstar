#!/usr/bin/env bash
set -euo pipefail

stopped=0
for port in 8081 5174; do
  pids="$(lsof -ti :"$port" 2>/dev/null || true)"
  if [ -n "$pids" ]; then
    echo "$pids" | xargs kill -9 2>/dev/null || true
    echo "[OK] 已停止端口 $port 上的进程"
    stopped=1
  fi
done

if [ "$stopped" -eq 0 ]; then
  echo "[INFO] 8081 / 5174 端口当前无运行中的服务"
fi
