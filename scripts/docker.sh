#!/usr/bin/env bash
# Full local stack. The existing .env, database volumes and private files stay in place.
set -euo pipefail
cd "$(dirname "$0")/.."
action="${1:-up}"
if [[ $# -gt 0 ]]; then shift; fi
compose=(docker compose -f compose.yaml -f compose.full.yaml --profile app)
export PAPERLY_DOCKER_UID="$(id -u)" PAPERLY_DOCKER_GID="$(id -g)"
case "$action" in
  ps|logs|stop|down)
    exec "${compose[@]}" --profile summary --profile storage "$action" "$@" ;;
  up|build|check) ;;
  *) echo '用法：scripts/docker.sh up [--ai] [--no-build | --local-jar] | build | check | ps | logs | stop | down' >&2; exit 2 ;;
esac
ai=false
local_jar=false
build=--build
for option in "$@"; do
  case "$option" in
    --ai) ai=true ;;
    --no-build) build=--no-build ;;
    --local-jar) local_jar=true ;;
    *) echo "不支持的选项 $option" >&2; exit 2 ;;
  esac
done
# Let Compose parse .env (including quoted values). Never execute it as a shell script.
while IFS='=' read -r key value; do
  case "$key" in
    PAPERLY_STORAGE_DIRECTORY|PAPERLY_STORAGE_MODE|PAPERLY_WEB_PORT|PAPERLY_ASSISTANT_BASE_URL|PAPERLY_ASSISTANT_API_KEY|PAPERLY_AIHUBMIX_API_KEY|PAPERLY_REVISION_CHECK_ENABLED|PAPERLY_SUMMARY_ENABLED)
      export "$key=$value" ;;
  esac
done < <("${compose[@]}" config --environment)
if "$ai"; then
  if [[ -z "${PAPERLY_ASSISTANT_API_KEY:-}" && "${PAPERLY_ASSISTANT_BASE_URL:-https://aihubmix.com/v1}" == https://aihubmix.com/v1 ]]; then
    export PAPERLY_ASSISTANT_API_KEY="${PAPERLY_AIHUBMIX_API_KEY:-}"
  fi
  : "${PAPERLY_ASSISTANT_API_KEY:?需要助手密钥}"
  : "${PAPERLY_AIHUBMIX_API_KEY:?需要摘要和修改检查密钥}"
  export PAPERLY_ASSISTANT_ENABLED=true PAPERLY_SUMMARY_ENABLED=true PAPERLY_REVISION_CHECK_ENABLED=true
fi
if [[ "${PAPERLY_SUMMARY_ENABLED:-false}" == true || "${PAPERLY_REVISION_CHECK_ENABLED:-false}" == true ]]; then
  compose+=(--profile summary)
fi
if [[ "${PAPERLY_STORAGE_MODE:-local}" == minio ]]; then compose+=(--profile storage); fi
if "$local_jar"; then
  compose+=(-f compose.packaged.yaml)
  if [[ "$action" != check && "$build" == --build ]]; then
    ./scripts/backend.sh -B -DskipTests package
  fi
fi
"${compose[@]}" config --quiet
if [[ "$action" == build ]]; then exec "${compose[@]}" build; fi
if [[ "$action" == up ]]; then
  mkdir -p .work/logs "${PAPERLY_STORAGE_DIRECTORY:-.work/files}"
  "${compose[@]}" up -d "$build" --wait --wait-timeout 180
fi
"${compose[@]}" ps
url="http://127.0.0.1:${PAPERLY_WEB_PORT:-5173}"
curl -fsS --max-time 10 "$url/" >/dev/null
curl -fsS --max-time 10 "$url/api/v1/health"
echo
queues=(paperly.document.jobs)
if [[ "${PAPERLY_SUMMARY_ENABLED:-false}" == true ]]; then queues+=(paperly.defense-summary.jobs); fi
if [[ "${PAPERLY_REVISION_CHECK_ENABLED:-false}" == true ]]; then queues+=(paperly.revision-check.jobs); fi
for attempt in {1..30}; do
  counts=$("${compose[@]}" exec -T rabbitmq rabbitmqctl -q list_queues name consumers --no-table-headers)
  ready=true
  for queue in "${queues[@]}"; do
    if ! awk -v name="$queue" '$1==name && $2>0 {found=1} END {exit !found}' <<<"$counts"; then ready=false; fi
  done
  if "$ready"; then
    printf '%s\n' "$counts"
    echo "PaperLy 已就绪 $url"
    exit 0
  fi
  sleep 2
done
echo '后台消费者未全部就绪，请用 scripts/docker.sh logs --tail 80 检查。' >&2
exit 1
