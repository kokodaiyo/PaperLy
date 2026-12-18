#!/usr/bin/env bash
set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"
export PAPERLY_MAVEN_POM="$PROJECT_ROOT/pom.xml"
exec "$PROJECT_ROOT/scripts/mvn.sh" -pl backend -am "$@"
