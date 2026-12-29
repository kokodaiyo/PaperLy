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
summary_api_key="${PAPERLY_AIHUBMIX_API_KEY:-}"
assistant_api_key="${PAPERLY_ASSISTANT_API_KEY:-}"
if [[ "${1:-}" == --assistant ]]; then
  export PAPERLY_ASSISTANT_ENABLED=true
  if [[ -z "$assistant_api_key" && "${PAPERLY_ASSISTANT_BASE_URL:-https://aihubmix.com/v1}" == https://aihubmix.com/v1 ]]; then
    assistant_api_key="$summary_api_key"
  fi
fi
unset PAPERLY_AIHUBMIX_API_KEY PAPERLY_ASSISTANT_API_KEY
export PAPERLY_DB_URL="${PAPERLY_DB_URL:-jdbc:postgresql://localhost:${PAPERLY_DB_PORT:-55432}/${PAPERLY_DB_NAME:-paperly}?connectTimeout=5&socketTimeout=10}"
export PAPERLY_API_TARGET="http://127.0.0.1:${PAPERLY_SERVER_PORT:-8080}"

export PAPERLY_STORAGE_MODE="${PAPERLY_STORAGE_MODE:-local}"
export PAPERLY_STORAGE_DIRECTORY="${PAPERLY_STORAGE_DIRECTORY:-$PROJECT_ROOT/.work/files}"
export PAPERLY_DEV_WORKER_USER="$(id -u):$(id -g)"
export PAPERLY_WORKER_ENABLED=false
mkdir -p "$PAPERLY_STORAGE_DIRECTORY" .work/logs
compose=(docker compose -f compose.yaml -f compose.dev.yaml)
"${compose[@]}" up -d --wait postgres redis rabbitmq
if [[ "$PAPERLY_STORAGE_MODE" == minio ]]; then
  minio_image="${PAPERLY_MINIO_IMAGE:-paperly/minio:RELEASE.2025-04-22T22-12-26Z}"
  if ! docker image inspect "$minio_image" >/dev/null 2>&1; then ./scripts/build-minio-image.sh; fi
  "${compose[@]}" up -d --wait minio
fi
./scripts/backend.sh -B -DskipTests package
npm --prefix frontend ci --cache "$PROJECT_ROOT/.work/npm-cache" --no-audit --no-fund

backend_pid=""
frontend_pid=""
summary_pid=""
worker_started=false
cleanup() {
  if [[ "$worker_started" == true ]]; then "${compose[@]}" stop worker >/dev/null || true; fi
  if [[ -n "$summary_pid" ]]; then kill "$summary_pid" 2>/dev/null || true; fi
  if [[ -n "$frontend_pid" ]]; then kill "$frontend_pid" 2>/dev/null || true; fi
  if [[ -n "$backend_pid" ]]; then kill "$backend_pid" 2>/dev/null || true; fi
  echo '前端、后端和文档进程已停止。Docker 中间件和已保存数据保留。'
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
PAPERLY_ASSISTANT_API_KEY="$assistant_api_key" java -jar backend/target/paperly-backend-0.1.0.jar > .work/logs/backend-console.log 2>&1 &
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
worker_started=true
"${compose[@]}" up -d --build --wait worker
if [[ "${PAPERLY_SUMMARY_ENABLED:-false}" == true || "${PAPERLY_REVISION_CHECK_ENABLED:-false}" == true ]]; then
  SPRING_MAIN_WEB_APPLICATION_TYPE=none PAPERLY_SUMMARY_WORKER_ENABLED="${PAPERLY_SUMMARY_ENABLED:-false}" \
    PAPERLY_REVISION_CHECK_WORKER_ENABLED="${PAPERLY_REVISION_CHECK_ENABLED:-false}" \
    PAPERLY_AIHUBMIX_API_KEY="$summary_api_key" \
    PAPERLY_RABBITMQ_PORT="${PAPERLY_RABBITMQ_PORT:-5672}" PAPERLY_LOG_FILE=.work/logs/summary.log \
    java -jar backend/target/paperly-backend-0.1.0.jar > .work/logs/summary-console.log 2>&1 &
  summary_pid=$!
fi
node frontend/node_modules/vite/bin/vite.js frontend --config frontend/vite.config.ts --host 127.0.0.1 &
frontend_pid=$!
echo '打开 http://127.0.0.1:5173 开始使用。按 Ctrl+C 停止前后端。'
wait "$frontend_pid"
