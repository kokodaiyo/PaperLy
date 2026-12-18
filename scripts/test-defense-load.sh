#!/usr/bin/env bash
set -euo pipefail
PAPERLY_LOAD_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export PAPERLY_LOAD_ROOT
cd "$PAPERLY_LOAD_ROOT"
mkdir -p .work
PAPERLY_LOAD_OUTPUT="$(mktemp -d "$PAPERLY_LOAD_ROOT/.work/defense-load.XXXXXXXX")"
PAPERLY_LOAD_SUFFIX="${PAPERLY_LOAD_OUTPUT##*.}"
PAPERLY_LOAD_PROJECT="paperly-defense-load-$(printf '%s' "$PAPERLY_LOAD_SUFFIX" | tr '[:upper:]' '[:lower:]')"
echo "压测日志目录 $PAPERLY_LOAD_OUTPUT"

compose=(docker compose --env-file .env.example -p "$PAPERLY_LOAD_PROJECT" -f scripts/defense-load/compose.yaml)
cleanup() {
    code=$?
    trap - EXIT
    "${compose[@]}" logs --no-color > "$PAPERLY_LOAD_OUTPUT/stack.log" 2>&1 || true
    "${compose[@]}" down --volumes --timeout 10 > "$PAPERLY_LOAD_OUTPUT/cleanup.log" 2>&1 || true
    exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

descriptor_limit=$(ulimit -Sn)
if [[ "$descriptor_limit" != unlimited ]] && (( descriptor_limit < 5000 )); then ulimit -Sn 8192; fi
./scripts/backend.sh -B -DskipTests package > "$PAPERLY_LOAD_OUTPUT/build.log" 2>&1
"${compose[@]}" up -d --wait
"${compose[@]}" exec -T nginx nginx -t
edge_port=$("${compose[@]}" port nginx 80)
overload_port=$("${compose[@]}" port nginx-overload 80)
[[ "$edge_port" == 127.0.0.1:* && "$overload_port" == 127.0.0.1:* ]]

ready=false
for attempt in {1..60}; do
    demo_ready=$("${compose[@]}" exec -T postgres psql -U paperly_load -d paperly_load -Atqc \
        "SELECT EXISTS (SELECT 1 FROM app_user WHERE login_name = '2026000001' AND password_hash IS NOT NULL)" 2>/dev/null) || true
    if [[ "$demo_ready" == t ]]; then ready=true; break; fi
    sleep 1
done
if [[ "$ready" != true ]]; then echo '隔离测试环境未初始化完成。' >&2; exit 1; fi

"${compose[@]}" exec -T postgres psql -U paperly_load -d paperly_load -qAt -F , \
    < scripts/defense-load/fixture.sql > "$PAPERLY_LOAD_OUTPUT/accounts.csv"

node scripts/defense-load/run.mjs "http://$edge_port" "http://$overload_port" "$PAPERLY_LOAD_OUTPUT/accounts.csv" \
    | tee "$PAPERLY_LOAD_OUTPUT/results.log"

"${compose[@]}" exec -T postgres psql -U paperly_load -d paperly_load -v ON_ERROR_STOP=1 \
    < scripts/defense-load/verify.sql | tee -a "$PAPERLY_LOAD_OUTPUT/results.log"
