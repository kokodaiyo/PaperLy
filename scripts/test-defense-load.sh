#!/usr/bin/env bash
set -euo pipefail
PAPERLY_LOAD_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export PAPERLY_LOAD_ROOT
cd "$PAPERLY_LOAD_ROOT"
mode=${1:-booking}
replicas=${2:-1}
topology=${3:-shared}
if [[ $# -gt 3 || ( "$mode" != booking && "$mode" != journey && "$mode" != mixed && "$mode" != mixed-control ) \
      || ( "$replicas" != 1 && "$replicas" != 2 ) \
      || ( "$topology" != shared && "$topology" != isolated ) \
      || ( "$topology" == isolated && "$replicas" != 2 ) ]]; then
    echo '用法: ./scripts/test-defense-load.sh [booking|journey|mixed-control|mixed] [1|2] [shared|isolated]' >&2
    echo 'isolated 使用两个实例，一个处理登录，一个处理业务。' >&2
    exit 2
fi
export PAPERLY_LOAD_DB_POOL_SIZE=$((24 / replicas))
mkdir -p .work
PAPERLY_LOAD_OUTPUT="$(mktemp -d "$PAPERLY_LOAD_ROOT/.work/defense-load.XXXXXXXX")"
export PAPERLY_LOAD_OUTPUT
PAPERLY_LOAD_SUFFIX="${PAPERLY_LOAD_OUTPUT##*.}"
PAPERLY_LOAD_PROJECT="paperly-defense-load-$(printf '%s' "$PAPERLY_LOAD_SUFFIX" | tr '[:upper:]' '[:lower:]')"
echo "压测日志目录 $PAPERLY_LOAD_OUTPUT"

compose=(docker compose --env-file .env.example -p "$PAPERLY_LOAD_PROJECT" -f scripts/defense-load/compose.yaml)
scaling=(--scale "backend=$replicas")
api_services=(backend)
if [[ "$topology" == isolated ]]; then
    compose+=(-f scripts/defense-load/compose.login-isolation.yaml)
    scaling=(--scale backend=1 --scale login-backend=1)
    api_services+=(login-backend)
