#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Source-only worker lifecycle helpers for run-demo.sh; compose,
# batch_compose_unlocked and start_up_consumer are defined by the caller.
WR_PROJECT=babycdf-live
worker_role() {
  WR_ROLE=$1
  case "$1" in
    resolver|executor)
      WR_CLASS=compose-service WR_PROFILE=agents WR_FILES=compose.yaml WR_HEALTH=yes
      WR_JOURNAL=babycdf-live_$1-journal WR_ONEOFF=False ;;
    reviewer)
      WR_CLASS=compose-service WR_PROFILE=agents WR_FILES=compose.yaml WR_HEALTH=no
      WR_JOURNAL=none WR_ONEOFF=False ;;
    vote-importer)
      WR_CLASS=continuous-consumer WR_PROFILE=batch WR_FILES='compose.yaml intake-batch.yaml' WR_HEALTH=no
      WR_JOURNAL=babycdf-live_vote-importer-rounds-journal WR_ONEOFF=True ;;
    historical-attestor)
      WR_CLASS=continuous-consumer WR_PROFILE=historical WR_FILES='compose.yaml intake-batch.yaml' WR_HEALTH=no
      WR_JOURNAL=babycdf-live_historical-attestor-rounds-journal WR_ONEOFF=True ;;
    round-opener)
      WR_CLASS=one-shot WR_PROFILE=batch WR_FILES='compose.yaml intake-batch.yaml' WR_HEALTH=no
      WR_JOURNAL=babycdf-live_opener-sources-journal WR_ONEOFF=True ;;
    *) return 2 ;;
  esac
}

worker_containers() {
  docker ps "$@" --filter "label=com.docker.compose.project=$WR_PROJECT" \
    --filter "label=com.docker.compose.service=$WR_ROLE" \
    --filter "label=com.docker.compose.oneoff=$WR_ONEOFF" --format '{{.Names}}'
}

worker_state() {
  WS_IMAGE=none
  WS_HEALTH=none
  _ws_names=$(worker_containers) || return 2
  _ws_count=$(printf '%s\n' "$_ws_names" | grep -c . || :)
  if [ "$_ws_count" -gt 1 ]; then
    WS_STATE=duplicate
    return 0
  fi
  if [ "$_ws_count" -eq 0 ]; then
    _ws_names=$(worker_containers -a) || return 2
    _ws_names=$(printf '%s\n' "$_ws_names" | sed -n '1p')
  fi
  if [ -z "$_ws_names" ]; then
    WS_STATE=absent
    return 0
  fi
  if ! _ws_fields=$(docker inspect --format '{{.State.Status}} {{.State.ExitCode}} {{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}} {{.Image}}' "$_ws_names" 2>/dev/null); then
    [ -z "$(worker_containers -a)" ] || return 2
    WS_STATE=absent
    return 0
  fi
  set -- $_ws_fields
  [ "$#" -eq 4 ] || return 2
  WS_HEALTH=$3
  WS_IMAGE=sha256:$(printf '%.12s' "${4#sha256:}")
  case "$1:$3" in
    running:unhealthy) WS_STATE=unhealthy ;;
    running:starting|restarting:*) WS_STATE=starting ;;
    running:*|paused:*) WS_STATE=running ;;
    exited:*|dead:*) WS_STATE="exited($2)" ;;
    created:*) WS_STATE='exited(none)' ;;
    *) return 2 ;;
  esac
}

worker_status() {
  if ! worker_state; then
    printf 'Status unavailable for %s: the Docker query failed.\n' "$WR_ROLE" >&2
    return 2
  fi
  printf 'role=%s class=%s state=%s health=%s image=%s operation=%s\n' \
    "$WR_ROLE" "$WR_CLASS" "$WS_STATE" "$WS_HEALTH" "$WS_IMAGE" "$(worker_lifetime_probe)"
  case "$WS_STATE" in
    running) return 0 ;;
    absent) return 3 ;;
    exited*) return 4 ;;
    starting|unhealthy) return 5 ;;
    *) return 6 ;;
  esac
}

worker_refuse_live() {
  worker_state || { printf 'Refused: %s state is unavailable; nothing was started.\n' "$WR_ROLE" >&2; return 2; }
  case "$WS_STATE" in
    running|starting|unhealthy|duplicate)
      printf 'Refused: %s already has a live instance (state=%s); use restart, rebuild or stop. Nothing was started.\n' \
        "$WR_ROLE" "$WS_STATE" >&2
      return 2 ;;
  esac
}

