#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "$0")/.." && pwd)"

if [[ -z "${PAPERLY_AIHUBMIX_API_KEY:-}" && -t 0 ]]; then
    read -r -s -p "AIHubMix API Key（输入不会显示）: " PAPERLY_AIHUBMIX_API_KEY
    printf '\n'
    export PAPERLY_AIHUBMIX_API_KEY
fi
if [[ -z "${PAPERLY_AIHUBMIX_API_KEY:-}" ]]; then
    printf '%s\n' '定向复测需要当前进程的 PAPERLY_AIHUBMIX_API_KEY。此脚本不加载 .env。' >&2
    exit 1
fi

exec "$project_root/scripts/backend.sh" -o -B -Dtest=SummaryWriteReplayTest \
    -Dpaperly.eval.write-replay=true -Dsurefire.failIfNoSpecifiedTests=false test
