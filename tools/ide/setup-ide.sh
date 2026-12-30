#!/usr/bin/env bash
# No package downloads, DB connections, IDE settings edits or Git staging.
set -euo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
exec "${PYTHON:-python3}" -B "$HERE/setup_ide.py" "$@"