worker_restore() {
  _wr_live=$(worker_containers) || return 2
  if [ "$(printf '%s\n' "$_wr_live" | grep -c . || :)" -gt 1 ]; then
    printf 'Refused: %s has duplicate live instances; stop them explicitly first. Nothing was stopped or started.\n' "$WR_ROLE" >&2
    return 2
  fi
  if [ -n "$_wr_live" ]; then
    _wr_inspect=$(docker inspect "$_wr_live") || { printf 'Refused: cannot inspect the running %s. Nothing was stopped or started.\n' "$WR_ROLE" >&2; return 2; }
    WR_VALUES=$(printf '%s' "$_wr_inspect" | python3 "$HERE/worker-launch-record.py" check "$STATE" "$WR_ROLE" -) || return 2
  else
    WR_VALUES=$(python3 "$HERE/worker-launch-record.py" check "$STATE" "$WR_ROLE" < /dev/null) || return 2
  fi
  worker_apply_values
}

worker_apply_values() {
  while IFS='=' read -r _wr_key _wr_value; do
    case "$_wr_key" in
      INTAKE_BATCH_KIND|INTAKE_BATCH_INDEX|INTAKE_BATCH_SIZE|OPERATOR_BATCH_INDEX|COHORT_NAME|WORKER_MODE|WR_GITHUB_OVERLAY)
        export "$_wr_key=$_wr_value" ;;
    esac
  done <<EOF
${WR_VALUES:-}
EOF
}

worker_record_write() {
  python3 "$HERE/worker-launch-record.py" write "$STATE" "$WR_ROLE"
}

worker_service_up() {
  if [ "$WR_HEALTH" = yes ]; then
    compose up -d --no-deps "$@" --wait --wait-timeout "${BABYCDF_STARTUP_TIMEOUT:-600}" "$WR_ROLE" < /dev/null
  else
    compose up -d --no-deps "$@" "$WR_ROLE" < /dev/null
  fi
}

worker_consumer_run() (
  consumer_authority_scope "$WR_ROLE"
  worker_apply_values
  batch_compose_unlocked run -d --rm --no-deps --name "$WR_PROJECT-$WR_ROLE-continuous" "$WR_ROLE" < /dev/null
)

worker_launch_id() {
  [ -n "${WR_LAUNCH_ID_FILE:-}" ] || return 0
  _wli=$(docker ps -q --no-trunc --filter "label=com.docker.compose.project=$WR_PROJECT" \
    --filter "label=com.docker.compose.service=$WR_ROLE" \
    --filter "label=com.docker.compose.oneoff=$WR_ONEOFF") || return 2
  [ "$(printf '%s\n' "$_wli" | grep -c . || :)" -eq 1 ] || {
    printf 'Refused: cannot identify the single launched %s container.\n' "$WR_ROLE" >&2
    return 2
  }
  printf '%s\n' "$_wli" > "$WR_LAUNCH_ID_FILE"
}

worker_relaunch_failed() {
  printf '%s was stopped but its relaunch failed; its journal volume is intact.\n' "$WR_ROLE" >&2
  printf 'Start it again with ./run-demo.sh worker %s start.\n' "$WR_ROLE" >&2
  return 2
}

worker_wait_stopped() {
  _wws_try=0
  while [ "$_wws_try" -lt 30 ]; do
    worker_state || return 2
    case "$WS_STATE" in absent|exited*) return 0 ;; esac
    _wws_try=$((_wws_try + 1))
    sleep 1
  done
  printf 'Refused: %s did not stop within 30 seconds; nothing was recreated.\n' "$WR_ROLE" >&2
  return 2
}

