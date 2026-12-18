#!/usr/bin/env bash
set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"
if [[ -f .env ]]; then set -a; source .env; set +a; fi

./scripts/mvn.sh -B -DskipTests package
docker build -f backend/Dockerfile --target worker-runtime --build-arg "PAPERLY_UBUNTU_APT_MIRROR=${PAPERLY_UBUNTU_APT_MIRROR:-}" \
  -t paperly-worker-runtime:local .
mkdir -p output
exec docker run --rm --user "$(id -u):$(id -g)" --env HOME=/tmp --env PAPERLY_PDF_TIMEOUT_SECONDS \
  --mount "type=bind,source=$PROJECT_ROOT/examples,target=/workspace/examples,readonly" \
  --mount "type=bind,source=$PROJECT_ROOT/document-service/target/document-service-0.1.0-exec.jar,target=/workspace/demo.jar,readonly" \
  --mount "type=bind,source=$PROJECT_ROOT/output,target=/workspace/output" \
  --workdir /workspace --entrypoint java paperly-worker-runtime:local \
  -jar demo.jar --request=examples/report.json --template=/app/word模版.docx --output=output "$@"
