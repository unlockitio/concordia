#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Shared host coordination for one-shot launches and destructive shutdown.
worker_lifetime_acquire() {
  [ -d "$STATE" ] && [ ! -L "$STATE" ] || {
    echo 'Refused: existing nonsymlink state directory required for worker coordination.' >&2
    return 2
  }
  WORKER_LIFETIME_LOCK=$STATE/worker-lifetime.lock
  if ! (umask 077; mkdir "$WORKER_LIFETIME_LOCK") 2>/dev/null; then
    echo 'Refused: worker launch or shutdown owns the lifetime lock; retry after it finishes.' >&2
    echo 'A stale lock requires explicit inspection; it is never removed automatically.' >&2
    return 2
  fi
  printf '%s\n' "$$" > "$WORKER_LIFETIME_LOCK/pid" || return 2
}
worker_lifetime_release() {
  [ -n "${WORKER_LIFETIME_LOCK:-}" ] || return 0
  rm -f -- "$WORKER_LIFETIME_LOCK/pid"
  rmdir "$WORKER_LIFETIME_LOCK"
}
worker_lifetime_run() (
  worker_lifetime_acquire || exit $?
  trap 'worker_lifetime_release' EXIT
  trap 'exit 2' HUP INT TERM
  "$@"
)
