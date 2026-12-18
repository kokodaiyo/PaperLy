#!/usr/bin/env bash
set -euo pipefail
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if command -v mvn >/dev/null 2>&1; then
  MAVEN_EXECUTABLE="$(command -v mvn)"
else
  MAVEN_EXECUTABLE=""
  for candidate in "$HOME"/.m2/wrapper/dists/apache-maven-*/*/bin/mvn; do
    if [[ -x "$candidate" ]]; then MAVEN_EXECUTABLE="$candidate"; fi
  done
  if [[ -z "$MAVEN_EXECUTABLE" ]]; then
    echo '请安装 Maven 3.9+，或设置 PATH 使 mvn 命令可用。' >&2
    exit 1
  fi
fi
exec "$MAVEN_EXECUTABLE" -f "${PAPERLY_MAVEN_POM:-$PROJECT_ROOT/document-service/pom.xml}" "-Dmaven.repo.local=$PROJECT_ROOT/.work/m2" "$@"
