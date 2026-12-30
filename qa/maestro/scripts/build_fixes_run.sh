#!/bin/bash
# Regenerate flows with gated asserts forced on.
# Prefer MAESTRO_ASSERT_*=1. Optionally also set MAESTRO_APP_SRC to a local
# checkout of the app under test (do not rely only on origin refs).
set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck disable=SC1091
if [ -f rc3/FIXES_RUN.env ]; then
  set -a
  # shellcheck source=/dev/null
  . rc3/FIXES_RUN.env
  set +a
fi
export MAESTRO_ASSERT_FINGERPRINT_HINT="${MAESTRO_ASSERT_FINGERPRINT_HINT:-1}"
export MAESTRO_ASSERT_PAYNYM_SPINNER="${MAESTRO_ASSERT_PAYNYM_SPINNER:-1}"
export MAESTRO_ASSERT_COMMUNITY_TOR_OFF="${MAESTRO_ASSERT_COMMUNITY_TOR_OFF:-1}"
python3 gen/build.py
