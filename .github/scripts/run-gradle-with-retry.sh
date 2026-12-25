#!/usr/bin/env bash

set -uo pipefail

MAX_ATTEMPTS="${GRADLE_RETRY_ATTEMPTS:-3}"
RETRY_DELAY_SECONDS="${GRADLE_RETRY_DELAY_SECONDS:-30}"

for attempt in $(seq 1 "$MAX_ATTEMPTS"); do
  log_file=$(mktemp)

  set +e
  "$@" 2>&1 | tee "$log_file"
  gradle_status=${PIPESTATUS[0]}
  set -e

  if [ "$gradle_status" -eq 0 ]; then
    rm -f "$log_file"
    exit 0
  fi

  if [ "$attempt" -lt "$MAX_ATTEMPTS" ] && grep -Eiq \
    "(status code 429|too many requests|could not (download|get)|could not resolve|timed out|connection reset|broken pipe|unexpected end of file)" \
    "$log_file"; then
    echo "::warning::Gradle dependency resolution failed with a transient error (attempt ${attempt}/${MAX_ATTEMPTS}). Retrying in ${RETRY_DELAY_SECONDS}s..."
    rm -f "$log_file"
    sleep "$RETRY_DELAY_SECONDS"
    continue
  fi

  rm -f "$log_file"
  exit "$gradle_status"
done
