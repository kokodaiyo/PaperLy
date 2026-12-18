#!/usr/bin/env bash
set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"
./scripts/mvn.sh -B package
exec java -jar document-service/target/document-service-0.1.0-exec.jar \
  --request=examples/report.json --template=word模版.docx --output=output "$@"
