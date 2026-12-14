#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
set -eu
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
COMPOSE="$HERE/compose/compose.yaml"
STATE="$HERE/compose/state"
. "$HERE/worker-lifetime.sh"
LEDGER_PORT=${LEDGER_PORT:-41000}
export LEDGER_PORT
. "$HERE/../build-root.sh"
. "$HERE/up-stage.sh"
VERBOSE=${VERBOSE:-0}
PAUSE=${PAUSE:-5}
case "$PAUSE" in
  '' | *[!0-9]*) echo 'PAUSE must be a non-negative integer number of seconds.' >&2; exit 2 ;;
esac
compose() {
  if [ ! -f "$HERE/compose/.cips/8e36c20e5106014efb8348f749d9535afbc48921/cn-credentials-standard/demo/compose.yaml" ]; then
    printf 'Pinned Compose source missing; run sh %s/compose/prepare-cips.sh first.\n' "$HERE" >&2
    return 2
  fi
  # Prepend only explicitly selected overlays; preserve command arguments.
  if [ "${BABYCDF_LLM_ENABLED:-0}" = 1 ] && [ -n "${LLM_API_KEY_FILE:-}" ]; then
    case "$LLM_API_KEY_FILE" in
      /*) ;;
      *) echo 'LLM_API_KEY_FILE must be an absolute host path.' >&2; return 2 ;;
    esac
    set -- -f "$HERE/compose/llm-auth.yaml" "$@"
  fi
  if [ -n "${INTAKE_GITHUB_TOKEN_FILE:-}" ]; then
    case "$INTAKE_GITHUB_TOKEN_FILE" in
      /*) ;;
      *) echo 'INTAKE_GITHUB_TOKEN_FILE must be an absolute host path.' >&2; return 2 ;;
    esac
    set -- -f "$HERE/compose/intake-auth.yaml" "$@"
  fi
  docker compose -p babycdf-live --profile agents -f "$COMPOSE" "$@"
}

# Presentation rendering of Daml Script output.
#
# The SDK wraps every `debug` payload in a source location and an escaped
# string literal, which is unreadable on a projector. format-log.py unwraps it
# and withholds the technical [ACTION]/[TIMING] lines unless asked for them.
#
# Three properties are deliberate and must not regress:
#
#   * The raw log is a PRECONDITION, not a side effect, and it is independent
#     of the formatter. The directory is created and the file is actually
#     opened for append BEFORE the mutating command is launched. If that
#     cannot be done the step is refused and the command is never invoked,
#     because running a ledger mutation whose output cannot be recorded is
#     worse than not running it.
#   * dpm's exit code is preserved. POSIX sh has no `pipefail`, so piping dpm
#     into anything would report the LAST stage's status and a failed step
#     would look successful. The status is carried out through a status file.
#   * The complete stream is always captured, whether or not the formatter is
#     available. Without python3 the raw log is written by `tee` and the
#     unformatted output still reaches the terminal.
#
# DEMO_VERBOSE=1 prints the technical lines on the terminal as well.
RAW_DIR=${BABYCDF_RAW_LOG_DIR:-}

# Creates the raw-log directory and proves the log file is writable by opening
# it for append. Echoes the path on success; returns non-zero after explaining
# the problem, with nothing executed.
raw_log_path() {
  _rl_label=$1
  if [ -z "${RAW_DIR:-}" ]; then
    printf 'Refused: no raw-log directory configured.\n' >&2
    return 2
  fi
  if [ ! -d "$RAW_DIR" ] && ! mkdir -p "$RAW_DIR" 2>/dev/null; then
    printf 'Refused: cannot create the raw-log directory %s.\n' "$RAW_DIR" >&2
    printf 'Every step must be fully recorded, so nothing was run.\n' >&2
    return 2
  fi
  _rl_file="$RAW_DIR/$_rl_label.log"
  # The open is the test. A readable/writable check can pass while the open
  # still fails (a directory in the way, a read-only mount, a full disk), so
  # the file is genuinely opened for append here, before anything is launched.
  if ! : >> "$_rl_file" 2>/dev/null; then
    printf 'Refused: cannot open the raw log %s for append.\n' "$_rl_file" >&2
    printf 'Every step must be fully recorded, so nothing was run.\n' >&2
    return 2
  fi
  printf '%s\n' "$_rl_file"
}

render_step() {
  _label=$1
  shift
  # PRECONDITION FIRST: no ledger-mutating command runs until the raw log is
  # open. `|| return` propagates the refusal with the command un-invoked.
  _raw=$(raw_log_path "$_label") || return 2
  _fmt="$HERE/format-log.py"
  _use_fmt=yes
  if [ ! -r "$_fmt" ] || ! command -v python3 >/dev/null 2>&1; then
    _use_fmt=no
    printf '[INIT] formatter unavailable; showing raw SDK output (still fully logged)\n' >&2
  fi
  _status=$(mktemp "${TMPDIR:-/tmp}/babycdf-status-XXXXXXXX") || {
    printf 'Refused: cannot create a status file; nothing was run.\n' >&2
    return 2
  }
  _args=''
  if [ "${DEMO_SETUP_FILTER:-0}" = 1 ] && [ "${VERBOSE:-0}" != 1 ]; then
    _args='--hide-sdk-info'
  fi
  if [ -n "${DEMO_VERBOSE:-}" ] && [ "${DEMO_VERBOSE}" != 0 ]; then
    _args="$_args --verbose"
  fi
  # 2>&1 so a real error is rendered in place rather than racing the stream.
  #
  # The status dance matters. POSIX sh has no `pipefail`, so the pipeline's own
  # status is the LAST stage's, and a failed step would look successful. The
  # command's status is therefore written to a file and re-raised afterwards.
  # `_inner=0; ... || _inner=$?` is used rather than a bare `$?` because this
  # script runs under `set -e`: without the `||` guard the subshell would abort
  # the instant dpm failed and the status would never be recorded, and with a
  # bare `printf "$?"` after a guard the status read would be the guard's.
  #
  # Both branches capture the complete stream. With the formatter, --raw does
  # it; without it, `tee` does, so the fallback is not a silent loss of record.
  if [ "$_use_fmt" = yes ]; then
    # shellcheck disable=SC2086  # _args is a script-controlled literal
    { { _inner=0; "$@" 2>&1 || _inner=$?; printf '%s\n' "$_inner" > "$_status"; } \
      | python3 "$_fmt" --raw "$_raw" $_args; }
  else
    { { _inner=0; "$@" 2>&1 || _inner=$?; printf '%s\n' "$_inner" > "$_status"; } \
      | tee -a "$_raw"; }
  fi
  _code=$(cat "$_status" 2>/dev/null || echo 1)
  # Cleanup must not mask the command's status: rm's own result is discarded.
  rm -f "$_status" 2>/dev/null || :
  case "$_code" in
    '' | *[!0-9]*) _code=1 ;;
  esac
  printf 'Full technical log: %s\n' "$_raw" >&2
  return "$_code"
}
# One step, with the same prerequisite, marker and package gate for `step` and
# `all`. Keeping a single implementation stops the two paths from drifting.
agent_log_summary() {
  # Full current-project log, spooled to disk so producer failure is not hidden
  # by a successful summarizer in a POSIX pipeline. Never touches step state.
  (
    agent=${1:-intake}
    case "$agent" in intake|reviewer) ;; *) printf '[DISCOVERY] agent summary unavailable (invalid_agent)\n'; exit 0;; esac
    summary_tmp=$(mktemp -d "${TMPDIR:-/tmp}/babycdf-summary-XXXXXXXX") || { printf '[DISCOVERY] intake summary unavailable (temporary_storage)\n'; exit 0; }
    trap 'rm -f -- "$summary_tmp/log"; rmdir "$summary_tmp"' EXIT HUP INT TERM
    if ! compose logs --no-color "$agent" > "$summary_tmp/log" 2>/dev/null; then
      printf '[DISCOVERY] %s summary unavailable (log_read_failed)\n' "$agent"
      exit 0
    fi
    python3 "$HERE/summarize-agent-log.py" "$agent" < "$summary_tmp/log" 2>/dev/null || printf '[DISCOVERY] %s summary unavailable (summary_failed)\n' "$agent"
    exit 0
  )
}

run_manual_step() {
  run_step "$@"
}

run_step() {
  # Retired entry points refuse before anything is prepared or submitted, so a
  # retired step cannot create a build root, a marker or a log.
  case "$1" in 6) echo 'Step 6 was split into independent optional rounds; use opt-step 2, 3, 4 or 5. Nothing was run.' >&2; return 2 ;; esac
  # Raw logs live under the gitignored build root, never in the repository.
  if [ -z "$RAW_DIR" ]; then
    babycdf_build_root "$HERE/.." || return 2
    RAW_DIR="$BABYCDF_BUILD_ROOT/demo-logs"
  fi
  case "$1" in
    2) NUMBER=2; INPUT="$STATE/bootstrap.json"; SCRIPT=ruleVote ;;
    3) NUMBER=3; INPUT="$STATE/bootstrap.json"; SCRIPT=proposalVoteFor ;;
    4) NUMBER=4; INPUT="$STATE/bootstrap.json"
       # Step 4 takes an optional explicit round selector: a full round id or
       # the bare trigger comment id. Without it the script proceeds only when
       # exactly one round is eligible, and otherwise refuses with the list.
       #
       # The handoff entry points run exactly the same vote as milestoneVote
       # and milestoneVoteFor; they differ only in returning the machine-read
       # identity of the approval the round produced, so step 5 can act on
       # that approval instead of re-deriving one from a subject constant.
       if [ -n "${2:-}" ]; then
         SCRIPT=milestoneVoteHandoffFor
         STEP4_ROUND=$2
       else
         SCRIPT=milestoneVoteHandoff
       fi ;;
    5) NUMBER=5; INPUT="$STATE/step-4-selection.json"; SCRIPT=couponAllocate ;;
    *) echo 'Steps 2-5 are implemented; pass a step number in that range.' >&2; return 2 ;;
  esac
  echo "EXPERIMENTAL step $NUMBER: host submits as synthetic opener/voters, not agent user." >&2
  if [ ! -f "$INPUT" ] || [ -e "$STATE/step-$NUMBER.json" ] || [ -e "$STATE/step-$NUMBER.attempted" ]; then
    echo "Refused step $NUMBER: prerequisite $INPUT must exist; step-$NUMBER.json and step-$NUMBER.attempted must not exist. After an uncertain attempt, reconcile read-only manually; do not automatically retry, recast, or reset the network." >&2
    return 2
  fi
  if [ "$NUMBER" = 3 ] || [ "$NUMBER" = 4 ]; then
    echo 'Manual existing-round vote: ledger proof requires Architecture step 2 or later and controls resume; bootstrap alone is not readiness. PENDING is not approval. No Intake request or round opening. Existing attempt markers are retained.' >&2
  fi
  if [ "$NUMBER" = 3 ] || [ "$NUMBER" = 4 ]; then
    agent_log_summary intake
  fi
  if [ "$NUMBER" = 5 ]; then
    echo 'Step 5 allocates a sandbox Development Fund coupon citing ONLY the approval step 4 actually produced. It is not a mint and not a payment, and it never substitutes an illustrative milestone.' >&2
    # Step 4 persists only the selected round and run. Step 5 queries its
    # live Executor-created approval; an inline approval handoff is not input.
    #
    # run-id.json is passed so the handoff is bound to THIS network's run.
    # The Daml side cannot do this: findAnchorAtLeast matches on demoRunId
    # alone, so a handoff naming another valid run awaiting step 5 would bind
    # to that run and allocate against its approval. This runs before the
    # prevalidation script and before any marker or lock exists, so a
    # mismatch, a missing run-id.json or a malformed one refuses without
    # leaking a marker, a lock, or a submission.
    if ! python3 -c 'import json,sys; selected=json.load(open(sys.argv[1])); local=json.load(open(sys.argv[2])); assert isinstance(local,str) and local; assert selected.get("runId")==local, "selected run %r differs from local run %r" % (selected.get("runId"),local); assert isinstance(selected.get("round"),str) and selected["round"] and not any(c.isspace() for c in selected["round"])' "$INPUT" "$STATE/run-id.json"; then
      echo "Refused step 5: $INPUT is not a usable step-4 handoff for this network's run." >&2
      echo 'Nothing was run and no marker was written.' >&2
      return 2
    fi
  fi
  python3 "$HERE/package-gate.py" "$STATE" "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar"
  # Step 5 only: prove the handoff still binds to live ledger state BEFORE the
  # one-shot marker exists, so a definite pre-submission refusal cannot strand
  # a permanent marker. This is a read-only script: it submits nothing and
  # allocates no party. It cannot close the time-of-check/time-of-use window,
  # so couponAllocate re-runs the identical binding internally and that second
  # check is the authoritative one.
  if [ "$NUMBER" = 5 ]; then
    echo 'Prevalidating the step-4 handoff read-only before any marker is written.' >&2
    if ! render_step "step-5-prevalidation" \
      dpm script --dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" \
      --script-name Cap.Examples.BabyCdf.Live:couponAllocateLookupPrevalidate \
      --input-file "$INPUT" \
      --ledger-host 127.0.0.1 --ledger-port "$LEDGER_PORT" --wall-clock-time \
      --upload-dar true; then
      echo 'Refused step 5: the step-4 handoff does not bind to an active approval.' >&2
      echo 'Nothing was submitted and no marker was written, so a corrected' >&2
      echo 'step 4 or a read-only reconciliation can still proceed.' >&2
      return 2
    fi
  fi
  if [ "$NUMBER" = 3 ] || [ "$NUMBER" = 4 ]; then
    SELECTION_INPUT=$(mktemp "$STATE/manual-selection-input-XXXXXXXX") || return 2
    SELECTION_OUTPUT=$(mktemp "$STATE/manual-selection-output-XXXXXXXX") || return 2
    python3 -c 'import json,sys; json.dump({"runId":json.load(open(sys.argv[1])),"milestone":sys.argv[2]=="4"},open(sys.argv[3],"w"))' \
      "$STATE/run-id.json" "$NUMBER" "$SELECTION_INPUT"
    if ! render_step "step-$NUMBER-selection" \
      dpm script --dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" \
      --script-name Cap.Examples.BabyCdf.Live:manualRoundCandidates --input-file "$SELECTION_INPUT" \
      --ledger-host 127.0.0.1 --ledger-port "$LEDGER_PORT" --wall-clock-time \
      --upload-dar false --output-file "$SELECTION_OUTPUT"; then
      rm -f -- "$SELECTION_INPUT" "$SELECTION_OUTPUT"
      return 2
    fi
    VERDICT_SNAPSHOT=$(mktemp -d "$STATE/manual-verdicts-XXXXXXXX") || return 2
    trap 'rm -f -- "$VERDICT_SNAPSHOT"/names "$VERDICT_SNAPSHOT"/babycdf-no-vote-v1-*.verdict; rmdir "$VERDICT_SNAPSHOT" 2>/dev/null || :' EXIT HUP INT TERM
    if [ -z "${BABYCDF_INTAKE_JOURNAL:-}" ]; then
      python3 -c 'import json,hashlib,sys; print("\n".join("babycdf-no-vote-v1-"+hashlib.sha256(c["roundId"].encode()).hexdigest()+".verdict" for c in json.load(open(sys.argv[1]))))' "$SELECTION_OUTPUT" > "$VERDICT_SNAPSHOT/names"
      while IFS= read -r verdict_name; do
        compose exec -T intake cat "/journal/$verdict_name" < /dev/null > "$VERDICT_SNAPSHOT/$verdict_name" 2>/dev/null || :
      done < "$VERDICT_SNAPSHOT/names"
    fi
    STEP4_ROUND=$(python3 "$HERE/select-manual-round.py" "$SELECTION_OUTPUT" \
      "${BABYCDF_INTAKE_JOURNAL:-$VERDICT_SNAPSHOT}" "$NUMBER" \
      --selector "${2:-}" --interval-millis "${INTAKE_POLL_MILLIS:-1000}") || {
      rm -f -- "$SELECTION_INPUT" "$SELECTION_OUTPUT"
      return 2
    }
    SCRIPT=proposalVoteFor
    if [ "$NUMBER" = 4 ]; then SCRIPT=milestoneVoteHandoffFor; fi
    VERDICT_NAME=$(python3 -c 'import hashlib,sys; print("babycdf-no-vote-v1-"+hashlib.sha256(sys.argv[1].encode()).hexdigest()+".verdict")' "$STEP4_ROUND")
    VERDICT_IDENTITY=$(python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "${BABYCDF_INTAKE_JOURNAL:-$VERDICT_SNAPSHOT}/$VERDICT_NAME") || return 2
    SELECTION_OUTPUT_RECHECK=$SELECTION_OUTPUT
    rm -f -- "$SELECTION_INPUT"
    trap 'rm -f -- "${SELECTION_OUTPUT_RECHECK:-}" "$VERDICT_SNAPSHOT"/names "$VERDICT_SNAPSHOT"/babycdf-no-vote-v1-*.verdict; rmdir "$VERDICT_SNAPSHOT" 2>/dev/null || :' EXIT HUP INT TERM
  fi
  # Steps 4 and 5: hold an exclusive per-step lock for the whole attempt, so a
  # recovery cannot run while a submission may be in flight and two runs of the
  # SAME step cannot overlap. One helper, step_lock_acquire, owns the atomic
  # mkdir; the trap is installed IMMEDIATELY after acquiring, so no failure
  # between here and the dpm invocation can leak the lock.
  #
  # Step 5 needs this for the same reason step 4 does, and the one-shot
  # requirement is why: the guard above runs before any lock exists, so two
  # simultaneous `step 5` invocations could both pass it and both allocate a
  # coupon from a single approval. The Daml side cannot serialize them either,
  # because the allocation submit happens before the anchor advance. The anchor
  # is deliberately NOT moved before the allocation: doing so would strand a
  # retry after a failed allocation, which is worse than this lock. Scope is
  # stated plainly: cooperative and process-scoped, so it excludes concurrent
  # runner invocations, which is the supported case, and cannot exclude an
  # external ledger client, which is explicitly unsupported.
  if [ "$NUMBER" = 3 ] || [ "$NUMBER" = 4 ] || [ "$NUMBER" = 5 ]; then
    step_lock_acquire "$NUMBER" || return 2
    trap 'step_cleanup' EXIT
    trap 'step_cleanup signal; exit 2' HUP INT TERM
    # Close the time-of-check/time-of-use window. The one-shot guard above ran
    # before the lock existed, so a concurrent run of this step may have
    # completed in between and written the marker or the result. Both are
    # rechecked here, now that the lock is held, and a late loser refuses
    # instead of running a second vote or a second allocation.
    if [ -e "$STATE/step-$NUMBER.attempted" ] || [ -e "$STATE/step-$NUMBER.json" ]; then
      echo "Refused step $NUMBER: another step-$NUMBER run completed while this one" >&2
      echo 'was starting, so an attempt marker or result already exists.' >&2
      echo 'Reconcile read-only; nothing was created or changed here.' >&2
      return 2
    fi
  fi
  if [ "$NUMBER" = 3 ] || [ "$NUMBER" = 4 ]; then
    if [ -z "${BABYCDF_INTAKE_JOURNAL:-}" ]; then
      compose exec -T intake cat "/journal/$VERDICT_NAME" < /dev/null > "$VERDICT_SNAPSHOT/$VERDICT_NAME" 2>/dev/null || : > "$VERDICT_SNAPSHOT/$VERDICT_NAME"
    fi
    if ! python3 "$HERE/select-manual-round.py" "$SELECTION_OUTPUT_RECHECK" \
      "${BABYCDF_INTAKE_JOURNAL:-$VERDICT_SNAPSHOT}" "$NUMBER" \
      --selector "$STEP4_ROUND" --interval-millis "${INTAKE_POLL_MILLIS:-1000}" --identity "$VERDICT_IDENTITY" >/dev/null; then
      rm -f -- "$SELECTION_OUTPUT_RECHECK"
      return 2
    fi
    rm -f -- "$SELECTION_OUTPUT_RECHECK"
  fi
  # Everything that can still fail is prepared BEFORE the one-shot marker is
  # written, so a failure here does not leave a marker that blocks every
  # later retry. The raw log is append-only across runs, so the attempt is
  # bound to a byte offset in the configured log, never to a guessed path.
  STEP_LOG="$RAW_DIR/step-$NUMBER.log"
  if ! mkdir -p "$RAW_DIR" 2>/dev/null || ! : >> "$STEP_LOG" 2>/dev/null; then
    echo "Refused step $NUMBER: cannot open $STEP_LOG for append." >&2
    return 2
  fi
  STEP_META=$(mktemp "$STATE/step-$NUMBER-meta-XXXXXXXX") || {
    echo "Refused step $NUMBER: cannot create attempt metadata." >&2
    return 2
  }
  if ! python3 -c 'import json,os,sys; p=sys.argv[2]; json.dump({"log_path": os.path.realpath(p), "log_offset": os.path.getsize(p), "step": int(sys.argv[3])}, open(sys.argv[1], "w"))' \
      "$STEP_META" "$STEP_LOG" "$NUMBER"; then
    rm -f -- "$STEP_META"
    echo "Refused step $NUMBER: cannot record attempt metadata." >&2
    return 2
  fi
  NEXT=$(mktemp "$STATE/step-$NUMBER-next-XXXXXXXX") || {
    rm -f -- "$STEP_META"
    echo "Refused step $NUMBER: cannot create the output file." >&2
    return 2
  }
  # Only now, with the log open and metadata and output files in hand, is the
  # one-shot marker written, together with the metadata that bounds it.
  mv "$STEP_META" "$STATE/step-$NUMBER.attempted.attempt"
  : > "$STATE/step-$NUMBER.attempted"
  export BABYCDF_STEP4_LOG="$STEP_LOG"
  trap 'rm -f -- "${NEXT:-}"; step_cleanup' EXIT
  trap 'step_cleanup signal; rm -f -- "${NEXT:-}"; exit 2' HUP INT TERM
  # The selector variant takes a record, so it needs its own input file. It is
  # built next to the state it describes and is never a template expansion.
  STEP_INPUT="$STATE/run-id.json"
  # Step 5 takes this run's selected milestone round, not an inline approval.
  if [ "$NUMBER" = 5 ]; then
    STEP_INPUT=$INPUT
  fi
  # Step 4 now returns a record, so the bare form needs an input record too.
  if [ "$NUMBER" = 4 ] && [ -z "${STEP4_ROUND:-}" ]; then
    STEP_INPUT="$STATE/run-id.json"
  fi
  if { [ "$NUMBER" = 3 ] || [ "$NUMBER" = 4 ]; } && [ -n "${STEP4_ROUND:-}" ]; then
    SEL_NEXT=$(mktemp "$STATE/step-$NUMBER-selector-XXXXXXXX")
    python3 -c 'import json,sys; json.dump({"runId": json.load(open(sys.argv[1])), "round": sys.argv[2]}, open(sys.argv[3], "w"))' \
      "$STATE/run-id.json" "$STEP4_ROUND" "$SEL_NEXT"
    STEP_INPUT=$SEL_NEXT
    trap 'rm -f -- "${NEXT:-}" "${SEL_NEXT:-}"; step_cleanup' EXIT
    trap 'step_cleanup signal; rm -f -- "${NEXT:-}" "${SEL_NEXT:-}"; exit 2' HUP INT TERM
    printf 'Explicit round selector: %s\n' "$STEP4_ROUND" >&2
  fi
  if [ "$NUMBER" = 3 ] || [ "$NUMBER" = 4 ] || [ "$NUMBER" = 5 ]; then
    # Run the whole render in a background subshell and record its pid, so the
    # lock provably covers the child's entire lifetime: step_cleanup waits for
    # this pid before releasing, and retains the lock if it cannot reap it.
    # Step 5 uses the identical pattern, so an interrupted allocation is
    # retained as uncertain exactly like an interrupted vote.
    render_step "step-$NUMBER" \
      dpm script --dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" \
      --script-name "Cap.Examples.BabyCdf.Live:$SCRIPT" --input-file "$STEP_INPUT" \
      --ledger-host 127.0.0.1 --ledger-port "$LEDGER_PORT" --wall-clock-time \
      --upload-dar true --output-file "$NEXT" &
    STEP4_CHILD=$!
    _step4_status=0
    wait "$STEP4_CHILD" || _step4_status=$?
    STEP4_CHILD=''
    if [ "$_step4_status" -ne 0 ]; then
      return "$_step4_status"
    fi
  else
    render_step "step-$NUMBER" \
      dpm script --dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" \
      --script-name "Cap.Examples.BabyCdf.Live:$SCRIPT" --input-file "$STEP_INPUT" \
      --ledger-host 127.0.0.1 --ledger-port "$LEDGER_PORT" --wall-clock-time \
      --upload-dar true --output-file "$NEXT"
  fi
  if [ "$NUMBER" = 4 ]; then
    cp "$STEP_INPUT" "$STATE/step-4-selection.json"
  fi
  mv "$NEXT" "$STATE/step-$NUMBER.json"
  if [ -n "${VERDICT_SNAPSHOT:-}" ]; then
    rm -f -- "$VERDICT_SNAPSHOT"/names "$VERDICT_SNAPSHOT"/babycdf-no-vote-v1-*.verdict
    rmdir "$VERDICT_SNAPSHOT" 2>/dev/null || :
  fi
  step_lock_release
  trap - EXIT HUP INT TERM
  rm -f -- "${SEL_NEXT:-}"
}

# Clears ONLY the step-4 attempt marker, and only when an independent
# fail-closed check proves this network's step 4 never reached the ledger.
#
# This is not a retry framework and not a reset. It deletes exactly one
# fixed path, after proof, on an explicit operator command, and it refuses on
# any uncertainty. `down` remains the only thing that clears markers wholesale.
# Exclusive per-step lock, the single implementation, shared by steps 4 and 5.
# mkdir is atomic, so the directory IS the lock. The holder's pid is recorded
# so a lock left by a dead process is distinguishable from a live one; a lock
# whose owner cannot be determined is treated as held and never broken.
# Nothing here deletes a marker. Cooperative and process-scoped: it serializes
# concurrent runner invocations and cannot exclude an external ledger client.
#
# The lock path carries the step number, so a step-4 lock and a step-5 lock are
# distinct files and neither blocks the other. Messages name the actual step,
# so an operator reconciling a retained lock knows which submission is in
# doubt.
STEP4_LOCK=''
STEP_LOCK_NUMBER=''
step_lock_acquire() {
  _step=$1
  _lock="$STATE/step-$_step.lock"
  if mkdir "$_lock" 2>/dev/null; then
    printf '%s\n' "$$" > "$_lock/pid"
    STEP4_LOCK=$_lock
    STEP_LOCK_NUMBER=$_step
    return 0
  fi
  if [ -e "$_lock/uncertain" ]; then
    echo "Refused: $_lock records an interrupted step-$_step attempt whose ledger" >&2
    echo 'outcome is unknown, so it is retained permanently. Reconcile' >&2
    echo 'read-only; only down clears it, and that destroys the network.' >&2
    return 2
  fi
  _owner=$(cat "$_lock/pid" 2>/dev/null || echo '')
  case "$_owner" in
    '' | *[!0-9]*)
      echo "Refused: a lock exists at $_lock but its owner cannot be" >&2
      echo 'determined, so it is treated as held. Reconcile read-only.' >&2
      return 2 ;;
  esac
  if kill -0 "$_owner" 2>/dev/null; then
    echo "Refused: another step-$_step run (pid $_owner) holds $_lock." >&2
    return 2
  fi
  echo "Refused: a stale lock from pid $_owner remains at $_lock." >&2
  echo 'Its run ended without releasing, so its ledger outcome is unknown.' >&2
  echo 'Reconcile read-only; this command never clears a lock it did not take.' >&2
  return 2
}

# Release only a lock THIS process took. The pid file is removed before the
# directory, or the directory would never be empty enough to remove.
step_lock_release() {
  # An uncertain attempt never releases, regardless of caller.
  if [ -n "${STEP4_UNCERTAIN:-}" ]; then
    return 0
  fi
  if [ -n "${STEP4_LOCK:-}" ] && [ -e "$STEP4_LOCK/uncertain" ]; then
    return 0
  fi
  if [ -n "${STEP4_LOCK:-}" ]; then
    rm -f -- "$STEP4_LOCK/pid"
    rmdir "$STEP4_LOCK" 2>/dev/null || :
    STEP4_LOCK=''
    STEP_LOCK_NUMBER=''
  fi
}

# Signal-safe cleanup, deliberately fail-closed.
#
# STEP4_CHILD is the render_step SUBSHELL, not dpm itself: dpm runs inside a
# pipeline in that subshell, so reaping the subshell does NOT prove the
# submitting process died. Releasing the lock on that basis could let a
# second step 4 start while a vote is still in flight.
#
# So: any interruption while a child had been started marks the attempt
# UNCERTAIN, and an uncertain attempt NEVER releases the lock. The marker is
# both an in-shell flag and a file, so repeated cleanup (signal trap followed
# by the EXIT trap) cannot clear it, and a later run reports a stale lock
# instead of assuming the ledger outcome is known. This is retention by
# choice, in preference to supervising process groups.
STEP4_CHILD=''
STEP4_UNCERTAIN=''

step_mark_uncertain() {
  STEP4_UNCERTAIN=1
  if [ -n "${STEP4_LOCK:-}" ]; then
    printf 'interrupted while a step-%s child was running\n' "${STEP_LOCK_NUMBER:-?}" \
      >> "$STEP4_LOCK/uncertain" 2>/dev/null || :
  fi
}

step_cleanup() {
  if [ -n "${VERDICT_SNAPSHOT:-}" ]; then
    rm -f -- "$VERDICT_SNAPSHOT"/names "$VERDICT_SNAPSHOT"/babycdf-no-vote-v1-*.verdict
    rmdir "$VERDICT_SNAPSHOT" 2>/dev/null || :
  fi
  _sig=${1:-}
  if [ -n "$_sig" ] && [ -n "${STEP4_CHILD:-}" ]; then
    # Interrupted with a child outstanding: sticky-uncertain, whatever
    # happens next. Signalling the subshell does not prove dpm stopped.
    step_mark_uncertain
    kill -TERM "$STEP4_CHILD" 2>/dev/null || :
    wait "$STEP4_CHILD" 2>/dev/null || :
  fi
  if [ -n "${STEP4_UNCERTAIN:-}" ] || \
     { [ -n "${STEP4_LOCK:-}" ] && [ -e "$STEP4_LOCK/uncertain" ]; }; then
    STEP4_UNCERTAIN=1
    printf 'Step %s was interrupted while a submission may have been in flight.\n' "${STEP_LOCK_NUMBER:-4}" >&2
    echo 'The lock is RETAINED so a later run reports it as stale, because' >&2
    echo 'reaping the render shell does not prove the submitting process' >&2
    echo 'stopped. Reconcile read-only; nothing is cleared automatically.' >&2
    STEP4_CHILD=''
    return 0
  fi
  if [ -n "${STEP4_CHILD:-}" ] && kill -0 "$STEP4_CHILD" 2>/dev/null; then
    # A child is still alive with no signal recorded: still uncertain.
    step_mark_uncertain
    STEP4_CHILD=''
    return 0
  fi
  STEP4_CHILD=''
  step_lock_release
}

recover_step4_marker() {
  if [ -z "$RAW_DIR" ]; then
    babycdf_build_root "$HERE/.." || return 2
    RAW_DIR="$BABYCDF_BUILD_ROOT/demo-logs"
  fi
  # Recovery must not run while a step-4 attempt may be in flight. The trap
  # is installed IMMEDIATELY after acquiring, so a signal cannot leak the
  # lock between here and the explicit releases below.
  #
  # This helper is step 4 ONLY, deliberately: it takes the step-4 lock and it
  # clears exactly the step-4 marker. It never touches a step-5 marker or a
  # step-5 lock. A step 5 whose outcome is uncertain has no recovery command
  # at all and stays blocked until `down`, because proving that a coupon
  # allocation never reached the ledger is not what the step-4 log checker
  # does.
  step_lock_acquire 4 || return 2
  trap 'step_cleanup' EXIT
  trap 'step_cleanup signal; exit 2' HUP INT TERM
  echo 'Checking whether step 4 can be proven to have made no ledger submission.' >&2
  # The checker reads the exact log span this attempt recorded. Metadata that
  # is missing, stale or inconsistent is a refusal, never a fallback.
  STEP4_META="$STATE/step-4.attempted.attempt"
  if [ ! -f "$STEP4_META" ]; then
    echo 'Refused: no attempt metadata beside the step-4 marker, so the log span' >&2
    echo 'cannot be established. This marker predates bounded recovery.' >&2
    echo 'The marker is retained. Reconcile read-only.' >&2
    step_lock_release
    return 2
  fi
  STEP4_LOG=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["log_path"])' "$STEP4_META" 2>/dev/null) || {
    echo 'Refused: attempt metadata is unreadable; the marker is retained.' >&2
    step_lock_release
    return 2
  }
  if ! BABYCDF_STEP4_LOG="$STEP4_LOG" python3 "$HERE/step4-marker-recovery.py"; then
    echo 'Refused: the attempt marker is retained. Reconcile read-only.' >&2
    step_lock_release
    return 2
  fi
  if [ ! -e "$STATE/step-4.attempted" ]; then
    echo 'Nothing to clear.' >&2
    step_lock_release
    return 0
  fi
  rm -f -- "$STATE/step-4.attempted" "$STEP4_META"
  step_lock_release
  printf 'Cleared %s after proof of no submission.\n' "$STATE/step-4.attempted" >&2
  printf 'Rerun step 4 with an explicit round selector:\n' >&2
  printf '  ./run-demo.sh step 4 <round-id-or-comment-id>\n' >&2
}

# One OPTIONAL round. These are side demonstrations, not part of the journey:
#
#   * They do not advance the run anchor, so the main steps are unaffected and
#     `step 3` still works after `opt-step 1`.
#   * Their markers and outputs use an `opt-step-N` prefix of their own, so
#     they can never satisfy or block a main step's prerequisite, and their raw
#     log cannot collide with `step-1` or the bootstrap log.
#   * `all` ignores them entirely.
run_opt_step() {
  case "$1" in 2|3|4|5) echo 'Optional source ballot fixtures are retired in integrated mode. Nothing was run.' >&2; return 2;; esac
  if [ -z "$RAW_DIR" ]; then
    babycdf_build_root "$HERE/.." || return 2
    RAW_DIR="$BABYCDF_BUILD_ROOT/demo-logs"
  fi
  case "$1" in
    1) OPT=1; SCRIPT=staleRuleChange; OPT_PREREQ=step-2.json
       OPT_TITLE='stale rule change: approved by vote, refused at execution' ;;
    2) OPT=2; SCRIPT=credentialRefusals; OPT_PREREQ=bootstrap.json
       OPT_TITLE='credentials: asserted group mismatch; foreign lookup privacy, not issuer authority' ;;
    3) OPT=3; SCRIPT=noQuorum; OPT_PREREQ=bootstrap.json
       OPT_TITLE='no quorum: two core YES, five absent; Lapsed, zero executions' ;;
    4) OPT=4; SCRIPT=doubleVote; OPT_PREREQ=bootstrap.json
       OPT_TITLE='double vote: consumed ballot and asserted already-cast refusal' ;;
    5) OPT=5; SCRIPT=outsiderRefusals; OPT_PREREQ=bootstrap.json
       OPT_TITLE='outsider: visibility separated from unauthorized proposer; live ballot owner control' ;;
    '') echo 'Usage: ./run-demo.sh opt-step N   (optional rounds 1..5)' >&2; return 2 ;;
    *) echo "Unknown optional round '$1'; choose 1..5." >&2; return 2 ;;
  esac
  echo "OPTIONAL round $OPT: $OPT_TITLE" >&2
  echo "EXPERIMENTAL: host submits as synthetic opener/voters, not agent user." >&2
  # Needs a run that has reached step 2, because it acts against the activated
  # v2 rule book. The anchor itself is checked in the script; this is the
  # cheap local check that gives a clear refusal before starting a JVM.
  if [ ! -f "$STATE/$OPT_PREREQ" ]; then
    if [ "$OPT" = 1 ]; then
      echo "Refused optional round $OPT: needs step 2 to have completed (no $STATE/$OPT_PREREQ)." >&2
    else
      echo "Refused optional round $OPT: needs bootstrap (no $STATE/$OPT_PREREQ); no main voting step is required." >&2
    fi
    return 2
  fi
  if [ -e "$STATE/opt-step-$OPT.json" ] || [ -e "$STATE/opt-step-$OPT.attempted" ]; then
    echo "Refused optional round $OPT: it already ran or was attempted on this network." >&2
    echo 'Each round runs once per network; after an attempt run down then up.' >&2
    return 2
  fi
  python3 "$HERE/package-gate.py" "$STATE" "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar"
  : > "$STATE/opt-step-$OPT.attempted"
  NEXT=$(mktemp "$STATE/opt-step-$OPT-next-XXXXXXXX")
  trap 'rm -f -- "$NEXT"' EXIT HUP INT TERM
  render_step "opt-step-$OPT" \
    dpm script --dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" \
    --script-name "Cap.Examples.BabyCdf.Live:$SCRIPT" --input-file "$STATE/run-id.json" \
    --ledger-host 127.0.0.1 --ledger-port "$LEDGER_PORT" --wall-clock-time \
    --upload-dar true --output-file "$NEXT"
  mv "$NEXT" "$STATE/opt-step-$OPT.json"
  trap - EXIT HUP INT TERM
}
# One batch chunk, as its own explicitly selected one-shot container.
#
# A batch is never part of the agents bring-up: it lives behind the `batch`
# Compose profile in its own overlay, which no other command loads. The
# invocation here is exactly the one INTAKE.md documents, plus -T, which every
# other `run --rm` in this script already passes.
BATCH_OVERLAY="$HERE/compose/intake-batch.yaml"
BATCH_AUTH_OVERLAY="$HERE/compose/intake-batch-auth.yaml"
BATCH_DEFAULT_SIZE=1
BATCH_MAX_SIZE=1000

# Same project, profile pinning and credential handling as compose(), with the
# two batch overlays appended IN ORDER: intake-batch-auth.yaml names a service
# that only intake-batch.yaml defines, so loading it first would make Compose
# reject the whole project.
batch_compose() {
  case "${1:-}" in
    run) worker_lifetime_run batch_compose_unlocked "$@" ;;
    *) batch_compose_unlocked "$@" ;;
  esac
}

batch_compose_unlocked() {
  if [ ! -f "$HERE/compose/.cips/8e36c20e5106014efb8348f749d9535afbc48921/cn-credentials-standard/demo/compose.yaml" ]; then
    printf 'Pinned Compose source missing; run sh %s/compose/prepare-cips.sh first.\n' "$HERE" >&2
    return 2
  fi
  if [ -n "${INTAKE_GITHUB_TOKEN_FILE:-}" ]; then
    case "$INTAKE_GITHUB_TOKEN_FILE" in
      /*) ;;
      *) echo 'INTAKE_GITHUB_TOKEN_FILE must be an absolute host path.' >&2; return 2 ;;
    esac
    docker compose -p babycdf-live --profile batch -f "$COMPOSE" \
      -f "$BATCH_OVERLAY" -f "$BATCH_AUTH_OVERLAY" "$@"
    return $?
  fi
  docker compose -p babycdf-live --profile batch -f "$COMPOSE" -f "$BATCH_OVERLAY" "$@"
}

# The ONE place the batch chunk environment is set, for every batch compose
# command. Takes kind, index, size and then the compose command to run.
#
# A shared helper rather than a copy of the three exports per call site: the
# overlay interpolates `${INTAKE_BATCH_KIND:?}` and `${INTAKE_BATCH_INDEX:?}` for
# EVERY command, `build` as much as `run`, so a call site missing them is refused
# at interpolation before Docker is reached. That is exactly what a duplicated
# export list caused once already.
#
# Still exported inside a SUBSHELL at each call site, for the reason the run path
# documents below: compose needs them in its environment, a variable assignment
# prefixed onto a shell function is not portably exported, and a later compose
# call in this process must not inherit a stale chunk.
#
# Credentials are deliberately NOT handled here. batch_compose already selects
# intake-batch-auth.yaml from INTAKE_GITHUB_TOKEN_FILE, so both paths inherit the
# same secret wiring from the one wrapper; nothing here reads a token.
batch_in_chunk_environment() {
  export INTAKE_BATCH_KIND="$1"
  export OPERATOR_BATCH_INDEX="$2"
  export OPERATOR_BATCH_SIZE="$3"
  export INTAKE_BATCH_INDEX="$(( ($2 - 1) * $3 ))"
  export INTAKE_BATCH_SIZE=1
  export COHORT_NAME="$1-$2-size-$3"
  shift 3
  batch_compose "$@"
}

# Private startup-only helper: the caller must already own the worker lifetime
# lock taken by worker_lifetime_run, so this invokes batch_compose_unlocked
# directly. The lifetime lock is deliberately non-reentrant, so going through
# batch_compose here would try to acquire the same lock twice and refuse.
# Manual cohort, worker and batch commands keep using locked batch_compose.
capture_initial_proposal_cohort_under_lifetime_lock() {
  [ -n "${WORKER_LIFETIME_LOCK:-}" ] && [ -d "$WORKER_LIFETIME_LOCK" ] || {
    echo 'Refused: initial cohort capture runs only while the worker lifetime lock is held.' >&2
    return 2
  }
  (
    export INTAKE_BATCH_KIND=proposals OPERATOR_BATCH_INDEX=1
    export OPERATOR_BATCH_SIZE="$BATCH_DEFAULT_SIZE" INTAKE_BATCH_INDEX=0 INTAKE_BATCH_SIZE=1
    export COHORT_NAME="proposals-1-size-$BATCH_DEFAULT_SIZE-item-0"
    batch_compose_unlocked run --rm --no-deps -T cohort-capture < /dev/null
  )
}

run_cohort_workers() {
  _cohort_kind=$1; _cohort_index=$2; _cohort_size=$3
  _cohort_offset=0
  while [ "$_cohort_offset" -lt "$_cohort_size" ]; do
    (
      export INTAKE_BATCH_KIND="$_cohort_kind" OPERATOR_BATCH_INDEX="$_cohort_index"
      export OPERATOR_BATCH_SIZE="$_cohort_size"
      export INTAKE_BATCH_INDEX="$(( ($_cohort_index - 1) * $_cohort_size + _cohort_offset ))"
      export INTAKE_BATCH_SIZE=1
      export COHORT_NAME="$_cohort_kind-$_cohort_index-size-$_cohort_size-item-$_cohort_offset"
      if [ "${INITIAL_PROPOSAL_COHORT_CAPTURED:-0}:$_cohort_kind:$_cohort_index:$_cohort_offset" != '1:proposals:1:0' ]; then
        batch_compose run --rm --no-deps -T cohort-capture < /dev/null || exit $?
      fi
      batch_compose run --rm --no-deps -T round-opener < /dev/null || exit $?
      batch_compose run --rm --no-deps -T vote-importer < /dev/null || exit $?
      if [ "${BABYCDF_HISTORICAL_REPLAY_ENABLED:-}" = true ]; then
        batch_compose run --rm --no-deps -T historical-attestor < /dev/null || exit $?
      else
        echo '[batch] Historical attestor disabled: no explicit historical authority selected.'
      fi
    ) || return $?
    _cohort_offset=$(( _cohort_offset + 1 ))
  done
}

# The per-chunk journal volume the overlay derives from kind and index. Written
# here too so the duplicate-run pre-check and the scoped cleanup name the same
# volume the overlay does, by construction.
batch_journal_volume() {
  printf 'babycdf-live_intake-batch-%s-%s-journal\n' "$1" "$2"
}

# Builds the batch image from the CURRENT sources, before every batch run.
#
# intake-batch `extends` the intake service, which shares the build DEFINITION
# but not the image: Compose names this service's image after the service, so
# `up --build` rebuilding intake leaves the batch image untouched. Once it
# exists, `run` reuses it, and a batch then runs whatever code was current when
# that image was first built rather than the code on disk now.
#
# `build cohort-capture round-opener vote-importer historical-attestor` rather than `run --build`: nothing in this demo pins or
# documents a Compose version, and `run --build` is a later Compose addition,
# while `build` has been available throughout.
#
# Takes kind, index and size and exports them around the build exactly as the run
# does: intake-batch.yaml interpolates `${INTAKE_BATCH_KIND:?}` and
# `${INTAKE_BATCH_INDEX:?}` for EVERY compose command, `build` included, so a
# build without them fails at interpolation before Docker is reached.
batch_build_image() {
  _bbkind=$1
  _bbindex=$2
  _bbsize=$3
  # The SAME chunk-environment helper the run uses, so the two cannot drift.
  ( batch_in_chunk_environment "$_bbkind" "$_bbindex" "$_bbsize" build cohort-capture round-opener vote-importer historical-attestor < /dev/null )
}

# Normalizes nothing and REFUSES a non-canonical index, deliberately.
#
# `01` and `1` would interpolate into two DIFFERENT journal volume names, so the
# opener lock could not prevent a duplicate run of one chunk. Silently rewriting
# `01` to `1` would also hide a scripted typo, so a non-canonical index is a
# clear refusal naming the canonical form instead.
batch_valid_index() {
  case "$1" in
    '') echo 'batch needs a 1-based chunk index.' >&2; return 2 ;;
    *[!0-9]*) printf 'batch index must be a positive integer, not %s.\n' "$1" >&2; return 2 ;;
    0) echo 'batch index is 1-based; 0 is not a chunk.' >&2; return 2 ;;
    0*) printf 'batch index must have no leading zeros: use %s, not %s.\n' "${1#"${1%%[!0]*}"}" "$1" >&2
        echo 'A leading zero would name a second journal volume for one chunk,' >&2
        echo 'so the opener lock could not stop a duplicate run.' >&2
        return 2 ;;
    ???????*) printf 'batch index %s is implausibly large.\n' "$1" >&2; return 2 ;;
  esac
  return 0
}

run_batch() {
  _bkind=${1:-}
  _bindex=${2:-}
  _bsize=$BATCH_DEFAULT_SIZE
  if [ -n "${3:-}" ]; then
    if [ "$3" != --size ]; then
      printf 'Unknown batch option %s; only --size N is accepted.\n' "$3" >&2
      return 2
    fi
    _bsize=${4:-}
  fi
  case "$_bkind" in
    proposals | milestones) ;;
    '') echo 'Usage: ./run-demo.sh batch <proposals|milestones> <index> [--size N]' >&2; return 2 ;;
    *) printf 'batch kind must be proposals or milestones, not %s.\n' "$_bkind" >&2
       echo 'The singular inventory tokens (proposal, milestone) are not accepted.' >&2
       return 2 ;;
  esac
  batch_valid_index "$_bindex" || return 2
  case "$_bsize" in
    '' | *[!0-9]*| 0* | ?????*)
      printf 'batch --size must be 1..%s, not %s.\n' "$BATCH_MAX_SIZE" "${_bsize:-empty}" >&2
      return 2 ;;
  esac
  if [ "$_bsize" -lt 1 ] || [ "$_bsize" -gt "$BATCH_MAX_SIZE" ]; then
    printf 'batch --size must be 1..%s, not %s.\n' "$BATCH_MAX_SIZE" "$_bsize" >&2
    return 2
  fi
  # The overlay runs with --no-deps and network_mode: service:canton, so nothing
  # starts Canton for a batch and the container has no network of its own. A
  # stopped stack is therefore a clear refusal, not a container that waits.
  if [ -z "$(compose ps --status running -q canton 2>/dev/null)" ]; then
    echo 'Refused batch: the demo stack is not up (canton is not running).' >&2
    echo 'The batch overlay uses --no-deps and joins canton network namespace,' >&2
    echo 'so it cannot start or wait for it. Run ./run-demo.sh up first.' >&2
    return 2
  fi
  _bvolume=$(batch_journal_volume "$_bkind" "$_bindex")
  # Duplicate concurrent run of the SAME chunk: the second container would die
  # on the exclusive source-opener.lock and exit 1, which is OUTSIDE the
  # 0/2/3/4/5 batch contract. Detecting the clash before launching reports it as
  # what it is instead of as a batch outcome. Distinct chunks have distinct
  # volumes, so this never blocks legitimate concurrency.
  _bholder=$(docker ps --filter "volume=$_bvolume" --format '{{.Names}}' 2>/dev/null || :)
  if [ -n "$_bholder" ]; then
    printf 'Refused batch %s %s: a container already holds its journal %s:\n' \
      "$_bkind" "$_bindex" "$_bvolume" >&2
    printf '  %s\n' "$_bholder" >&2
    echo 'One chunk is one journal and the opener lock is exclusive and fail-fast,' >&2
    echo 'so a second run of the same chunk would exit 1 on the lock rather than' >&2
    echo 'return a batch outcome. Run a DIFFERENT chunk concurrently, or wait.' >&2
    return 2
  fi
  if [ -z "$RAW_DIR" ]; then
    babycdf_build_root "$HERE/.." || return 2
    RAW_DIR="$BABYCDF_BUILD_ROOT/demo-logs"
  fi
  if ! mkdir -p "$RAW_DIR" 2>/dev/null; then
    printf 'Refused batch: cannot create the raw-log directory %s.\n' "$RAW_DIR" >&2
    return 2
  fi
  # One log per invocation, so a concurrent batch never appends into the log
  # this run greps for its own lock message and its own start line.
  _blog="$RAW_DIR/batch-$_bkind-$_bindex-$(date +%Y%m%d-%H%M%S)-$$.log"
  # Published explicitly: start_first_batch greps THIS log for the empty-partition
  # message, so the path is part of the contract rather than a leaked local.
  BATCH_LAST_LOG=$_blog
  _bstat="$_blog.status"
  printf '[batch] %s chunk %s (size %s), journal %s\n' "$_bkind" "$_bindex" "$_bsize" "$_bvolume"
  # Before the run, never after: `run` would otherwise reuse an image built from
  # older sources, and the batch would report an outcome for code that is no
  # longer on disk. Every batch caller reaches this one function, so `up`'s
  # automatic batches and an ad hoc `./run-demo.sh batch ...` are both covered.
  # Exit 2 deliberately, the same refusal code every other pre-launch check in
  # this function uses: nothing was opened and no vote was cast, so it must not
  # look like a batch outcome (3 failed) or a catalogue wait timing out (4).
  if ! batch_build_image "$_bkind" "$_bindex" "$_bsize"; then
    printf 'Refused batch %s %s: building the batch image failed (exit 2, before any batch ran).\n' \
      "$_bkind" "$_bindex" >&2
    return 2
  fi
  # POSIX sh has no pipefail, so the container status is carried out through a
  # status file exactly as render_step does; the pipeline's own status would be
  # tee's and a failed batch would look successful.
  # The three batch variables are EXPORTED inside a subshell rather than
  # prefixed onto the call. POSIX leaves it unspecified whether a variable
  # assignment preceding a shell FUNCTION is exported to that function's
  # children, and compose needs them in its environment for `${VAR:?}`
  # interpolation. The subshell also keeps them out of this shell, so a later
  # compose call in the same process cannot inherit a stale chunk.
  #
  # `< /dev/null` matches every other run/exec in this file: a one-shot
  # container must never consume the runner's stdin.
  { { _binner=0
      (
        run_cohort_workers "$_bkind" "$_bindex" "$_bsize" < /dev/null 2>&1
      ) || _binner=$?
      printf '%s\n' "$_binner" > "$_bstat"; } | tee "$_blog"; }
  _bstatus=$(cat "$_bstat" 2>/dev/null || echo 1)
  rm -f -- "$_bstat"
  case "$_bstatus" in '' | *[!0-9]*) _bstatus=1 ;; esac
  if [ "$_bstatus" -eq 1 ] && grep -q 'opener writer already active' "$_blog" 2>/dev/null; then
    printf '[batch] %s %s exited 1 on the journal lock %s, NOT a batch outcome.\n' \
      "$_bkind" "$_bindex" "$_bvolume" >&2
    echo '[batch] Another opener holds that chunk journal. Exit 1 is outside the' >&2
    echo '[batch] 0/2/3/4/5 contract; nothing was opened and no vote was cast.' >&2
  fi
  printf '[batch] %s chunk %s finished: exit %s (0 complete, 2 uncertain/pre-launch refusal (including build failure), 3 failed, 4 incomplete/catalogue wait timed out (start up or INCREMENTAL), 5 receipt identity mismatch)\n' \
    "$_bkind" "$_bindex" "$_bstatus"
  printf '[batch] Full batch log: %s\n' "$_blog"
  return "$_bstatus"
}

# Bounded wait for an approval to exist before the MILESTONE batches.
#
# A milestone batch partitions only milestones whose parent proposal is already
# APPROVED on the demo ledger, so with no approval its chunks are empty and the
# run opens nothing. `ledger.sh votes` is the existing read-only count; nothing
# new queries the ledger here. A timeout SKIPS the milestone batches with a
# clear message: no approval yet is a state of the demo, not a startup failure.
#
# Return codes are distinct on purpose, so the caller can narrate the actual
# reason instead of collapsing every outcome into "no approval":
#   0  at least one approval exists
#   2  the bound elapsed with the ledger readable and reporting zero
#   3  the ledger read itself failed or returned an unusable count
#   4  BABYCDF_BATCH_APPROVAL_TIMEOUT is not a valid configuration value
wait_for_approved_parent() {
  # `${VAR-default}` rather than `${VAR:-default}`: only an UNSET variable may
  # take the default. An explicitly EMPTY value is a configuration error, not a
  # silent fallback to 300 s, so a broken export is reported instead of
  # changing the bound behind the operator's back.
  _await_timeout=${BABYCDF_BATCH_APPROVAL_TIMEOUT-300}
  case "$_await_timeout" in
    '' | *[!0-9]* | ??????*)
      printf '[up] BABYCDF_BATCH_APPROVAL_TIMEOUT must be a non-negative integer number of seconds, not %s.\n' \
        "${BABYCDF_BATCH_APPROVAL_TIMEOUT:-empty}" >&2
      return 4 ;;
  esac
  _await_poll=${BABYCDF_BATCH_APPROVAL_POLL-5}
  case "$_await_poll" in
    '' | *[!0-9]* | 0 | ?????*)
      printf '[up] BABYCDF_BATCH_APPROVAL_POLL must be a positive integer number of seconds, not %s.\n' \
        "${BABYCDF_BATCH_APPROVAL_POLL:-empty}" >&2
      return 4 ;;
  esac
  _await_deadline=$(( $(date +%s) + _await_timeout ))
  printf '[up] Waiting up to %ss for at least one approved grant proposal before the milestone batches.\n' \
    "$_await_timeout"
  while :; do
    # The read status is captured SEPARATELY from the parsed count, so an
    # unreachable or failing ledger is never reported as a legitimate zero.
    _await_raw=''
    _await_read=0
    _await_raw=$(sh "$HERE/ledger.sh" votes 2>/dev/null) || _await_read=$?
    if [ "$_await_read" -ne 0 ]; then
      printf '[up] Could not read the approval count: ledger.sh votes exited %s.\n' "$_await_read" >&2
      return 3
    fi
    _await_count=$(printf '%s\n' "$_await_raw" \
      | awk '$1 == "ApprovedGrantProposal" { print $2; exit }')
    case "$_await_count" in
      '' | *[!0-9]*)
        printf '[up] Could not read the approval count: no usable ApprovedGrantProposal line (got %s).\n' \
          "${_await_count:-empty}" >&2
        return 3 ;;
    esac
    if [ "$_await_count" -gt 0 ]; then
      printf '[up] %s approved grant proposal(s) on the ledger; milestone batches can open rounds.\n' \
        "$_await_count"
      return 0
    fi
    if [ "$(date +%s)" -ge "$_await_deadline" ]; then
      printf '[up] No approved grant proposal within %ss (the ledger reported zero).\n' "$_await_timeout" >&2
      return 2
    fi
    sleep "$_await_poll"
  done
}

# ONE batch chunk of a kind, index 1, for the default `up`.
#
# Deliberately the FIRST chunk only, and deliberately AFTER start_agents. Chunk
# 1 is the oldest by catalogue `updated_at`, so the default `up` always exercises
# the same, lowest-numbered slice of the catalogue: a bounded, predictable amount
# of opening work. Every other chunk is explicit operator work through
# `./run-demo.sh batch <kind> <index>`, which is unchanged.
#
# After the agents because a cold catalogue sweep per batch can exceed the
# 180..1800 s startup bound that bounds service readiness; this run is narrated
# work after the stack is ready, and its exit code is never allowed to crash `up`.
start_first_batch() {
  _batch_kind=$1
  BATCH_LAST_LOG=''
  _batch_code=0
  run_batch "$_batch_kind" 1 || _batch_code=$?
  if [ "$_batch_code" -ne 0 ]; then
    # An EMPTY partition is not a failure of the run. Java raises
    # "no valid batch indexes (0 batches)" when nothing of that kind is
    # eligible, which for milestones is the ordinary state when approvals
    # exist but no approved-parent milestone does. Detecting that exact
    # message keeps a legitimate emptiness out of the failure narration.
    if grep -q 'no valid batch indexes' "${BATCH_LAST_LOG:-/dev/null}" 2>/dev/null; then
      printf '[up] No %s batches to run: the catalogue holds no eligible source of that kind.\n' \
        "$_batch_kind"
      return 0
    fi
    printf '[up] First %s batch exited %s; continuing.\n' "$_batch_kind" "$_batch_code" >&2
  fi
  return 0
}

start_batches() {
  echo '[up] Batches open rounds and register delegated votes; FULL stays catalogue-only.'
  echo '[up] The default up runs ONE proposal chunk and ONE milestone chunk, both index 1.'
  echo '[up] Every other chunk is explicit: ./run-demo.sh batch <proposals|milestones> <index>'
  echo '[up] INCREMENTAL only updates the catalogue; it never opens milestones.'
  echo '[up] After later parent approval, run an explicit milestone cohort batch.'
  echo '[up] Batch journals live for ONE live network: down clears them, behind the'
  echo '[up] same unresolved-intent gate as the other writer journals.'
  start_first_batch proposals
  _batches_wait=0
  wait_for_approved_parent || _batches_wait=$?
  case "$_batches_wait" in
    0) start_first_batch milestones ;;
    2) echo '[up] Milestone batches SKIPPED: no approved parent proposal yet, so every' >&2
       echo '[up] milestone chunk would be empty. This is not a failure. Approve a' >&2
       echo '[up] proposal, then explicitly run its milestone cohort workers.' >&2
       echo '[up] Catalogue INCREMENTAL does not open rounds or register votes.' >&2
       echo '[up] To open a whole chunk at once instead, run it explicitly:' >&2
       echo '[up]   ./run-demo.sh batch milestones <index>' >&2 ;;
    3) echo '[up] Milestone batches SKIPPED: the approval count could not be read, so' >&2
       echo '[up] whether a parent is approved is UNKNOWN. Failing closed to a skip;' >&2
       echo '[up] this is not evidence that no approval exists.' >&2 ;;
    *) echo '[up] Milestone batches SKIPPED: the approval wait is misconfigured. Fix' >&2
       echo '[up] BABYCDF_BATCH_APPROVAL_TIMEOUT/_POLL and run the milestone chunks' >&2
       echo '[up] explicitly with: ./run-demo.sh batch milestones <index>' >&2 ;;
  esac
  return 0
}

# Intake FULL is OPT-IN: `up --full` runs it, the default `up` does not.
#
# FULL is a cold ~3500-request catalogue run that takes longer than the
# 180..1800 s startup bound, so making it the default meant every `up` paid for
# a lifecycle that usually cannot finish. Nothing needs it any more:
# INCREMENTAL no longer calls requireCompleted() and BOOTSTRAPS its checkpoint
# from the ledger's attested catalogue state when none exists. For admit=new, a
# completed catalogue sweep (INCREMENTAL's own, or FULL's) lets INCREMENTAL
# establish its admission boundary; INCREMENTAL records it in its own journal,
# retrying after each completed sweep. A FULL run is only one way to get that
# completed sweep, not a requirement for it.
#
# The service itself is UNCHANGED and stays in the `agents` profile, so `down`'s
# writer stop, its termination confirmation and the journal gate keep addressing
# intake-full exactly as before. Only whether this function RUNS it changes.
start_agents() {
  if [ "${UP_INTAKE_FULL:-0}" = 1 ]; then
    up_stage intake-full 'Completing Intake FULL catalogue and checkpoint' compose up --no-deps --build --abort-on-container-exit --exit-code-from intake-full intake-full || return $?
    capture_initial_proposal_cohort_under_lifetime_lock || return $?
    export INITIAL_PROPOSAL_COHORT_CAPTURED=1
  fi
  up_stage services 'Waiting for Resolver and Executor first-cycle readiness' compose up -d --no-deps --build --wait --wait-timeout "${BABYCDF_STARTUP_TIMEOUT:-600}" resolver executor || return $?
  up_stage agents 'Starting Reviewer and catalogue-only INCREMENTAL (bounded cohort workers follow)' compose up -d --no-deps --build reviewer intake
}

case "${1:-help}" in
  up)
    # `up` takes NOTHING, or `--full`, or `--historical-decider`, or both of
    # them in either order, and nothing else.
    #
    # Allowlisted by name exactly like `batch --size` and `down`'s no-option
    # check, so a typo is refused rather than ignored. The argument COUNT is
    # checked too: `up --full extra` is refused rather than silently dropping
    # `extra`, because ignoring a supplied argument hides a mistaken command
    # from the operator.
    UP_INTAKE_FULL=0
    INITIAL_PROPOSAL_COHORT_CAPTURED=0
    UP_HISTORICAL_DECIDER=0
    unset BABYCDF_HISTORICAL_OPENING_ENABLED BABYCDF_HISTORICAL_REPLAY_ENABLED \
      BABYCDF_HISTORICAL_AUTHORIZATION_CID BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE \
      BABYCDF_HISTORICAL_DECIDER_PARTY BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID
    # Each option is allowlisted by name and may appear at most once, so a typo
    # or a duplicate is refused rather than ignored. Order does not matter.
    #
    # A non-option argument is still refused as a COUNT problem, naming the last
    # option it followed, exactly as the single-option form did: `up --full
    # extra` must not silently drop `extra`, because ignoring a supplied
    # argument hides a mistaken command from the operator.
    UP_LAST_OPTION=''
    while [ "$#" -gt 1 ]; do
      case "$2" in
        --full)
          if [ "$UP_INTAKE_FULL" = 1 ]; then
            echo 'up: --full given twice.' >&2
            echo 'Usage: ./run-demo.sh up [--full] [--historical-decider]' >&2
            exit 2
          fi
          UP_INTAKE_FULL=1; UP_LAST_OPTION=$2 ;;
        --historical-decider)
          if [ "$UP_HISTORICAL_DECIDER" = 1 ]; then
            echo 'up: --historical-decider given twice.' >&2
            echo 'Usage: ./run-demo.sh up [--full] [--historical-decider]' >&2
            exit 2
          fi
          UP_HISTORICAL_DECIDER=1; UP_LAST_OPTION=$2 ;;
        --*)
           # An unrecognized OPTION is always named as such, never reported as a
           # count problem, even when a valid option preceded it.
           printf 'Unknown up option %s; only --full and --historical-decider are accepted.\n' "$2" >&2
           echo 'Usage: ./run-demo.sh up [--full] [--historical-decider]' >&2
           echo 'Intake FULL is opt-in: the default up does not run it, because' >&2
           echo 'INCREMENTAL bootstraps its own checkpoint and does not need one.' >&2
           echo 'Historical opening is opt-in too: the default up provisions no' >&2
           echo 'historical decider and opens exactly the rounds it always did.' >&2
           exit 2 ;;
        *)
           # A NON-OPTION argument following a recognized option is a COUNT
           # problem, naming that option; a bare one is a plain count problem.
           if [ -n "$UP_LAST_OPTION" ]; then
             printf 'up takes no further arguments; got %s after %s.\n' \
               "$(( $# - 1 ))" "$UP_LAST_OPTION" >&2
             echo 'Usage: ./run-demo.sh up [--full] [--historical-decider]' >&2
             exit 2
           fi
           printf 'Unknown up option %s; only --full and --historical-decider are accepted.\n' "$2" >&2
           echo 'Usage: ./run-demo.sh up [--full] [--historical-decider]' >&2
           echo 'Intake FULL is opt-in: the default up does not run it, because' >&2
           echo 'INCREMENTAL bootstraps its own checkpoint and does not need one.' >&2
           echo 'Historical opening is opt-in too: the default up provisions no' >&2
           echo 'historical decider and opens exactly the rounds it always did.' >&2
           exit 2 ;;
      esac
      shift
    done
    export UP_INTAKE_FULL UP_HISTORICAL_DECIDER
    credential_validity_seconds=$(python3 "$HERE/credential_validity.py" "${BABYCDF_CREDENTIAL_VALIDITY:-30d}") || exit $?
    case "${BABYCDF_STARTUP_TIMEOUT:-600}" in ''|*[!0-9]*|0*|?????*) echo 'BABYCDF_STARTUP_TIMEOUT must be 180..1800 seconds' >&2; exit 2;; esac
    [ "${BABYCDF_STARTUP_TIMEOUT:-600}" -ge 180 ] && [ "${BABYCDF_STARTUP_TIMEOUT:-600}" -le 1800 ] || { echo 'BABYCDF_STARTUP_TIMEOUT must be 180..1800 seconds' >&2; exit 2; }
    if [ "${BABYCDF_LLM_ENABLED:-0}" = 1 ] && [ -n "${LLM_API_KEY_FILE:-}" ]; then
      case "$LLM_API_KEY_FILE" in
        /*) ;;
        *) echo 'BLOCKED: LLM file secret requires an absolute readable regular non-symlink file; see LLM.md.' >&2; exit 2 ;;
      esac
      if [ ! -f "$LLM_API_KEY_FILE" ] || [ -L "$LLM_API_KEY_FILE" ] || [ ! -r "$LLM_API_KEY_FILE" ]; then
        echo 'BLOCKED: LLM file secret requires an absolute readable regular non-symlink file; see LLM.md.' >&2
        exit 2
      fi
    fi
    # Fail before build-root creation, cleanup, stages, containers or publication.
    # This checks metadata/access only, never reads or prints credential contents.
    if [ "${INTAKE_DISCOVERY_MODE:-live}" != fixture ] || [ -n "${INTAKE_GITHUB_TOKEN_FILE:-}" ]; then
      case "${INTAKE_GITHUB_TOKEN_FILE:-}" in
        /*) ;;
        *) echo 'BLOCKED: live Intake requires an absolute readable regular token file; see GITHUB-TOKEN.md.' >&2; exit 2 ;;
      esac
      if [ ! -f "$INTAKE_GITHUB_TOKEN_FILE" ] || [ -L "$INTAKE_GITHUB_TOKEN_FILE" ] || [ ! -r "$INTAKE_GITHUB_TOKEN_FILE" ]; then
        echo 'BLOCKED: live Intake requires an absolute readable regular non-symlink token file; see GITHUB-TOKEN.md.' >&2
        exit 2
      fi
    fi
    # Shared contract with prepare-dependencies.sh: unset defaults to the
    # gitignored .build; an explicit value must be absolute and already exist,
    # and an invalid one creates nothing.
    babycdf_build_root "$HERE/.." || exit 2
    python3 "$HERE/check-ledger-ports.py" || exit 2
    BUILD="$BABYCDF_BUILD_ROOT"
    REPO=$(CDPATH= cd -- "$HERE/../../../.." && pwd -P)
    RAW_DIR="$BUILD/demo-logs/up-$(date +%Y%m%d-%H%M%S)-$$"
    printf '[up] Full stage logs: %s\n' "$RAW_DIR"
    up_stage cips 'Exporting pinned CIPS' sh "$HERE/compose/prepare-cips.sh"
    if [ -n "$(compose ps -q canton)" ]; then
      echo 'Already running: down first before a second up (dedicated user creation is not idempotent).' >&2
      exit 2
    fi
    for writer in intake resolver executor; do
      if docker volume inspect "babycdf-live_${writer}-journal" >/dev/null 2>&1; then
        echo "Existing $writer journal volume: run dedicated demo down first; never delete individual markers." >&2
        exit 2
      fi
    done
    # Defence in depth: the same refusal for a stale per-chunk batch journal,
    # for example one left by a bare `docker compose down` run by hand, which
    # does not load the batch overlay and so does not remove these volumes.
    #
    # This matters more than it looks. An opener-queue journal carries no ledger
    # identity, and a `proven_open` row survives an empty live proof, so the
    # batches this `up` runs would report rounds as ALREADY_OPEN against a
    # ledger that never opened them, and open nothing. Refusing here keeps that
    # out of a fresh network instead of discovering it in the batch summary.
    stale_batch_journals=$(docker volume ls --format '{{.Name}}' 2>/dev/null \
      | grep -E '^babycdf-live_(intake-batch-.*-journal|vote-importer-.*-journal|historical-attestor-.*-journal|cohort-capture-journal|cohort-status-journal|cohorts)$' || :)
    if [ -n "$stale_batch_journals" ]; then
      echo 'Existing batch journal volume(s) from a previous network:' >&2
      printf '%s\n' "$stale_batch_journals" | while read -r stale_batch; do
        [ -n "$stale_batch" ] || continue
        printf '  %s\n' "$stale_batch" >&2
      done
      echo 'These belong to a ledger that no longer exists, and a batch would' >&2
      echo 'report their rounds as already open against the new one. Run the' >&2
      echo 'dedicated demo down first; never delete individual markers.' >&2
      exit 2
    fi
    rm -f -- "$HERE/compose/state/readback" "$STATE/readback-intake" "$STATE/intake-demo-package" "$STATE/impl-package.json" "$HERE/compose/state/bootstrap.json" "$STATE/step-2.json" "$STATE/step-3.json" "$STATE/step-4.json" "$STATE/step-4-selection.json" "$STATE/step-5.json" "$STATE/step-6.json" "$STATE/step-2.attempted" "$STATE/step-3.attempted" "$STATE/step-4.attempted" "$STATE/step-5.attempted" "$STATE/step-6.attempted" "$STATE/demo-dar.json" "$STATE/demo-inspect.json" "$STATE/run-id.json" "$STATE/bootstrap-input.json" "$STATE/delegation-input.json" "$STATE/delegation.json" "$STATE/delegated-identities.json" "$STATE/delegated-governor" "$STATE/opt-step-1.json" "$STATE/opt-step-1.attempted" "$STATE/opt-step-2.json" "$STATE/opt-step-2.attempted" "$STATE/opt-step-3.json" "$STATE/opt-step-3.attempted" "$STATE/opt-step-4.json" "$STATE/opt-step-4.attempted" "$STATE/opt-step-5.json" "$STATE/opt-step-5.attempted" "$STATE/historical-decider-input.json" "$STATE/historical-decider.json"
    # Interrupted steps can leave their atomic temp file behind; these are exact
    # fixed-prefix demo paths, never a recursive delete.
    rm -f -- "$STATE"/step-2-next-* "$STATE"/step-3-next-* "$STATE"/step-4-next-* "$STATE"/step-5-next-* "$STATE"/step-6-next-* "$STATE"/bootstrap-next-* "$STATE"/delegation-next-* "$STATE"/proposal-next-* "$STATE"/opt-step-1-next-* "$STATE"/opt-step-2-next-* "$STATE"/opt-step-3-next-* "$STATE"/opt-step-4-next-* "$STATE"/opt-step-5-next-* "$STATE"/step-3-selector-* "$STATE"/step-4-selector-* "$STATE"/manual-selection-input-* "$STATE"/manual-selection-output-* "$STATE"/step-3.lock/pid "$STATE"/step-3.lock/uncertain "$STATE"/step-4.lock/pid "$STATE"/step-4.lock/uncertain "$STATE"/step-5.lock/pid "$STATE"/step-5.lock/uncertain "$STATE"/step-2.attempted.attempt "$STATE"/step-3.attempted.attempt "$STATE"/step-4.attempted.attempt "$STATE"/step-5.attempted.attempt "$STATE"/step-6.attempted.attempt
    up_stage intake-packaging-tests 'Checking Intake packaging offline' python3 -B "$HERE/test-intake-packaging.py"
    up_stage delegation-config-tests 'Checking delegation publication offline' python3 -B "$HERE/test-delegation-publication.py"
    up_stage readback-tests 'Checking readback' python3 -B "$HERE/test_readback.py"
    up_stage entrypoint-tests 'Checking entrypoint and locales' sh "$HERE/compose/agents/test-entrypoint.sh"
    mkdir -p "$STATE"
    FUND_REPO=${BABYCDF_FUND_REPO:-"$REPO/../canton-dev-fund"}
    if ! git -C "$FUND_REPO" cat-file -e f591787a772848e4537aba5d8ba02be1764647da; then
      echo 'Pinned proposal blob missing; set BABYCDF_FUND_REPO before starting Canton.' >&2
      exit 2
    fi
    BLOB_NEXT=$(mktemp "$STATE/proposal-next-XXXXXXXX")
    git -C "$FUND_REPO" cat-file blob f591787a772848e4537aba5d8ba02be1764647da > "$BLOB_NEXT"
    chmod 644 "$BLOB_NEXT"
    mv "$BLOB_NEXT" "$STATE/proposal-blob.txt"
    up_stage dependencies 'Checking checksums and building credentials DAR' sh "$HERE/../prepare-dependencies.sh"
    # dpm resolves the nearest ancestor multi-package.yaml. When the build root
    # is inside Concordia that is the repository root, which does not list these
    # packages. Each build gets its own isolated, script-owned manifest
    # directory, so a caller-owned $BUILD/multi-package.yaml is never touched and
    # a concurrent dependency preparation cannot alter this one. The root
    # manifest and `dpm build --all` are unaffected.
    IMPL_DIR=$(CDPATH= cd -- "$HERE/../impl" && pwd -P)
    DEMO_DIR=$(CDPATH= cd -- "$HERE" && pwd -P)
    STEP_MANIFEST=$(babycdf_manifest_dir "$BUILD" "$IMPL_DIR" "$DEMO_DIR")
    # Run from the isolated manifest directory. dpm resolves an ancestor
    # multi-package.yaml from the CWD too, so building from $BUILD would pick up
    # a caller-owned manifest sitting there.
    (cd "$STEP_MANIFEST" && up_stage impl-build 'Building BabyCDF implementation DAR' env DAML_PACKAGE="$IMPL_DIR" \
      dpm build --enable-multi-package=yes --multi-package-path "$STEP_MANIFEST")
    (cd "$STEP_MANIFEST" && up_stage demo-build 'Building BabyCDF demo DAR' env DAML_PACKAGE="$DEMO_DIR" \
      dpm build --enable-multi-package=yes --multi-package-path "$STEP_MANIFEST")
    up_stage canton 'Starting Canton (wait for healthy)' compose up -d --build --wait --wait-timeout "${BABYCDF_STARTUP_TIMEOUT:-600}" canton
    mkdir -p "$STATE"
    NEXT=$(mktemp "$STATE/bootstrap-next-XXXXXXXX.json")
    python3 - "$HERE/../rules" "$STATE/bootstrap-input.json" "$credential_validity_seconds" <<'PY'
import hashlib, json, sys
from pathlib import Path
root=Path(sys.argv[1])
def ref(version):
    path=root/f'rule-v{version}.json'
    return dict(location=f'rules/rule-v{version}.json',commit=None,sha256=hashlib.sha256(path.read_bytes()).hexdigest())
Path(sys.argv[2]).write_text(json.dumps(dict(input=dict(userName='babycdf-agent',windowSeconds=60,initialRuleRef=ref(1),proposedRuleRef=ref(2)),credentialValiditySeconds=int(sys.argv[3])))+'\n')
PY
    printf '[INIT] network healthy; uploading DAR, allocating synthetic parties and verifying dedicated user rights\n'
    DEMO_SETUP_FILTER=1 render_step step-1 \
      dpm script --dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" \
      --script-name Cap.Examples.BabyCdf.Live:bootstrapConfigured --input-file "$STATE/bootstrap-input.json" \
      --ledger-host 127.0.0.1 --ledger-port "$LEDGER_PORT" --wall-clock-time \
      --upload-dar true --output-file "$NEXT"
    mv "$NEXT" "$STATE/bootstrap.json"
    python3 - "$STATE" "$credential_validity_seconds" <<'PY'
import json, sys
from pathlib import Path
state = Path(sys.argv[1])
bootstrap = json.loads((state / 'bootstrap.json').read_text())
(state / 'delegation-input.json').write_text(json.dumps(dict(demoRunId=bootstrap['userName'], credentialValiditySeconds=int(sys.argv[2]))) + '\n')
PY
    up_stage delegation-setup 'Collecting synthetic stakeholder delegation consent' \
      dpm script --dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" \
      --script-name Cap.Examples.BabyCdf.DelegationSetup:provisionDelegation \
      --input-file "$STATE/delegation-input.json" --ledger-host 127.0.0.1 \
      --ledger-port "$LEDGER_PORT" --wall-clock-time --output-file "$STATE/delegation.json"
    up_stage delegation-publication 'Publishing checked delegation identities and governor pin' \
      python3 "$HERE/publish-delegation.py" "$STATE"
    # Opt-in only: ordinary startup provisions no historical decider authority.
    if [ "${UP_HISTORICAL_DECIDER:-0}" = 1 ]; then
      python3 - "$STATE" "$credential_validity_seconds" <<'PY'
import json, sys
from pathlib import Path
state = Path(sys.argv[1])
bootstrap = json.loads((state / 'bootstrap.json').read_text())
# The approved strict historical bound, the same boundary the Java side pins as
# HistoricalDecisionReplay.APPROVED_CUTOFF. Supplied explicitly rather than
# defaulted inside the script, and never widened here.
(state / 'historical-decider-input.json').write_text(json.dumps(dict(
    demoRunId=bootstrap['userName'],
    credentialValiditySeconds=int(sys.argv[2]),
    historicalBound='2026-04-28T00:00:00Z')) + '\n')
PY
      up_stage historical-decider-setup 'Provisioning the synthetic historical decider (attestation authority only)' \
        dpm script --dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" \
        --script-name Cap.Examples.BabyCdf.HistoricalDeciderSetup:provisionHistoricalDecider \
        --input-file "$STATE/historical-decider-input.json" --ledger-host 127.0.0.1 \
        --ledger-port "$LEDGER_PORT" --wall-clock-time \
        --output-file "$STATE/historical-decider.json"
      # Checked before anything is exported: the script's own result must show
      # the electorate untouched, the decider disjoint and rightless, and the
      # delegate equal to the opener the service guard actually acts as.
      python3 - "$STATE" <<'PY'
import json, re, sys
from pathlib import Path
state = Path(sys.argv[1])
provisioned = json.loads((state / 'historical-decider.json').read_text())
bootstrap = json.loads((state / 'bootstrap.json').read_text())
opener = bootstrap['opener']
def need(condition, message):
    if not condition:
        raise SystemExit('Invalid historical-decider.json: ' + message)
need(provisioned.get('opener') == opener, 'opener must match bootstrap.json')
need(provisioned.get('electorateSize') == 7, 'the electorate must still have seven members')
need(provisioned.get('permanentSize') == 5, 'five permanent members required')
need(provisioned.get('alternateSize') == 2, 'two alternates required')
need(provisioned.get('deciderInElectorate') is False, 'the decider must be outside the electorate')
need(provisioned.get('deciderVotingRights') == 0, 'the decider must hold no voting right')
need(provisioned.get('electorateVotingRights') == 7, 'the seven existing voting rights must be unchanged')
need(provisioned.get('deciderGithubId') == 51727488, 'the approved decider GitHub id is required')
need(provisioned.get('historicalBound') is not None, 'a historical bound is required')
party = provisioned.get('deciderParty')
credential = provisioned.get('credentialCid')
authorization = provisioned.get('authorizationCid')
delegate = provisioned.get('authorizedDelegate')
for name, value in (('deciderParty', party), ('credentialCid', credential),
                    ('authorizationCid', authorization), ('authorizedDelegate', delegate)):
    need(isinstance(value, str) and value and not any(c.isspace() for c in value),
         name + ' must be a nonblank identifier')
need(party != opener, 'the decider must not be the opener')
# The service transport accepts actAs=[opener] with an EMPTY readAs and nothing
# else, so the opener is the only delegate it can submit as.
need(delegate == opener, 'the authorized delegate must be the opener')
PY
      # Validated provisioning enables opening and attestation in separate workers.
      # An absent filter selects eligible catalogue evidence automatically; an
      # explicitly blank filter selects none. This flag never populates the filter.
      BABYCDF_HISTORICAL_REPLAY_ENABLED=true
      BABYCDF_HISTORICAL_AUTHORIZATION_CID=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["authorizationCid"])' "$STATE/historical-decider.json")
      BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["authorizedDelegate"])' "$STATE/historical-decider.json")
      export BABYCDF_HISTORICAL_REPLAY_ENABLED BABYCDF_HISTORICAL_AUTHORIZATION_CID BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE
      BABYCDF_HISTORICAL_OPENING_ENABLED=true
      BABYCDF_HISTORICAL_DECIDER_PARTY=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["deciderParty"])' "$STATE/historical-decider.json")
      BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["credentialCid"])' "$STATE/historical-decider.json")
      export BABYCDF_HISTORICAL_OPENING_ENABLED BABYCDF_HISTORICAL_DECIDER_PARTY \
        BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID
      printf '[INIT] historical decider PROVISIONED; eligible catalogue candidates use historical opening.\n'
      printf '[INIT] BABYCDF_HISTORICAL_PROPOSALS is an optional filter; explicit empty selects none.\n'
      printf '[INIT] Historical attestor enabled with provisioned authorization; ordinary eligibility rules remain.\n'
    fi
    up_inspect_demo() {
      dpm inspect-dar "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" --json > "$STATE/demo-inspect.json"
    }
    up_stage demo-inspection 'Checking demo package' up_inspect_demo
    python3 - "$STATE" "$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar" <<'PY'
import sys,json,hashlib
from pathlib import Path
s,d=map(Path,sys.argv[1:]); info=json.loads((s/'demo-inspect.json').read_text())
(s/'demo-dar.json').write_text(json.dumps(dict(main_package_id=info['main_package_id'],sha256=hashlib.sha256(d.read_bytes()).hexdigest())))
PY
    python3 - "$STATE" <<'PY'
import json,sys
from pathlib import Path
s=Path(sys.argv[1])
configured=json.loads((s/'bootstrap-input.json').read_text())
if not isinstance(configured,dict) or not isinstance(configured.get('input'),dict):
    raise SystemExit('Invalid bootstrap-input.json: input must be an object')
user_name=configured['input'].get('userName')
if not isinstance(user_name,str) or not user_name or any(c.isspace() for c in user_name):
    raise SystemExit('Invalid bootstrap-input.json: input.userName must be a nonblank canonical user ID')
bootstrap=json.loads((s/'bootstrap.json').read_text())
if not isinstance(bootstrap,dict) or bootstrap.get('userName') != user_name:
    raise SystemExit('Invalid bootstrap.json: userName must match bootstrap-input.json input.userName')
intake_user=bootstrap.get('intakeUserName')
if intake_user != user_name + '-intake':
    raise SystemExit('Invalid bootstrap.json: intakeUserName must match input.userName plus -intake')
opener=bootstrap.get('opener')
if not isinstance(opener,str) or not opener or any(c.isspace() for c in opener):
    raise SystemExit('Invalid bootstrap.json: opener must be a nonblank party ID')
for role in ('resolver', 'executor'):
    if bootstrap.get(role + 'UserName') != user_name + '-' + role:
        raise SystemExit(f'Invalid bootstrap.json: dedicated {role} user required')
for field,tag in (('verifiedRights','CanReadAs'),('intakeVerifiedRights','CanActAs'),('resolverVerifiedRights','CanActAs'),('executorVerifiedRights','CanActAs')):
    if bootstrap.get(field) != [{'tag':tag,'value':opener}]:
        raise SystemExit(f'Invalid bootstrap.json: {field} must contain exactly {tag} opener')
(s/'run-id.json').write_text(json.dumps(user_name))
PY
    up_inspect_impl() {
      dpm inspect-dar "$HERE/../impl/.daml/dist/cap-example-babycdf-0.1.0.dar" --json > "$STATE/impl-package.json"
    }
    up_stage impl-inspection 'Checking implementation package' up_inspect_impl
    up_stage readback-publication 'Publishing verified reader and Intake metadata' python3 "$HERE/publish-readback.py" "$STATE" "$LEDGER_PORT" "$STATE/impl-package.json" "$STATE/demo-inspect.json"
    up_inspect_executable() {
      dpm inspect-dar "$HERE/../../../../cap-governance/interfaces/executable/.daml/dist/cap-governance-executable-v1-0.1.0.dar" --json > "$STATE/executable-inspect.json"
    }
    up_stage executable-inspection 'Publishing Executable interface package' up_inspect_executable
    python3 - "$STATE" <<'PY'
import json,re,sys
from pathlib import Path
state=Path(sys.argv[1])
package=json.loads((state/'executable-inspect.json').read_text()).get('main_package_id')
if not isinstance(package,str) or not re.fullmatch('[0-9a-f]{64}',package):
    raise SystemExit('Invalid deployed Executable package')
(state/'executable-package').write_text(package+'\n')
PY
    worker_lifetime_run start_agents
    # Batches run after the bring-up is ready, so a cold catalogue sweep cannot
    # consume the service-readiness bound, and no batch exit code crashes `up`.
    start_batches
    ;;
  cataloguer)
    case "${2:-}" in
      full) worker_lifetime_run compose up --no-deps --build --abort-on-container-exit --exit-code-from intake-full intake-full ;;
      incremental) worker_lifetime_run compose up -d --no-deps --build intake ;;
      *) echo 'Usage: ./run-demo.sh cataloguer <full|incremental>' >&2; exit 2 ;;
    esac ;;
  cohort|worker)
    _operator_command=$1; shift
    [ "$#" -eq 3 ] || { echo 'Expected ROLE KIND INDEX only' >&2; exit 2; }
    _operator_role=${1:-}; _operator_kind=${2:-}; _operator_index=${3:-}
    case "$_operator_command:$_operator_role" in
      cohort:capture|cohort:status) _operator_service=cohort-$_operator_role ;;
      worker:round-opener|worker:vote-importer|worker:historical-attestor) _operator_service=$_operator_role ;;
      *) echo 'Usage: cohort <capture|status> KIND INDEX | worker <round-opener|vote-importer|historical-attestor> KIND INDEX' >&2; exit 2 ;;
    esac
    case "$_operator_kind" in proposals|milestones) ;; *) echo 'Explicit proposals or milestones kind required' >&2; exit 2 ;; esac
    batch_valid_index "$_operator_index" || exit 2
    export INTAKE_BATCH_KIND=$_operator_kind OPERATOR_BATCH_INDEX=$_operator_index
    export INTAKE_BATCH_INDEX=$(( _operator_index - 1 )) INTAKE_BATCH_SIZE=1
    export COHORT_NAME=$_operator_kind-$_operator_index-size-1-item-0
    batch_compose run --rm --no-deps -T "$_operator_service" < /dev/null ;;
  batch) shift; run_batch "${1:-}" "${2:-}" "${3:-}" "${4:-}" ;;
  logs) compose logs -f --timestamps ;;
  down)
    worker_lifetime_acquire || exit $?
    trap 'worker_lifetime_release' EXIT
    trap 'exit 2' HUP INT TERM
    # Batch journals are cleared together with the other writer journals.
    #
    # They are NOT retained. `down` destroys the ledger, and an opener-queue
    # journal carries no ledger identity: its Binding record holds source and
    # evidence fields only. A row persisted as `proven_open` therefore survives
    # into the next, different ledger, and the Java side does not re-prove it.
    # `SourceOpenerQueue.tickScoped` asks the ledger for a proof, but an EMPTY
    # proof leaves a `proven_open` row untouched, and `IntakeBatchDriver`
    # decides ALREADY_OPEN from the pre-run persisted state. So a retained
    # journal would make the next `up` report rounds as already open that the
    # new ledger has never seen, and the chunk would open nothing. (A
    # `completed` row is stricter and does throw on an empty proof; that
    # asymmetry is exactly why `proven_open` is the unsafe case.)
    #
    # Idempotent re-run is preserved where it is actually sound: WITHIN one live
    # network. Re-running a chunk while the stack is up reuses its journal.
    case "${2:-}" in
      '') ;;
      *) printf 'Unknown down option %s; down takes no options.\n' "$2" >&2
         echo 'Batch journals are cleared with the other writer journals; there is' >&2
         echo 'no opt-out, because a journal kept across down belongs to the' >&2
         echo 'destroyed ledger and cannot be reused against the next one.' >&2
         exit 2 ;;
    esac
    # A RUNNING batch is live work: never killed, and it blocks `down`.
    #
    # A batch holds its journal's exclusive opener lock and may have a
    # submission in flight, so terminating it could strand an uncertain cast.
    # Only an EXITED leftover from an interrupted `run --rm` is removed, and
    # only with `docker rm` (no -f), which cannot stop a running container.
    #
    # This refusal runs BEFORE the writer stop below, so a refused `down`
    # changes nothing at all: the agents keep running. Stopping the writers
    # first and only then refusing left the stack half torn down, which is
    # neither a completed shutdown nor the state the operator started in, and
    # the operator had to bring the agents back by hand to reach the running
    # batch. Reading `docker ps` needs no writer stopped, so nothing is lost
    # by checking first.
    batch_running=''
    for worker_service in intake-batch cohort-capture cohort-status round-opener vote-importer historical-attestor; do
      worker_running=$(docker ps \
        --filter 'label=com.docker.compose.project=babycdf-live' \
        --filter "label=com.docker.compose.service=$worker_service" \
        --format '{{.ID}} {{.Names}}' 2>/dev/null) || exit 2
      if [ -n "$worker_running" ]; then
        batch_running="$batch_running
$worker_running"
      fi
    done
    if [ -n "$batch_running" ]; then
      echo 'Refused down: a batch container is still running; all journals retained.' >&2
      printf '%s\n' "$batch_running" | while read -r running_batch; do
        [ -n "$running_batch" ] || continue
        printf '  %s\n' "$running_batch" >&2
      done
      echo 'A batch holds its journal lock and may have a submission in flight.' >&2
      echo 'Nothing was stopped; the agents are still running.' >&2
      echo 'Wait for it to finish, then run down again.' >&2
      exit 2
    fi
    # Stop every writer before inspecting any journal or deleting project volumes.
    if ! compose stop intake-full intake resolver executor < /dev/null; then
      echo 'Refused down: writer stop failed; all journals retained.' >&2
      exit 2
    fi
    for writer in intake-full intake resolver executor; do
      writer_state=$(compose ps --all --format json "$writer") || exit 2
      if ! printf '%s\n' "$writer_state" | python3 -c 'import json,sys; raw=sys.stdin.read().strip(); rows=[] if not raw else json.loads(raw) if raw.startswith("[") else [json.loads(line) for line in raw.splitlines()]; sys.exit(0 if all(row.get("State") in ("exited","dead") for row in rows) else 2)'; then
        echo "Refused down: $writer termination unconfirmed; all journals retained." >&2
        exit 2
      fi
    done
    journal_volumes=$(docker volume ls --format '{{.Name}}') || exit 2
    for writer in resolver executor; do
      BABYCDF_JOURNAL_VOLUME="babycdf-live_${writer}-journal"
      if ! printf '%s\n' "$journal_volumes" | grep -Fxq "$BABYCDF_JOURNAL_VOLUME"; then continue; fi
      docker volume inspect "$BABYCDF_JOURNAL_VOLUME" >/dev/null 2>&1 || exit 2
      BABYCDF_JOURNAL_IMAGE=$(compose images -q "$writer") || exit 2
      case "$BABYCDF_JOURNAL_IMAGE" in ''|*[!0-9a-f:]*) exit 2 ;; esac
      export BABYCDF_JOURNAL_IMAGE BABYCDF_JOURNAL_VOLUME
      journal_check=$(cat "$HERE/compose/check-journal.sh") || exit 2
      if ! docker compose -p babycdf-live -f "$HERE/compose/journal-reader.yaml" run --rm --no-deps --pull never -T journal-reader -c "$journal_check" < /dev/null; then
        echo "Refused down: unresolved or unreadable $writer journal; all volumes retained." >&2
        exit 2
      fi
    done
    unset BABYCDF_JOURNAL_VOLUME
    # Dedicated Compose project volume only; never discard uncertain delegated casts.
    if printf '%s\n' "$journal_volumes" | grep -Fxq babycdf-live_intake-journal; then
      docker volume inspect babycdf-live_intake-journal >/dev/null 2>&1 || exit 2
      journal_check=$(cat "$HERE/compose/check-journal.sh") || exit 2
      if ! compose stop intake < /dev/null; then
        echo 'Refused down: Intake stop failed; journal volume retained.' >&2
        exit 2
      fi
      writer_state=$(compose ps --all --format json intake) || exit 2
      if ! printf '%s\n' "$writer_state" | python3 -c 'import json,sys; raw=sys.stdin.read().strip(); rows=[] if not raw else json.loads(raw) if raw.startswith("[") else [json.loads(line) for line in raw.splitlines()]; sys.exit(0 if all(row.get("State") in ("exited","dead") for row in rows) else 2)'; then
        echo 'Refused down: Intake termination is unconfirmed; journal volume retained.' >&2
        exit 2
      fi
      journal_readable=0
      BABYCDF_JOURNAL_IMAGE=$(compose images -q intake) || exit 2
      case "$BABYCDF_JOURNAL_IMAGE" in ''|*[!0-9a-f:]*) echo 'Refused down: existing Intake image unavailable.' >&2; exit 2 ;; esac
      export BABYCDF_JOURNAL_IMAGE
      docker compose -p babycdf-live -f "$HERE/compose/journal-reader.yaml" run --rm --no-deps --pull never -T journal-reader -c "$journal_check" < /dev/null || journal_readable=$?
      if [ "$journal_readable" -ne 0 ]; then
        echo 'Refused down: delegated vote journal is unavailable or has unresolved intents; reconcile before shutdown.' >&2
        exit 2
      fi
    fi
    # Exited leftovers from an interrupted `run --rm`. The running-batch
    # refusal above already guaranteed no batch container is live, so every
    # container matched here has stopped on its own; `docker rm` (never -f)
    # cannot stop a running one either way.
    batch_leftovers=$(docker ps -a \
      --filter 'label=com.docker.compose.project=babycdf-live' \
      --filter 'label=com.docker.compose.service=intake-batch' \
      --filter 'status=exited' --filter 'status=created' --filter 'status=dead' \
      --format '{{.ID}}' 2>/dev/null || :)
    if [ -n "$batch_leftovers" ]; then
      echo 'Removing exited leftover batch containers from an interrupted run --rm.' >&2
      printf '%s\n' "$batch_leftovers" | while read -r leftover; do
        [ -n "$leftover" ] || continue
        docker rm "$leftover" >/dev/null 2>&1 || :
      done
    fi
    # Per-chunk batch journals, behind the SAME unresolved-intent gate as the
    # other writer journals. A batch registers delegated votes, so its journal
    # can hold `babycdf-vote-v1-*.intent` files whose receipt is missing; that
    # is exactly what check-journal.sh refuses on, and an uncertain cast in a
    # batch journal must block `down` just as it does for Intake.
    #
    # BABYCDF_JOURNAL_VOLUME is set for every iteration deliberately:
    # journal-reader.yaml defaults it to babycdf-live_intake-journal when it is
    # unset, so an unset variable here would silently re-check Intake's journal
    # instead of the batch one.
    batch_journals=$(printf '%s\n' "$journal_volumes" \
      | grep -E '^babycdf-live_(intake-batch-.*-journal|vote-importer-.*-journal|historical-attestor-.*-journal|cohort-capture-journal|cohort-status-journal|cohorts)$' || :)
    if [ -n "$batch_journals" ]; then
      BABYCDF_JOURNAL_IMAGE=$(compose images -q intake) || exit 2
      case "$BABYCDF_JOURNAL_IMAGE" in
        '' | *[!0-9a-f:]*) echo 'Refused down: existing Intake image unavailable for the batch journal check.' >&2; exit 2 ;;
      esac
      export BABYCDF_JOURNAL_IMAGE
      journal_check=$(cat "$HERE/compose/check-journal.sh") || exit 2
      for batch_journal in $batch_journals; do
        case "$batch_journal" in
          babycdf-live_intake-journal | babycdf-live_resolver-journal | babycdf-live_executor-journal)
            continue ;;
        esac
        docker volume inspect "$batch_journal" >/dev/null 2>&1 || exit 2
        BABYCDF_JOURNAL_VOLUME=$batch_journal
        export BABYCDF_JOURNAL_VOLUME
        if ! docker compose -p babycdf-live -f "$HERE/compose/journal-reader.yaml" run --rm --no-deps --pull never -T journal-reader -c "$journal_check" < /dev/null; then
          printf 'Refused down: unresolved or unreadable batch journal %s; all volumes retained.\n' \
            "$batch_journal" >&2
          exit 2
        fi
      done
      unset BABYCDF_JOURNAL_VOLUME
    fi
    # `-f "$COMPOSE"` is always passed, so the loaded model declares only the
    # intake, resolver and executor journals. The batch overlay is NOT loaded
    # here, so the per-chunk volumes are removed explicitly below rather than
    # by `--volumes`.
    compose down --volumes
    if [ -z "$batch_journals" ]; then
      echo 'No batch journal volumes to remove.'
    else
      # Scope is exactly the per-chunk batch journals, which are now known to
      # hold no unresolved intent. The INCREMENTAL, resolver and executor
      # journals are excluded by exact name as well as by the pattern, so a
      # future volume name can never be swept in by accident; `down --volumes`
      # above already owns those three.
      for batch_journal in $batch_journals; do
        case "$batch_journal" in
          babycdf-live_intake-journal | babycdf-live_resolver-journal | babycdf-live_executor-journal)
            continue ;;
        esac
        if docker volume rm "$batch_journal" >/dev/null 2>&1; then
          printf 'Removed batch journal %s (its ledger is gone; it could not be reused).\n' "$batch_journal"
        else
          printf 'Could not remove batch journal %s; it is retained.\n' "$batch_journal" >&2
        fi
      done
    fi
    rm -f -- "$HERE/compose/state/readback" "$STATE/readback-intake" "$STATE/intake-demo-package" "$STATE/impl-package.json" "$HERE/compose/state/bootstrap.json" "$STATE/step-2.json" "$STATE/step-3.json" "$STATE/step-4.json" "$STATE/step-4-selection.json" "$STATE/step-5.json" "$STATE/step-6.json" "$STATE/step-2.attempted" "$STATE/step-3.attempted" "$STATE/step-4.attempted" "$STATE/step-5.attempted" "$STATE/step-6.attempted" "$STATE/demo-dar.json" "$STATE/demo-inspect.json" "$STATE/run-id.json" "$STATE/bootstrap-input.json" "$STATE/delegation-input.json" "$STATE/delegation.json" "$STATE/delegated-identities.json" "$STATE/delegated-governor" "$STATE/opt-step-1.json" "$STATE/opt-step-1.attempted" "$STATE/opt-step-2.json" "$STATE/opt-step-2.attempted" "$STATE/opt-step-3.json" "$STATE/opt-step-3.attempted" "$STATE/opt-step-4.json" "$STATE/opt-step-4.attempted" "$STATE/opt-step-5.json" "$STATE/opt-step-5.attempted" "$STATE/historical-decider-input.json" "$STATE/historical-decider.json"
    # Interrupted steps can leave their atomic temp file behind; these are exact
    # fixed-prefix demo paths, never a recursive delete.
    rm -f -- "$STATE"/step-2-next-* "$STATE"/step-3-next-* "$STATE"/step-4-next-* "$STATE"/step-5-next-* "$STATE"/step-6-next-* "$STATE"/bootstrap-next-* "$STATE"/delegation-next-* "$STATE"/proposal-next-* "$STATE"/opt-step-1-next-* "$STATE"/opt-step-2-next-* "$STATE"/opt-step-3-next-* "$STATE"/opt-step-4-next-* "$STATE"/opt-step-5-next-* "$STATE"/step-3-selector-* "$STATE"/step-4-selector-* "$STATE"/manual-selection-input-* "$STATE"/manual-selection-output-* "$STATE"/step-3.lock/pid "$STATE"/step-3.lock/uncertain "$STATE"/step-4.lock/pid "$STATE"/step-4.lock/uncertain "$STATE"/step-5.lock/pid "$STATE"/step-5.lock/uncertain "$STATE"/step-2.attempted.attempt "$STATE"/step-3.attempted.attempt "$STATE"/step-4.attempted.attempt "$STATE"/step-5.attempted.attempt "$STATE"/step-6.attempted.attempt
    rm -f -- "$STATE"/manual-verdicts-*/names "$STATE"/manual-verdicts-*/babycdf-no-vote-v1-*.verdict
    for snapshot in "$STATE"/manual-verdicts-*; do [ ! -d "$snapshot" ] || rmdir "$snapshot" 2>/dev/null || :; done
    rmdir "$STATE/step-4.lock" 2>/dev/null || :
    rmdir "$STATE/step-5.lock" 2>/dev/null || :
    ;;
  step) run_manual_step "${2:-}" "${3:-}" ;;
  opt-step) run_opt_step "${2:-}" ;;
  recover-step4-marker) recover_step4_marker ;;
  all)
    # `all` deliberately stops after the Architecture rule vote. Steps 3, 4
    # and 5 act on EXISTING source rounds and hand real money-side mechanics
    # a cited approval, so they stay explicit operator commands rather than
    # something an aggregate command casts on the operator's behalf. This is
    # the automatic-vote policy, and restoring step 5 did not change it:
    # step 5 is available through `step 5`, never through `all`.
    #
    # The former unreachable `for n in 2 3 4 5` loop below this point was
    # removed: it could never run, and it advertised an aggregate journey the
    # policy forbids. Optional rounds are not part of all either.
    echo 'Integrated demo: only the explicit Architecture rule vote runs; source agendas remain unvoted.' >&2
    echo 'Steps 3, 4 and 5 remain explicit manual commands: all never casts source votes or allocates a coupon.' >&2
    echo 'Optional rounds are not part of all; run them explicitly with opt-step N.' >&2
    if [ ! -f "$STATE/bootstrap.json" ]; then
      echo 'Refused all: no bootstrap.json; run up first.' >&2; exit 2
    fi
    run_manual_step 2
    exit $?
    ;;
  help)
    printf 'Usage: sh %s {up [--full] [--historical-decider]|logs|down|step N|batch K I|all|help}\n' "$0"
    printf '  up        build, start Canton, bootstrap and start the offline agents,\n'
    printf '            then run ONE proposal batch (chunk 1) and, once an approval\n'
    printf '            exists, ONE milestone batch (chunk 1). Every other chunk is\n'
    printf '            explicit: ./run-demo.sh batch <kind> <index>\n'
    printf '            A milestone whose parent is approved AFTER that wait is opened\n'
    printf '            by INCREMENTAL itself under admit=new, at most ten per cycle;\n'
    printf '            the explicit milestone batch remains available.\n'
    printf '  up --historical-decider\n'
    printf '            also provision the synthetic historical decider and enable\n'
    printf '            historical OPENING for this run. Opt-in: without it no\n'
    printf '            decider exists and the demo opens exactly the rounds it\n'
    printf '            always did. It grants authority to ATTEST a public record\n'
    printf '            and nothing else: the party is dedicated and disjoint from\n'
    printf '            the seven-member electorate, receives no voting right and no\n'
    printf '            committee membership, and the existing seven rights are\n'
    printf '            unchanged. A historical round records a public Foundation\n'
    printf '            outcome replayed and attested by synthetic demo parties; no\n'
    printf '            member votes on it.\n'
    printf '            It does NOT enable replay. Replay requires explicit authority;\n'
    printf '            BABYCDF_HISTORICAL_PROPOSALS is an optional target filter:\n'
    printf '            absent discovers candidates; explicit empty selects none.\n'
    printf '  up --full also run the one-shot Intake FULL catalogue lifecycle first.\n'
    printf '            NOT part of the default up: a cold FULL is about 3500 requests\n'
    printf '            and can exceed the startup bound. INCREMENTAL bootstraps its\n'
    printf '            own checkpoint without it, and any completed catalogue sweep,\n'
    printf '            INCREMENTAL own or a batch one, lets INCREMENTAL establish its\n'
    printf '            admission boundary.\n'
    printf '  batch <proposals|milestones> <index> [--size N]\n'
    printf '            run ONE batch chunk in its own one-shot container and return\n'
    printf '            its exit code unchanged: 0 complete, 2 uncertain, 3 failed,\n'
    printf '            4 incomplete, 5 receipt identity mismatch. Needs the stack up.\n'
    printf '            The index is 1-based with no leading zeros (01 is refused, not\n'
    printf '            rewritten: it would name a second journal for one chunk).\n'
    printf '            --size is 1..1000, default 1; each source has an immutable cohort.\n'
    printf '            Several DIFFERENT chunks can run at once, each in its own\n'
    printf '            shell; each chunk has its own journal volume, so they never\n'
    printf '            contend and coordinate through the ledger instead:\n'
    printf '              ./run-demo.sh batch proposals 1 &\n'
    printf '              ./run-demo.sh batch proposals 7 &\n'
    printf '              ./run-demo.sh batch milestones 1 &\n'
    printf '              wait\n'
    printf '            A second run of the SAME chunk is refused before launching:\n'
    printf '            the opener lock is exclusive, so it would exit 1 outside the\n'
    printf '            0/2/3/4/5 contract.\n'
    printf '            Re-running a chunk is idempotent only WHILE THE STACK IS UP:\n'
    printf '            its journal lives for one live network and down clears it.\n'
    printf '  logs      follow Canton and agent logs (terminal 1)\n'
    printf '  step N    run one step, N in 2..5 (terminal 2)\n'
    printf '  step 3 R  run step 3 against one explicit round R, with the same\n'
    printf '            selector semantics as step 4 below.\n'
    printf '  step 4 R  run step 4 against one explicit round R: a full round id\n'
    printf '            or the bare trigger comment id. Without R, step 4 proceeds\n'
    printf '            only when exactly one round is eligible and otherwise\n'
    printf '            refuses with every candidate and its first failing check.\n'
    printf '  recover-step4-marker\n'
    printf '            clear ONLY the step-4 attempt marker, and only after proof\n'
    printf '            that step 4 refused before any ledger submission. Refuses on\n'
    printf '            any uncertainty. Not a reset and not an automatic retry.\n'
    printf '  opt-step N  run one OPTIONAL round, N in 1..5 (not part of all)\n'
    printf '  all       run the Architecture rule-vote journey only; source votes and the coupon allocation require explicit step 3/4/5 commands\n'
    printf '  down      stop everything and clear demo state, including the per-chunk\n'
    printf '            batch journals (babycdf-live_intake-batch-*-journal). Each is\n'
    printf '            checked for unresolved intents first, exactly like the Intake,\n'
    printf '            Resolver and Executor journals, so an uncertain delegated cast\n'
    printf '            in a batch journal refuses the shutdown and retains everything.\n'
    printf '            A batch journal is NOT kept across down: it carries no ledger\n'
    printf '            identity, so against the next ledger its rounds would be\n'
    printf '            reported as already open and the chunk would open nothing.\n'
    printf '            A still-running batch container refuses down and is named.\n'
    printf 'Startup: quiet stage summaries plus visible step-1 setup; VERBOSE=1 shows full stage logs.\n'
    printf 'Steps: 2 rule vote; 3 existing PR184 round; 4 existing milestone540 round; 5 coupon allocation.\n'
    printf 'Step 5 refuses a step-4 handoff from another run: its run id must equal the run id recorded by up.\n'
    printf 'Step 5 needs step 4 to have produced an executable approval: it reads step-4.json, re-binds that\n'
    printf '  exact approval on the ledger and refuses if it is absent, archived, mismatched or ambiguous.\n'
    printf '  A blocked or incomplete step-4 review carries no approval, so step 5 refuses rather than citing\n'
    printf '  an illustrative milestone. The refusal is prevalidated read-only before any marker is written.\n'
    printf '  It allocates a sandbox Development Fund coupon: NOT a mint and NOT a payment.\n'
    printf 'Optionals 2-5 need only bootstrap, run independently in any order, and never advance the main anchor.\n'
    printf '  2 credentials (group mismatch vs lookup privacy), 3 no quorum (Lapsed),\n'
    printf '  4 double vote (consumed and already cast), 5 outsider (visibility and proposer authorization).\n'
    printf 'Steps 3/4 never open rounds: cast missing votes, return PENDING, then explicitly resume after the existing deadline. Ledger evidence checks prerequisites.\n'
    printf 'Optional round 1 (after step 2): a rule change written against the superseded v1.\n'
    printf '  It is proposed, voted and APPROVED, then REFUSED at execution because the\n'
    printf '  agenda pinned registry v1 while the live registry is already v2. The vote is\n'
    printf '  not undone; only the application is refused. It does not advance the run,\n'
    printf '  so the main journey continues normally afterwards.\n'
    printf 'Steps 4 and 5 each hold their own exclusive process lock for the whole run, so a second run of that step,\n'
    printf '  or a recovery, cannot overlap it. Step 5 needs this to stay one-shot: without it two simultaneous step-5\n'
    printf '  commands could both allocate a coupon from the same approval.\n'
    printf 'Those locks are cooperative and process-scoped: they serialize runner commands, which is the supported case,\n'
    printf '  and cannot prevent an external ledger client from submitting, which is not supported.\n'
    printf 'recover-step4-marker is step 4 ONLY; it never clears a step-5 marker or lock. An uncertain step 5 stays\n'
    printf '  blocked until down.\n'
    printf 'A lock left behind by a dead run is reported as stale and never broken automatically.\n'
    printf 'Every step stays one-shot: an attempt marker is written before the script runs and is never cleared automatically.\n'
    printf 'A step-4 refusal that happened before any ledger submission is recoverable with recover-step4-marker, which proves no submission first.\n'
    printf 'After any attempt that may have submitted, the marker is permanent: reconcile read-only. Only down clears markers wholesale, and it destroys the network.\n'
    ;;
  *) echo 'Unknown command; use help.' >&2; exit 2 ;;
esac
