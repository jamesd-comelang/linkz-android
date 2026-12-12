#!/usr/bin/env bash
# Retry a CI command when it fails only because Gradle could not fetch a
# plugin ("... was not found in any of the following sources"). That failure
# is transient — the same plugin resolves fine minutes later in another job
# of the same run — and it fails the job in seconds at configure time,
# before any real work. The marker artifact exists in every configured
# repository, so a fast "not found" from all of them is a fetch failure
# (throttling/outage on the runner's egress), not a missing plugin.
#
# The fetch failures come in bursts longer than the old fixed retry window
# (3 attempts, 60s apart = ~2 minutes), so back off exponentially:
# 5 attempts with 60/120/240/480s waits span ~15 minutes. A manual re-run
# of the whole job costs more than that and usually lands in the same burst.
#
# Attempt 2 of a direct ./gradlew command runs with --offline: setup-gradle
# restores the Gradle cache before the step, and when the plugin artifacts
# are in that cache the build proceeds without touching the network at all.
# (The containerised release build has its own empty Gradle home, so it
# only gets the backoff.) An offline attempt that fails for a cache reason
# falls through to the online attempts; one that fails for a real reason
# (compile error, test failure) exits immediately, as does any other
# non-plugin failure — a retry never masks a real failure.
# Usage: retry-on-plugin-error.sh <command...>
set -u

max_attempts=5
base_delay="${LINKZ_CI_RETRY_BASE_DELAY:-60}"
attempt=1
status=1
while [ "$attempt" -le "$max_attempts" ]; do
  tmp="$(mktemp)"
  offline=0
  if [ "$attempt" -eq 2 ] && [ "${1##*/}" = "gradlew" ]; then
    offline=1
    echo "Retrying with --offline against the restored Gradle cache..."
    # Run directly (not inside `if`) so $? is the command's exit code.
    "$1" --offline "${@:2}" >"$tmp" 2>&1
  else
    "$@" >"$tmp" 2>&1
  fi
  status=$?
  cat "$tmp"
  if [ "$status" -eq 0 ]; then
    rm -f "$tmp"
    exit 0
  fi
  if grep -q "was not found in any of the following sources" "$tmp" ||
     { [ "$offline" -eq 1 ] &&
       grep -qE "No cached version|no cached version|available for offline mode" "$tmp"; }; then
    rm -f "$tmp"
    if [ "$attempt" -lt "$max_attempts" ]; then
      delay=$((base_delay * (1 << (attempt - 1))))
      echo "Gradle plugin fetch failed (attempt $attempt/$max_attempts); retrying in ${delay}s..."
      sleep "$delay"
    fi
  else
    rm -f "$tmp"
    exit "$status"
  fi
  attempt=$((attempt + 1))
done
exit "$status"
