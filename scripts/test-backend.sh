#!/usr/bin/env bash
set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# 兼容 Docker Desktop 的非默认 socket，并保留开发者显式指定的 DOCKER_HOST。
if [[ -z "${DOCKER_HOST:-}" ]]; then
  export DOCKER_HOST="$(docker context inspect --format '{{.Endpoints.docker.Host}}')"
fi
exec "$PROJECT_ROOT/scripts/backend.sh" -B test "$@"
