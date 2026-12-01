#!/usr/bin/env bash
set -euo pipefail
export N1_BASH
N1_BASH="$(cygpath -aw "$BASH")"
exec python -I -u "$(dirname "$0")/n1.py" setup "$@"
