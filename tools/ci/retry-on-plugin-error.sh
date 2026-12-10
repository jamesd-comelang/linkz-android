#!/usr/bin/env bash
# Retry a CI command when it fails only because Gradle could not fetch a
# plugin from the Gradle Plugin Portal ("... was not found in any of the
# following sources"). That failure is transient — the same plugin resolves
# fine minutes later in another job of the same run — and it fails the job
# in seconds at configure time, before any real work.
#
# Any other failure (compile error, test failure, lint) exits immediately
# with the command's exit code; a retry never masks a real failure.
# Usage: retry-on-plugin-error.sh <command...>
set -u

max_attempts=3
attempt=1
status=1
while [ "$attempt" -le "$max_attempts" ]; do
  tmp="$(mktemp)"
  # Run directly (not inside `if`) so $? is the command's exit code.
  "$@" >"$tmp" 2>&1
  status=$?
  cat "$tmp"
  if [ "$status" -eq 0 ]; then
    rm -f "$tmp"
    exit 0
  fi
  if grep -q "was not found in any of the following sources" "$tmp"; then
    rm -f "$tmp"
    if [ "$attempt" -lt "$max_attempts" ]; then
      echo "Gradle plugin fetch failed (attempt $attempt/$max_attempts); retrying in 60s..."
      sleep 60
    fi
  else
    rm -f "$tmp"
    exit "$status"
  fi
  attempt=$((attempt + 1))
done
exit "$status"
