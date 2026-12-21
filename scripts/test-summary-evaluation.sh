#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "$0")/.." && pwd)"
mode="${1:-mock}"
split="${2:-all}"
development_path="${3:-}"
summary_eval_key="${PAPERLY_AIHUBMIX_API_KEY:-}"
unset PAPERLY_AIHUBMIX_API_KEY

case "$mode:$split" in
  mock:all|mock:development|mock:holdout|live:all|live:development|live:holdout) ;;
  *)
    printf '%s\n' '用法 ./scripts/test-summary-evaluation.sh [mock|live] [all|development|holdout] [已验收的开发集目录]' >&2
    exit 2
    ;;
esac

if [[ "$mode:$split" == live:holdout ]]; then
  if [[ -z "$development_path" ]]; then
    printf '%s\n' '单独运行真实测试集时，需要提供已验收的开发集目录。' >&2
    exit 2
  fi
  development_path="$(cd "$development_path" && pwd)"
  python3 "$project_root/scripts/audit-summary-evaluation.py" check "$development_path" --split development
fi

if [[ "$mode" == live && -z "$summary_eval_key" && -t 0 ]]; then
  read -r -s -p 'AIHubMix API Key（输入不会显示）: ' summary_eval_key
  printf '\n'
fi
if [[ "$mode" == live && -z "$summary_eval_key" ]]; then
  printf '%s\n' '真实模型评测需要当前进程中的 PAPERLY_AIHUBMIX_API_KEY。此脚本不加载 .env。' >&2
  exit 1
fi

run_summary_evaluation_split() {
  PAPERLY_AIHUBMIX_API_KEY="$summary_eval_key" PAPERLY_SUMMARY_ACCEPTED_DEVELOPMENT_RUN="$development_path" \
    "$project_root/scripts/backend.sh" -B -Dtest=SummaryEvaluationTest -Dsurefire.failIfNoSpecifiedTests=false \
    "-Dpaperly.eval.mode=$mode" "-Dpaperly.eval.split=$1" test
}

if [[ "$split" != all ]]; then
  run_summary_evaluation_split "$split"
elif [[ "$mode" == mock ]]; then
  run_summary_evaluation_split development
  run_summary_evaluation_split holdout
else
  summary_eval_log="$(mktemp)"
  trap 'rm -f "$summary_eval_log"' EXIT
  run_summary_evaluation_split development | tee "$summary_eval_log"
  development_run="$(sed -n 's/^Summary evaluation results saved to //p' "$summary_eval_log" | tail -1)"
  if [[ -z "$development_run" || ! -f "$development_run/results.jsonl" ]]; then
    printf '%s\n' '找不到本次开发集的原始结果，独立测试集未启动。' >&2
    exit 1
  fi

  printf '开发集技术检查通过。等待逐句验收 %s\n' "$development_run"
  deadline=$((SECONDS + 1800))
  while [[ ! -f "$development_run/fact-review.json" ]]; do
    if ((SECONDS >= deadline)); then
      printf '%s\n' '等待开发集事实验收超时，独立测试集未启动。验收通过后可单独运行 live holdout。' >&2
      exit 1
    fi
    sleep 3
  done
  python3 "$project_root/scripts/audit-summary-evaluation.py" check "$development_run" --split development
  development_path="$development_run"
  run_summary_evaluation_split holdout
fi
