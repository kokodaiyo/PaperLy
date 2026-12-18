#!/usr/bin/env bash
set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"

for executable in java node npm docker curl; do
  if ! command -v "$executable" >/dev/null 2>&1; then
    echo "缺少 $executable，请先按 docs/项目骨架与本机开发.md 安装运行环境。" >&2
    exit 1
  fi
done

# Compose 和本机 Java 使用相同配置。此文件由开发者从 .env.example 创建。
if [[ -f .env ]]; then set -a; source .env; set +a; fi
export PAPERLY_DB_URL="${PAPERLY_DB_URL:-jdbc:postgresql://localhost:${PAPERLY_DB_PORT:-55432}/${PAPERLY_DB_NAME:-paperly}?connectTimeout=5&socketTimeout=10}"
export PAPERLY_API_TARGET="http://127.0.0.1:${PAPERLY_SERVER_PORT:-8080}"

export PAPERLY_STORAGE_MODE="${PAPERLY_STORAGE_MODE:-local}"
if [[ -z "${PAPERLY_SOFFICE:-}" && -x /Applications/LibreOffice.app/Contents/MacOS/soffice ]]; then
  export PAPERLY_SOFFICE=/Applications/LibreOffice.app/Contents/MacOS/soffice
fi
if [[ ! -x "${PAPERLY_SOFFICE:-}" ]] && ! command -v "${PAPERLY_SOFFICE:-soffice}" >/dev/null 2>&1; then
  echo '缺少 LibreOffice，请安装后再启动文档工作进程，或设置 PAPERLY_SOFFICE。' >&2
  exit 1
fi
docker compose up -d --wait postgres redis
docker compose up -d rabbitmq
if [[ "$PAPERLY_STORAGE_MODE" == minio ]]; then
  minio_image="${PAPERLY_MINIO_IMAGE:-paperly/minio:RELEASE.2025-04-22T22-12-26Z}"
  if ! docker image inspect "$minio_image" >/dev/null 2>&1; then ./scripts/build-minio-image.sh; fi
  docker compose up -d --wait minio
fi
./scripts/backend.sh -B -DskipTests package
npm --prefix frontend ci --cache "$PROJECT_ROOT/.work/npm-cache" --no-audit --no-fund

backend_pid=""
frontend_pid=""
worker_pid=""
cleanup() {
  if [[ -n "$worker_pid" ]]; then kill "$worker_pid" 2>/dev/null || true; fi
  if [[ -n "$frontend_pid" ]]; then kill "$frontend_pid" 2>/dev/null || true; fi
  if [[ -n "$backend_pid" ]]; then kill "$backend_pid" 2>/dev/null || true; fi
  echo '前端、后端和文档进程已停止。Docker 中间件和已保存数据保留。'
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir -p .work/logs
java -jar backend/target/paperly-backend-0.1.0.jar > .work/logs/backend-console.log 2>&1 &
backend_pid=$!
ready=false
for attempt in {1..40}; do
  if ! kill -0 "$backend_pid" 2>/dev/null; then
    tail -40 .work/logs/backend-console.log
    exit 1
  fi
  if curl --fail --silent --max-time 2 "$PAPERLY_API_TARGET/api/v1/health" >/dev/null; then ready=true; break; fi
  sleep 1
done
if [[ "$ready" != true ]]; then
  echo '后端启动超时，请查看 .work/logs/backend-console.log。' >&2
  exit 1
fi
PAPERLY_LOG_FILE=.work/logs/worker.log java -jar backend/target/paperly-backend-0.1.0.jar --spring.main.web-application-type=none --paperly.worker.enabled=true > .work/logs/worker-console.log 2>&1 &
worker_pid=$!
node frontend/node_modules/vite/bin/vite.js frontend --config frontend/vite.config.ts --host 127.0.0.1 &
frontend_pid=$!
echo '打开 http://127.0.0.1:5173 开始使用。按 Ctrl+C 停止前后端。'
wait "$frontend_pid"
