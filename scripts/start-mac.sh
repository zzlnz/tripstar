#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
JAVA_DIR="$ROOT_DIR/TripStar-Java"
WEB_DIR="$ROOT_DIR/TripStar-Web"
LOG_DIR="$ROOT_DIR/logs"
mkdir -p "$LOG_DIR"

# 自动加载本地 .env（已加入 .gitignore，不会提交到 Git）
for env_file in "$ROOT_DIR/.env" "$JAVA_DIR/.env"; do
  if [ -f "$env_file" ]; then
    set -a
    # shellcheck disable=SC1090
    source "$env_file"
    set +a
  fi
done

if [ -d "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home" ]; then
  export JAVA_HOME="/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
elif [ -z "${JAVA_HOME:-}" ]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}/opt/homebrew/opt/mysql@8.4/bin:/opt/homebrew/bin:$PATH"

echo "=== 1. 检查 MySQL 与 Redis 服务 ==="
brew services start redis >/dev/null 2>&1 || true
if ! redis-cli ping >/dev/null 2>&1; then
  echo "[WARN] Redis 未响应，POI 缓存与幂等锁将自动降级本地/数据库模式"
else
  echo "[OK] Redis 6379 运行中"
fi

if ! MYSQL_PWD="${DB_PASSWORD:-}" mysql -u "${DB_USERNAME:-root}" -e "CREATE DATABASE IF NOT EXISTS tripstar DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;" >/dev/null 2>&1; then
  echo "[ERROR] 无法连接 MySQL tripstar 库，请先确认 MySQL 8.4 已启动，并在根目录 .env 或环境变量中设置 DB_USERNAME / DB_PASSWORD"
  exit 1
else
  echo "[OK] MySQL 3306 (tripstar) 连接正常"
fi

echo "=== 2. 停止旧进程（如有） ==="
lsof -ti :8081 | xargs kill -9 2>/dev/null || true
lsof -ti :5174 | xargs kill -9 2>/dev/null || true

echo "=== 3. 启动 Spring Boot 后端 (8081) ==="
JAR_PATH="$JAVA_DIR/app/target/app-0.0.1-SNAPSHOT.jar"
if [ ! -f "$JAR_PATH" ]; then
  echo "未发现后端 Jar，正在执行 Maven 打包..."
  (cd "$JAVA_DIR" && mvn -DskipTests package)
fi

spawn_detached() {
  local workdir="$1"
  local stdout_log="$2"
  local stderr_log="$3"
  shift 3
  if command -v python3 >/dev/null 2>&1; then
    python3 - "$workdir" "$stdout_log" "$stderr_log" "$@" <<'PY'
import os, subprocess, sys
workdir, out_path, err_path, *cmd = sys.argv[1:]
os.chdir(workdir)
if out_path == err_path:
    out_f = open(out_path, "wb")
    err_f = subprocess.STDOUT
else:
    out_f = open(out_path, "wb")
    err_f = open(err_path, "wb")
subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=out_f, stderr=err_f, start_new_session=True)
PY
  else
    (
      cd "$workdir"
      nohup "$@" </dev/null > "$stdout_log" 2> "$stderr_log" &
    )
  fi
}

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
spawn_detached "$JAVA_DIR" "$LOG_DIR/backend-mac.log" "$LOG_DIR/backend-mac.err.log" \
  "$JAVA_BIN" -jar "$JAR_PATH" --spring.profiles.active=dev --server.port=8081

echo "等待后端健康检查通过..."
BACKEND_READY=0
for _ in $(seq 1 40); do
  if curl -fsS http://127.0.0.1:8081/health >/dev/null 2>&1; then
    echo "[OK] 后端已就绪：http://127.0.0.1:8081"
    BACKEND_READY=1
    break
  fi
  sleep 1
done

if [ "$BACKEND_READY" -ne 1 ]; then
  echo "[ERROR] 后端启动超时，请检查日志：$LOG_DIR/backend-mac.log 与 $LOG_DIR/backend-mac.err.log"
  exit 1
fi

echo "=== 4. 启动 React 前端 (5174) ==="
if [ ! -d "$WEB_DIR/node_modules" ]; then
  echo "未发现前端依赖，正在安装..."
  (cd "$WEB_DIR" && npm ci --no-audit --no-fund)
fi

spawn_detached "$WEB_DIR" "$LOG_DIR/frontend-mac.log" "$LOG_DIR/frontend-mac.log" \
  "$WEB_DIR/node_modules/.bin/vite" --host 127.0.0.1 --port 5174

FRONTEND_READY=0
for _ in $(seq 1 30); do
  if curl -fsS http://127.0.0.1:5174/ >/dev/null 2>&1; then
    echo "[OK] 前端已就绪：http://127.0.0.1:5174"
    FRONTEND_READY=1
    break
  fi
  sleep 1
done

if [ "$FRONTEND_READY" -ne 1 ]; then
  echo "[ERROR] 前端启动超时，请检查日志：$LOG_DIR/frontend-mac.log"
  exit 1
fi

echo ""
echo "=============================================="
echo "织途 · 智能行程规划 环境启动完成！"
echo "前端访问地址：http://127.0.0.1:5174"
echo "后端接口地址：http://127.0.0.1:8081"
echo "演示游客账号：demo / 123456"
echo "管理员账号  ：admin / admin123"
echo "日志目录    ：$LOG_DIR"
echo "停止服务    ：./scripts/stop-mac.sh"
echo "=============================================="