fi
sampler_pid=
cleanup() {
    code=$?
    trap - EXIT
    if [[ -n "$sampler_pid" ]]; then
        kill "$sampler_pid" 2>/dev/null || true
        wait "$sampler_pid" 2>/dev/null || true
    fi
    "${compose[@]}" logs --no-color > "$PAPERLY_LOAD_OUTPUT/stack.log" 2>&1 || true
    "${compose[@]}" down --volumes --timeout 10 > "$PAPERLY_LOAD_OUTPUT/cleanup.log" 2>&1 || true
    exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

./scripts/backend.sh -B -DskipTests package > "$PAPERLY_LOAD_OUTPUT/build.log" 2>&1
"${compose[@]}" up -d --wait "${scaling[@]}"
"${compose[@]}" exec -T nginx nginx -t

ready=false
for attempt in {1..60}; do
    demo_ready=$("${compose[@]}" exec -T postgres psql -U paperly_load -d paperly_load -Atqc \
        "SELECT EXISTS (SELECT 1 FROM app_user WHERE login_name = '2026000001' AND password_hash IS NOT NULL)" 2>/dev/null) || true
    if [[ "$demo_ready" == t ]]; then ready=true; break; fi
    sleep 1
done
if [[ "$ready" != true ]]; then echo '隔离测试环境未初始化完成。' >&2; exit 1; fi

mixed=false
if [[ "$mode" == mixed* ]]; then mixed=true; fi
"${compose[@]}" exec -T postgres psql -U paperly_load -d paperly_load -qAt -F , -v mixed="$mixed" \
    < scripts/defense-load/fixture.sql > "$PAPERLY_LOAD_OUTPUT/accounts.csv"

echo "场景 ${mode}，拓扑 ${topology}，API 实例 ${replicas} 个，每实例数据库连接池 ${PAPERLY_LOAD_DB_POOL_SIZE}，每实例登录并发上限 ${PAPERLY_AUTH_LOGIN_CONCURRENCY:-0}，预约入口放行 ${PAPERLY_NGINX_BOOKING_RATE:-500} 次/秒" \
    | tee "$PAPERLY_LOAD_OUTPUT/results.log"
if [[ "$topology" == isolated ]]; then
    echo "CPU 配额 登录 ${PAPERLY_LOGIN_API_CPUS:-${PAPERLY_LOAD_API_CPUS:-3}}，业务 ${PAPERLY_BUSINESS_API_CPUS:-${PAPERLY_LOAD_API_CPUS:-3}}" \
        | tee -a "$PAPERLY_LOAD_OUTPUT/results.log"
else
    echo "每 API CPU 配额 ${PAPERLY_LOAD_API_CPUS:-不限}" | tee -a "$PAPERLY_LOAD_OUTPUT/results.log"
fi

if [[ "$mixed" == true ]]; then
    ids=()
    while IFS= read -r id; do ids+=("$id"); done < <("${compose[@]}" ps -q "${api_services[@]}" postgres redis nginx)
    (
        while :; do
            sampled_at=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
            docker stats --no-stream --format "$sampled_at {{.Name}} {{.CPUPerc}} {{.MemUsage}}" "${ids[@]}" || break
        done
    ) > "$PAPERLY_LOAD_OUTPUT/cpu.log" 2>&1 &
    sampler_pid=$!
fi

runner_status=0
"${compose[@]}" run --rm --no-deps -T load-driver "$mode" \
    | tee -a "$PAPERLY_LOAD_OUTPUT/results.log" || runner_status=$?
if (( runner_status != 0 && runner_status != 2 )); then exit "$runner_status"; fi

expected_spread=2000
if [[ "$mixed" == true ]]; then
    expected_spread=$(awk '/^已确认分散预约 [0-9]+ 次$/ { print $2 }' "$PAPERLY_LOAD_OUTPUT/results.log")
    [[ "$expected_spread" =~ ^[0-9]+$ ]]
fi
"${compose[@]}" exec -T postgres psql -U paperly_load -d paperly_load -v ON_ERROR_STOP=1 -v expected_spread="$expected_spread" \
    < scripts/defense-load/verify.sql 2>&1 | tee -a "$PAPERLY_LOAD_OUTPUT/results.log"

if [[ "$topology" == isolated ]]; then
    business_ip=$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$("${compose[@]}" ps -q backend)")
    login_ip=$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$("${compose[@]}" ps -q login-backend)")
    [[ -n "$business_ip" && -n "$login_ip" && "$business_ip" != "$login_ip" ]]
    "${compose[@]}" logs --no-color nginx | awk -v login="${login_ip}:8080" -v business="${business_ip}:8080" '
        function check(kind, expected, address) {
            address = $0
            sub(/^.*upstream_addr="/, "", address)
            sub(/".*$/, "", address)
            if (address == "-") return
            if (address != expected) {
                print "路由校验失败", kind, address, "应为", expected
                invalid = 1
            }
            routed[kind]++
        }
        /"POST \/api\/v1\/auth\/login" / { check("登录", login) }
        /"POST \/api\/v1\/me\/defense-assignments" / { check("预约", business) }
        /"GET \/api\/v1\/me\/defense-management" / { check("查场次和结果", business) }
        END {
            for (kind in routed) print "路由核对", kind, routed[kind], "次"
            if (invalid || !routed["登录"] || !routed["预约"]) exit 1
        }
    ' | tee -a "$PAPERLY_LOAD_OUTPUT/results.log"
elif [[ "$mode" == journey ]]; then
    "${compose[@]}" logs --no-color nginx | awk -v expected="$replicas" '
        /"POST \/api\/v1\/auth\/login" 200 / && /upstream_addr="[^"]+"/ {
            address = $0
            sub(/^.*upstream_addr="/, "", address)
            sub(/".*$/, "", address)
            if (address !~ /,/) logins[address]++
        }
        END {
            for (address in logins) {
                print "API " address " 处理登录 " logins[address] " 次"
                total += logins[address]
                instances++
            }
            if (instances != expected || total < 2201) exit 1
        }
    ' | tee -a "$PAPERLY_LOAD_OUTPUT/results.log"
fi
exit "$runner_status"
