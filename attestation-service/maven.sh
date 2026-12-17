#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/../backend"
exec ./mvnw --batch-mode --no-transfer-progress -f "$here/pom.xml" "$@"