worker_remove_exited() {
  _wre_names=$(worker_containers -a) || return 2
  for _wre_name in $_wre_names; do
    _wre_status=$(docker inspect --format '{{.State.Status}}' "$_wre_name" 2>/dev/null) || continue
    case "$_wre_status" in
      exited|created|dead) docker rm "$_wre_name" > /dev/null 2>&1 || : ;;
      *) printf 'Refused: %s container %s is %s; nothing was recreated.\n' "$WR_ROLE" "$_wre_name" "$_wre_status" >&2; return 2 ;;
    esac
  done
  _wre_try=0
  while [ -n "$(worker_containers -a)" ]; do
    _wre_try=$((_wre_try + 1))
    if [ "$_wre_try" -gt 10 ]; then
      printf 'Refused: a stopped %s container could not be removed; nothing was recreated.\n' "$WR_ROLE" >&2
      return 2
    fi
    sleep 1
  done
}

worker_start_unlocked() {
  worker_refuse_live || return 2
  worker_restore || return 2
  case "$WR_CLASS" in
    compose-service)
      worker_service_up || return $?
      worker_record_write ;;
    continuous-consumer)
      worker_remove_exited || return 2
      start_up_consumer "$WR_ROLE" || return $?
      worker_launch_id || return 2
      worker_record_write ;;
  esac
}

worker_stop_unlocked() {
  if [ "$WR_CLASS" = compose-service ]; then
    compose stop "$WR_ROLE" < /dev/null
    return $?
  fi
  _wst_names=$(worker_containers) || return 2
  if [ -z "$_wst_names" ]; then
    printf '%s has no live instance; nothing to stop.\n' "$WR_ROLE"
    return 0
  fi
  for _wst_name in $_wst_names; do
    _wst_status=$(docker inspect --format '{{.State.Status}}' "$_wst_name" 2>/dev/null) || continue
    case "$_wst_status" in
      running|restarting|paused) docker stop "$_wst_name" > /dev/null || return 2 ;;
    esac
  done
}

worker_restart_unlocked() {
  worker_restore || return 2
  case "$WR_CLASS" in
    compose-service)
      compose stop "$WR_ROLE" < /dev/null || return $?
      worker_service_up --force-recreate || return $?
      worker_record_write ;;
    continuous-consumer)
      worker_stop_unlocked || return $?
      worker_wait_stopped || return 2
      worker_remove_exited || worker_relaunch_failed || return 2
      worker_consumer_run || worker_relaunch_failed || return 2
      worker_record_write ;;
  esac
}

worker_rebuild_unlocked() {
  worker_restore || return 2
  case "$WR_CLASS" in
    compose-service)
      compose build "$WR_ROLE" < /dev/null || return $?
      compose stop "$WR_ROLE" < /dev/null || return $?
      worker_service_up --build --force-recreate || return $?
      worker_record_write ;;
    continuous-consumer)
      batch_compose_unlocked build "$WR_ROLE" < /dev/null || return $?
      worker_stop_unlocked || return $?
      worker_wait_stopped || return 2
      worker_remove_exited || worker_relaunch_failed || return 2
      worker_consumer_run || worker_relaunch_failed || return 2
      worker_record_write ;;
  esac
}

worker_locked() {
  WORKER_LIFETIME_OPERATION="worker $WR_ROLE $1"
  worker_lifetime_run "worker_$1_unlocked"
}

worker_watch() {
  WR_LAUNCH_ID_FILE=$(mktemp "$STATE/watch-launch-XXXXXXXX") || return 2
  export WR_LAUNCH_ID_FILE
  _ww_code=0
  worker_locked start || _ww_code=$?
  _ww_id=$(cat "$WR_LAUNCH_ID_FILE" 2>/dev/null || :)
  rm -f -- "$WR_LAUNCH_ID_FILE"
  unset WR_LAUNCH_ID_FILE
  [ "$_ww_code" -eq 0 ] || return "$_ww_code"
  [ -n "$_ww_id" ] || { printf 'Refused: the launched %s container ID was not recorded.\n' "$WR_ROLE" >&2; return 2; }
  _ww_logs=''
  trap '[ -z "$_ww_logs" ] || kill "$_ww_logs" 2>/dev/null || :; worker_watch_stop "$_ww_id"; exit 130' INT TERM
  docker logs -f "$_ww_id" &
  _ww_logs=$!
  _ww_code=0
  wait "$_ww_logs" || _ww_code=$?
  trap - INT TERM
  return "$_ww_code"
}

worker_watch_stop() {
  [ "$(docker inspect --format '{{.State.Running}}' "$1" 2>/dev/null)" = true ] || return 0
  docker stop "$1" > /dev/null 2>&1 || :
}
