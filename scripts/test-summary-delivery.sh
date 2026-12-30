#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "$0")/.." && pwd)"
mode="${1:-mock}"
rounds="${2:-2}"
case "$mode" in mock|live) ;; *) printf '%s\n' 'Usage: ./scripts/test-summary-delivery.sh [mock|live] [rounds>=2]' >&2; exit 2;; esac
if [[ "$mode" == live && -z "${PAPERLY_AIHUBMIX_API_KEY:-}" ]]; then
  printf '%s\n' '真实测量需要进程环境 PAPERLY_AIHUBMIX_API_KEY；不会自动读取 .env。模拟与真实输出分目录。' >&2
  exit 1
fi
mkdir -p "$project_root/output/summary-delivery/$mode"
export PLAYWRIGHT_BROWSERS_PATH="$project_root/.work/playwright"
exec "$project_root/scripts/test-backend.sh" -Dtest=SummaryBatchIntegrationTest#browserComparisonUsingProductionComponentPollingPersistenceAndWorker \
  -Dsurefire.failIfNoSpecifiedTests=false -Dpaperly.batch.benchmark=true "-Dpaperly.batch.mode=$mode" "-Dpaperly.batch.rounds=$rounds"
