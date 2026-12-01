#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail
exec "${PYTHON:-python}" "$(dirname "$0")/bench/run.py" "$@"

