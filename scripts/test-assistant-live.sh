#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
# Use only the configured provider key, never source or export unrelated local secrets.
if [[ -z "${PAPERLY_ASSISTANT_API_KEY:-}" && -f .env ]]; then
  PAPERLY_ASSISTANT_API_KEY="$(sed -n 's/^PAPERLY_ASSISTANT_API_KEY=//p' .env | head -1)"
fi
if [[ -z "${PAPERLY_ASSISTANT_API_KEY:-}" && -f .env ]]; then
  PAPERLY_ASSISTANT_API_KEY="$(sed -n 's/^PAPERLY_AIHUBMIX_API_KEY=//p' .env | head -1)"
fi
: "${PAPERLY_ASSISTANT_API_KEY:?请配置 AIHubMix 测试密钥}"
export PAPERLY_ASSISTANT_API_KEY
if [[ "${1:-}" == flow ]]; then
  export PAPERLY_TEST_ASSISTANT_FLOW=true
  exec ./scripts/test-backend.sh -Dtest=AssistantIntegrationTest#liveBookingFlow -Dsurefire.failIfNoSpecifiedTests=false
fi
export PAPERLY_TEST_ASSISTANT_LIVE=true
exec ./scripts/backend.sh -B -Dtest=AssistantRealModelTest -Dsurefire.failIfNoSpecifiedTests=false test
