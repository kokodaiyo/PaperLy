#!/usr/bin/env bash
set -euo pipefail
PAPERLY_LOAD_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PAPERLY_LOAD_ROOT"
mode="${1:-all}"
case "$mode" in all|smoke|capacity|burst|upload|faults) ;; *) echo '用法：test-document-load.sh [all|smoke|capacity|burst|upload|faults]' >&2; exit 2;; esac

jmeter="${JMETER_BIN:-jmeter}"
command -v "$jmeter" >/dev/null || { echo '请安装 Apache JMeter 5.6.3，或设置 JMETER_BIN。' >&2; exit 2; }
for executable in docker java curl python3; do command -v "$executable" >/dev/null; done
PAPERLY_LOAD_REAL_SOFFICE="${PAPERLY_SOFFICE:-soffice}"
if [[ -z "${PAPERLY_SOFFICE:-}" && -x /Applications/LibreOffice.app/Contents/MacOS/soffice ]]; then
    PAPERLY_LOAD_REAL_SOFFICE=/Applications/LibreOffice.app/Contents/MacOS/soffice
fi
export PAPERLY_LOAD_REAL_SOFFICE
command -v "$PAPERLY_LOAD_REAL_SOFFICE" >/dev/null

mkdir -p .work
run_dir="$(mktemp -d "$PAPERLY_LOAD_ROOT/.work/document-load.XXXXXXXX")"
suffix="$(printf '%s' "${run_dir##*.}" | tr '[:upper:]' '[:lower:]')"
echo "文档压测日志目录 $run_dir"

export PAPERLY_DB_NAME=paperly_document_load PAPERLY_DB_USER=paperly PAPERLY_DB_PASSWORD=paperly_local
export PAPERLY_RABBITMQ_USER=paperly PAPERLY_RABBITMQ_PASSWORD=paperly_local
compose=(docker compose --env-file .env.example -p "paperly-document-load-${suffix}"
    -f compose.yaml -f scripts/document-load/compose.yaml)
api_pid=""
worker_pid=""
rss_pid=""
jmeter_pid=""
stop_worker() {
    if [[ -n "$worker_pid" ]]; then
        kill "$worker_pid" 2>/dev/null || true
        wait "$worker_pid" 2>/dev/null || true
        worker_pid=""
    fi
    if [[ -n "$rss_pid" ]]; then
        wait "$rss_pid" 2>/dev/null || true
        rss_pid=""
    fi
}
cleanup() {
    code=$?
    trap - EXIT
    if [[ -n "$jmeter_pid" ]]; then kill "$jmeter_pid" 2>/dev/null || true; fi
    stop_worker
    if [[ -n "$api_pid" ]]; then
        kill "$api_pid" 2>/dev/null || true
        wait "$api_pid" 2>/dev/null || true
    fi
    "${compose[@]}" logs --no-color > "$run_dir/stack.log" 2>&1 || true
    "${compose[@]}" down --volumes --timeout 10 > "$run_dir/cleanup.log" 2>&1 || true
    exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

jar=backend/target/paperly-backend-0.1.0.jar
if [[ "${PAPERLY_LOAD_SKIP_BUILD:-0}" != 1 ]]; then
    ./scripts/backend.sh -B -DskipTests package > "$run_dir/build.log" 2>&1
fi
test -f "$jar"
python3 scripts/create-report-import-samples.py > /dev/null
cp .work/report-import-qa/valid.xlsx "$run_dir/courses.xlsx"

"${compose[@]}" up -d --wait postgres redis rabbitmq
port() {
    local endpoint value
    endpoint=$("${compose[@]}" port "$1" "$2")
    [[ "$endpoint" == 127.0.0.1:* ]] || return 1
    value="${endpoint##*:}"
    [[ "$value" =~ ^[1-9][0-9]*$ ]] || return 1
    printf '%s' "$value"
}
postgres_port="$(port postgres 5432)"
redis_port="$(port redis 6379)"
rabbitmq_port="$(port rabbitmq 5672)"
export PAPERLY_DB_URL="jdbc:postgresql://localhost:$postgres_port/$PAPERLY_DB_NAME?connectTimeout=5&socketTimeout=10"
export PAPERLY_REDIS_HOST=localhost PAPERLY_REDIS_PORT="$redis_port"
export PAPERLY_RABBITMQ_HOST=localhost PAPERLY_RABBITMQ_PORT="$rabbitmq_port"
export PAPERLY_STORAGE_MODE=local PAPERLY_STORAGE_DIRECTORY="$run_dir/files"
export PAPERLY_REPORT_TEMPLATE="$PAPERLY_LOAD_ROOT/word模版.docx"
export PAPERLY_SERVER_ADDRESS=127.0.0.1 PAPERLY_SERVER_PORT=0
export SPRING_PROFILES_ACTIVE=local PAPERLY_WORKER_ENABLED=false

PAPERLY_LOG_FILE="$run_dir/api-json.log" java -Xmx1024m -jar "$jar" > "$run_dir/api.log" 2>&1 &
api_pid=$!
api_url=''
for attempt in {1..60}; do
    api_port="$(sed -nE 's/.*Tomcat started on port ([0-9]+).*/\1/p' "$run_dir/api.log" | tail -1)"
    if [[ -n "$api_port" ]] && curl --fail --silent --max-time 2 "http://127.0.0.1:$api_port/api/v1/health" > /dev/null; then
        api_url="http://127.0.0.1:$api_port"
        break
    fi
    kill -0 "$api_pid" || break
    sleep 1
done
[[ -n "$api_url" ]] || { tail -30 "$run_dir/api.log" >&2; exit 1; }

database() {
    "${compose[@]}" exec -T postgres psql -X -U "$PAPERLY_DB_USER" -d "$PAPERLY_DB_NAME" -qAt -v ON_ERROR_STOP=1 "$@"
}
demo_ready=false
for attempt in {1..30}; do
    demo_ready="$(database -c "SELECT EXISTS (SELECT 1 FROM app_user WHERE login_name = '2026000001' AND password_hash IS NOT NULL)")"
    [[ "$demo_ready" != t ]] || break
    sleep 1
done
[[ "$demo_ready" == t ]] || { echo '等待测试账号初始化超时。' >&2; exit 1; }

start_worker() {
    local group="$1" slots="$2" office="${3:-$PAPERLY_LOAD_REAL_SOFFICE}"
    mkdir -p "$run_dir/$group"
    PAPERLY_WORKER_ENABLED=true PAPERLY_WORKER_CONCURRENCY="$slots" PAPERLY_SOFFICE="$office" \
        PAPERLY_WORKER_DIRECTORY="$run_dir/$group/work" PAPERLY_LOG_FILE="$run_dir/$group/worker-json.log" \
        java -Xmx2048m -jar "$jar" --spring.main.web-application-type=none \
        >> "$run_dir/$group/worker.log" 2>&1 &
    worker_pid=$!
    python3 scripts/document-load/rss.py "$worker_pid" >> "$run_dir/$group/rss-kib.txt" &
    rss_pid=$!
}
run_plan() (
    local group="$1" users="$2" scenario="$3"
    database -v "group=$group" -v "users=$users" < scripts/document-load/fixture.sql
    [[ "$(database -c "SELECT count(*) FROM app_user WHERE login_name LIKE 'DOCLOAD-$group-%'")" == "$users" ]]
    exec "$jmeter" -n -t scripts/document-load/document-load.jmx -l "$run_dir/$group/samples.jtl" \
        -j "$run_dir/$group/jmeter.log" "-JprojectRoot=$PAPERLY_LOAD_ROOT" "-JbaseUrl=$api_url" \
        "-Jgroup=$group" "-Jusers=$users" "-Jscenario=$scenario" "-JcourseFile=$run_dir/courses.xlsx" \
        "-Jtimeout=${PAPERLY_LOAD_TIMEOUT_SECONDS:-900}" > "$run_dir/$group/jmeter-console.log" 2>&1
)
summarize() {
    local group="$1" users="$2" scenario="$3"
    database -v "group=$group" < scripts/document-load/verify.sql > "$run_dir/$group/verification.json"
    python3 scripts/document-load/summarize.py "$run_dir/$group/samples.jtl" "$run_dir/$group/verification.json" \
        "$run_dir/$group/rss-kib.txt" "$users" "$scenario" | tee -a "$run_dir/results.jsonl"
}
run_case() {
    local group="$1" users="$2" slots="$3" scenario="$4"
    start_worker "$group" "$slots"
    run_plan "$group" "$users" "$scenario"
    stop_worker
    summarize "$group" "$users" "$scenario"
}
wait_for_job() {
    local condition="$1" found
    for attempt in {1..160}; do
        found="$(database -c "SELECT id FROM document_job WHERE $condition LIMIT 1")"
        if [[ -n "$found" ]]; then printf '%s' "$found"; return 0; fi
        sleep 0.25
    done
    echo "等候故障测试任务超时：$condition" >&2
    return 1
}
wait_for_queue_ack() {
    local queue_url="$1" minimum="$2" response acks
    for attempt in {1..30}; do
        if response="$(curl --fail --silent --max-time 5 -u "$PAPERLY_RABBITMQ_USER:$PAPERLY_RABBITMQ_PASSWORD" "$queue_url")" &&
            acks="$(python3 -c '
import json, sys
queue = json.loads(sys.argv[1])
acks = queue.get("message_stats", {}).get("ack", 0)
if queue.get("messages") != 0 or acks < int(sys.argv[2]):
    sys.exit(1)
print(acks)
' "$response" "$minimum")"; then
            printf '%s' "$acks"
            return 0
        fi
        sleep 1
    done
    echo "等候 RabbitMQ 消费确认超时，预期确认数至少为 $minimum。" >&2
    return 1
}
faults() {
    export PAPERLY_WORKER_LEASE_SECONDS=8 PAPERLY_WORKER_HEARTBEAT_SECONDS=2
    local slow_office="$run_dir/slow-office" job_id management_url queue_url acks response output_query original
    cat > "$slow_office" <<'WRAPPER'
#!/usr/bin/env bash
sleep 15
exec "$PAPERLY_LOAD_REAL_SOFFICE" "$@"
WRAPPER
    chmod +x "$slow_office"
    # Stop the broker application without releasing Docker's randomly assigned host port.
    "${compose[@]}" exec -T rabbitmq rabbitmqctl stop_app
    start_worker faults 1 "$slow_office"
    run_plan faults 1 prepared &
    jmeter_pid=$!
    job_id="$(wait_for_job "status='QUEUED' AND id IN (SELECT job_id FROM document_dispatch) AND owner_id IN (SELECT id FROM app_user WHERE login_name='DOCLOAD-faults-1')")"
    echo "RabbitMQ 停止时任务仍已受理 $job_id"
    "${compose[@]}" exec -T rabbitmq rabbitmqctl start_app
    wait_for_job "id='$job_id' AND status='RUNNING' AND attempts=1" > /dev/null
    kill -STOP "$worker_pid"
    pkill -TERM -P "$worker_pid" 2>/dev/null || true
    kill -KILL "$worker_pid"
    wait "$worker_pid" 2>/dev/null || true
    worker_pid=""
    stop_worker
    echo "已中断正在处理的文档进程 $job_id"

    start_worker faults 1
    wait_for_job "id='$job_id' AND status='RETRY_WAIT' AND error_code='WORKER_LEASE_EXPIRED'" > /dev/null
    wait_for_job "id='$job_id' AND status='SUCCEEDED' AND attempts=2" > /dev/null
    output_query="SELECT word_file_id, pdf_file_id FROM document_job WHERE id='$job_id' AND status='SUCCEEDED'"
    original="$(database -c "$output_query")"
    management_url="http://127.0.0.1:$(port rabbitmq 15672)"
    queue_url="$management_url/api/queues/%2F/paperly.document.jobs"
    acks="$(wait_for_queue_ack "$queue_url" 1)"
    response="$(curl --fail --silent --show-error --max-time 10 -u "$PAPERLY_RABBITMQ_USER:$PAPERLY_RABBITMQ_PASSWORD" \
        -H 'Content-Type: application/json' -X POST "$management_url/api/exchanges/%2F/paperly.document/publish" \
        --data "{\"properties\":{\"content_type\":\"text/plain\"},\"routing_key\":\"paperly.document.jobs\",\"payload\":\"$job_id\",\"payload_encoding\":\"string\"}")"
    python3 -c 'import json,sys; assert json.loads(sys.argv[1])["routed"]' "$response"
    wait_for_queue_ack "$queue_url" "$((acks + 1))" > /dev/null
    [[ -n "$original" && "$(database -c "$output_query")" == "$original" ]]
    [[ "$(database -c "SELECT count(*) FROM report_file f JOIN document_job j ON j.owner_id=f.owner_id WHERE j.id='$job_id' AND f.kind IN ('DOCX','PDF')")" == 2 ]]
    wait "$jmeter_pid"
    jmeter_pid=""
    echo "重复消息已确认，原 Word/PDF 文件引用保持一致 $job_id"
    stop_worker
    summarize faults 1 faults
}

users="${PAPERLY_LOAD_USERS:-100}"
pilot="${PAPERLY_LOAD_PILOT_USERS:-12}"
slots="${PAPERLY_LOAD_SLOTS:-4}"
if [[ "$mode" == smoke ]]; then run_case smoke 2 1 prepared; fi
if [[ "$mode" == capacity || "$mode" == all ]]; then
    for capacity in 1 2 4; do run_case "slots$capacity" "$pilot" "$capacity" prepared; done
fi
if [[ "$mode" == burst || "$mode" == all ]]; then run_case burst "$users" "$slots" prepared; fi
if [[ "$mode" == upload || "$mode" == all ]]; then run_case upload "$users" "$slots" upload; fi
if [[ "$mode" == faults || "$mode" == all ]]; then faults; fi
