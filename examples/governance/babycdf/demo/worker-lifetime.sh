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
    if [ "$(worker_lifetime_probe)" = stale ]; then
      printf 'Refused: stale worker lifetime lock from pid %s (operation: %s, since %s).\n' \
        "$(cat "$WORKER_LIFETIME_LOCK/pid" 2>/dev/null)" \
        "$(cat "$WORKER_LIFETIME_LOCK/operation" 2>/dev/null || echo unknown)" \
        "$(cat "$WORKER_LIFETIME_LOCK/started" 2>/dev/null || echo unknown)" >&2
      echo 'Its owner is gone. Inspect the workers it was changing, then run' >&2
      echo '  ./run-demo.sh worker-lock recover' >&2
      echo 'which removes the lock only while its recorded owner is still not running.' >&2
      return 2
    fi
    echo 'Refused: worker launch or shutdown owns the lifetime lock; retry after it finishes.' >&2
    echo 'A stale lock requires explicit inspection; it is never removed automatically.' >&2
    return 2
  fi
  printf '%s\n' "$$" > "$WORKER_LIFETIME_LOCK/pid" || return 2
  printf '%s\n' "${WORKER_LIFETIME_OPERATION:-unspecified}" > "$WORKER_LIFETIME_LOCK/operation" || return 2
  date -u +%Y-%m-%dT%H:%M:%SZ > "$WORKER_LIFETIME_LOCK/started" || return 2
}
worker_lifetime_release() {
  [ -n "${WORKER_LIFETIME_LOCK:-}" ] || return 0
  rm -f -- "$WORKER_LIFETIME_LOCK/pid" "$WORKER_LIFETIME_LOCK/operation" "$WORKER_LIFETIME_LOCK/started"
  rmdir "$WORKER_LIFETIME_LOCK"
}
worker_lifetime_run() (
  worker_lifetime_acquire || exit $?
  trap 'worker_lifetime_release' EXIT
  trap 'exit 2' HUP INT TERM
  "$@"
)
worker_lifetime_probe() {
  _wlp_lock=$STATE/worker-lifetime.lock
  if [ ! -e "$_wlp_lock" ]; then
    echo none
    return 0
  fi
  _wlp_owner=$(cat "$_wlp_lock/pid" 2>/dev/null || echo '')
  case "$_wlp_owner" in
    '' | *[!0-9]*) echo held; return 0 ;;
  esac
  if kill -0 "$_wlp_owner" 2>/dev/null; then
    echo held
  else
    echo stale
  fi
}
worker_lifetime_recover() {
  _wlr_lock=$STATE/worker-lifetime.lock
  if [ ! -d "$_wlr_lock" ]; then
    echo 'No worker lifetime lock exists; nothing to recover.'
    return 0
  fi
  if [ "$(worker_lifetime_probe)" != stale ]; then
    echo 'Refused: the worker lifetime lock has a running or undeterminable owner; it is retained.' >&2
    return 2
  fi
  printf 'Removing stale worker lifetime lock from pid %s (operation: %s).\n' \
    "$(cat "$_wlr_lock/pid")" "$(cat "$_wlr_lock/operation" 2>/dev/null || echo unknown)"
  rm -f -- "$_wlr_lock/pid" "$_wlr_lock/operation" "$_wlr_lock/started"
  rmdir "$_wlr_lock"
}
