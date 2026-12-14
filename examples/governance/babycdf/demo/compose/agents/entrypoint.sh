#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
set -eu
fail() { echo "BLOCKED: $*" >&2; exit 2; }
case "${1:-}" in
  intake) fail 'bundled intake retired: use cataloguer, round-opener, vote-importer or historical-attestor with an explicit cohort' ;;
  cataloguer|cohort-capture|cohort-status|round-opener|vote-importer|historical-attestor) READBACK_FILE=${READBACK_FILE:-/state/readback-intake} ;;
  resolver|resolver-health) READBACK_FILE=${READBACK_FILE:-/state/readback-resolver} ;;
  executor|executor-health) READBACK_FILE=${READBACK_FILE:-/state/readback-executor} ;;
  *) READBACK_FILE=${READBACK_FILE:-/state/readback} ;;
esac
if [ ! -r "$READBACK_FILE" ]; then fail 'readback unavailable'; fi
# Validate under LC_ALL=C with explicit ASCII whitelists. A bracket RANGE such
# as [0-9a-f] is matched by collation order, not ASCII order, so on macOS
# /bin/sh (bash 3.2) it also accepts A-E in nearly every non-C locale and an
# uppercase package ID would pass. Byte-exact ${#var} lengths need LC_ALL=C too.
# The caller's locale is restored before any JVM is started.
if [ -n "${LC_ALL+x}" ]; then babycdf_lc_all_set=1; babycdf_lc_all_was=$LC_ALL
else babycdf_lc_all_set=0; babycdf_lc_all_was=''; fi
LC_ALL=C
export LC_ALL
# Exactly one line, five single-space-delimited fields; preserve empty columns.
if ! awk 'NR != 1 || NF != 5 || $0 !~ /^[^ \t]+ [^ \t]+ [^ \t]+ [^ \t]+ [^ \t]+$/ {bad=1} END {exit (bad || NR != 1)}' "$READBACK_FILE"; then
  fail 'readback must contain exactly five non-empty fields on one line'
fi
IFS=' ' read -r port party package governor user < "$READBACK_FILE" || fail 'unterminated readback'
case "$port" in ''|0*|*[!0123456789]*) fail 'invalid port';; esac
if [ "${#port}" -gt 5 ] || [ "$port" -lt 1 ] || [ "$port" -gt 65535 ]; then fail 'port out of range'; fi
if [ "${#package}" -ne 64 ]; then fail 'invalid package length'; fi
case "$package" in *[!0123456789abcdef]*) fail 'invalid package ID';; esac
if [ -z "$party" ] || [ -z "$governor" ] || [ -z "$user" ]; then fail 'empty identity field'; fi
# Validation complete: restore the caller's locale for the agent process.
if [ "$babycdf_lc_all_set" = 1 ]; then LC_ALL=$babycdf_lc_all_was; export LC_ALL; else unset LC_ALL; fi
unset babycdf_lc_all_set babycdf_lc_all_was
# Test-only validation mode never starts a JVM or submits anything.
if [ "${1:-}" = validate ]; then echo 'readback valid'; exit 0; fi
INTERVAL=${AGENT_INTERVAL:-10}
# Presentation-first logs are the container default: a demo audience reads the
# agent's conclusions, not its JSON. The flag only changes what is printed; it
# touches no check, no digest verification and no capability. DEMO_AGENT_VERBOSE
# (any value other than empty or 0) restores the full machine-readable output,
# and the agents' own CLIs still default to the original behaviour when invoked
# directly without --demo.
DEMO_FLAGS='--demo'
if [ -n "${DEMO_AGENT_VERBOSE:-}" ] && [ "${DEMO_AGENT_VERBOSE}" != 0 ]; then
  DEMO_FLAGS='--demo --verbose'
fi
case "${AGENT_EVIDENCE_MODE:-}" in
  ''|offline) ;;
  *) fail 'AGENT_EVIDENCE_MODE must be empty or offline' ;;
esac
# File auth selects live evidence; offline is an explicit fallback.
EVIDENCE_FLAGS='--integrated-agenda'
if [ "${AGENT_EVIDENCE_MODE:-}" = offline ]; then
  EVIDENCE_FLAGS='--offline-pr184-file /state/proposal-blob.txt'
fi
# Shared Canton namespace uses internal port 6865, not host readback port.
case "${1:-}" in
  resolver|executor|resolver-health|executor-health)
    role=${1%-health}
    case "$user" in *-"$role") ;; *) fail "dedicated $role user required" ;; esac
    JOURNAL=${SERVICE_JOURNAL:-/journal}
    [ -d "$JOURNAL" ] && [ ! -L "$JOURNAL" ] && [ -w "$JOURNAL" ] || fail 'existing writable service journal required'
    if [ "$role" = resolver ]; then
      exec java -cp '/app/classes:/app/lib/*' org.concordia.babycdf.Resolver "${1##*-}" 6865 "$party" "$package" "$governor" "$user" "$JOURNAL" "${SERVICE_POLL_ATTEMPTS:-86400}" "${SERVICE_POLL_MILLIS:-1000}"
    fi
    META=${EXECUTABLE_PACKAGE_FILE:-/state/executable-package}
    [ -r "$META" ] && [ ! -L "$META" ] || fail 'Executable package metadata unavailable'
    executable_package=$(LC_ALL=C awk 'NR != 1 || $0 !~ /^[0123456789abcdef]+$/ || length($0) != 64 {bad=1} END {if(bad || NR != 1) exit 1; print $0}' "$META") || fail 'invalid Executable package metadata'
    exec java -cp '/app/classes:/app/lib/*' org.concordia.babycdf.Executor "${1##*-}" 6865 "$party" "$package" "$governor" "$user" "$JOURNAL" "$executable_package" "${SERVICE_POLL_ATTEMPTS:-86400}" "${SERVICE_POLL_MILLIS:-1000}" ;;
  cataloguer|cohort-capture|cohort-status|round-opener|vote-importer|historical-attestor)
    role=$1
    if [ "${BABYCDF_HISTORICAL_PROPOSALS-}" = __BABYCDF_FILTER_UNSET__ ]; then
      unset BABYCDF_HISTORICAL_PROPOSALS
    fi
    META=${INTAKE_PACKAGE_FILE:-/state/intake-demo-package}
    [ -r "$META" ] && [ ! -L "$META" ] || fail 'Intake demo package metadata unavailable'
    demo_package=$(LC_ALL=C awk 'NR != 1 || $0 !~ /^[0123456789abcdef]+$/ || length($0) != 64 {bad=1} END {if(bad || NR != 1) exit 1; print $0}' "$META") || fail 'invalid Intake demo package metadata'
    case "$user" in *-intake) ;; *) fail 'Intake requires dedicated intake user';; esac
    JOURNAL=${WORKER_JOURNAL:-${INTAKE_JOURNAL:-/journal}}
    [ -d "$JOURNAL" ] && [ ! -L "$JOURNAL" ] && [ -w "$JOURNAL" ] || fail 'existing writable worker journal required'
    if [ "$role" = cataloguer ]; then
      case "${INTAKE_LIFECYCLE:-}" in full|incremental) ;; *) fail 'cataloguer requires full or incremental lifecycle' ;; esac
      exec java -Djava.util.logging.config.file=/app/classes/logging.properties -cp '/app/classes:/app/lib/*' org.concordia.babycdf.Intake --worker-role cataloguer --integrated-demo 6865 "$party" "$package" "$demo_package" "$governor" "$user" "$JOURNAL"
    fi
    case "$role" in
      vote-importer|historical-attestor)
        exec java -Djava.util.logging.config.file=/app/classes/logging.properties -cp '/app/classes:/app/lib/*' org.concordia.babycdf.Intake --worker-role "$role" --rounds 6865 "$party" "$package" "$demo_package" "$governor" "$user" "$JOURNAL" "${WORKER_MODE:-run-once}" ;;
      round-opener)
        if [ "${OPENER_SELECTION:-}" = explicit ]; then
          exec java -Djava.util.logging.config.file=/app/classes/logging.properties -cp '/app/classes:/app/lib/*' org.concordia.babycdf.Intake --worker-role round-opener --selection 6865 "$party" "$package" "$demo_package" "$governor" "$user" "$JOURNAL" "$COHORT_MANIFEST" "$INTAKE_BATCH_KIND" "$OPENER_LIMIT"
        fi ;;
    esac
    MANIFEST=${COHORT_MANIFEST:-}
    case "$role" in
      cohort-capture|cohort-status) [ -n "$MANIFEST" ] || fail 'explicit cohort manifest path required' ;;
      *) [ -n "$MANIFEST" ] && [ -r "$MANIFEST" ] && [ ! -L "$MANIFEST" ] && [ -f "$MANIFEST" ] || fail 'explicit readable cohort manifest required; capture once with the cataloguer before running consumers' ;;
    esac
    case "${INTAKE_BATCH_KIND:-}" in proposals|milestones) ;; *) fail 'explicit batch kind required' ;; esac
    case "${INTAKE_BATCH_INDEX:-}" in ''|*[!0123456789]*) fail 'explicit nonnegative cohort batch index required' ;; esac
    case "${INTAKE_BATCH_SIZE:-}" in ''|*[!0123456789]*) fail 'explicit cohort batch size required' ;; esac
    [ "${#INTAKE_BATCH_INDEX}" -le 6 ] && [ "${#INTAKE_BATCH_SIZE}" -le 2 ] && [ "$INTAKE_BATCH_SIZE" -ge 1 ] && [ "$INTAKE_BATCH_SIZE" -le 50 ] || fail 'invalid cohort batch bounds; use subchunks of at most 50'
    [ "${COHORT_FILTER_SCOPE:-}" = ALL ] || fail 'explicit ALL cohort filter scope required'
    case "$role" in
      cohort-capture|cohort-status)
        exec java -cp '/app/classes:/app/lib/*' org.concordia.babycdf.CatalogueCohortCli "${role#cohort-}" 6865 "$party" "$package" "$demo_package" "$governor" "$user" "$JOURNAL" "$MANIFEST" "$INTAKE_BATCH_KIND" "$INTAKE_BATCH_INDEX" "$INTAKE_BATCH_SIZE" "$COHORT_FILTER_SCOPE" "${COHORT_SEED_MANIFEST:-$MANIFEST.seed}" ;;
    esac
    exec java -Djava.util.logging.config.file=/app/classes/logging.properties -cp '/app/classes:/app/lib/*' org.concordia.babycdf.Intake --worker-role "$role" --cohort 6865 "$party" "$package" "$demo_package" "$governor" "$user" "$JOURNAL" "$MANIFEST" "$INTAKE_BATCH_KIND" "$INTAKE_BATCH_INDEX" "$INTAKE_BATCH_SIZE" "$COHORT_FILTER_SCOPE" ;;
  reviewer)
    # shellcheck disable=SC2086  # DEMO_FLAGS is a script-controlled literal word list
    exec java -Djava.util.logging.config.file=/app/classes/logging.properties -cp '/app/classes:/app/lib/*' org.concordia.babycdf.Reviewer --local-sandbox 6865 "$party" "$package" $EVIDENCE_FLAGS --interval "$INTERVAL" $DEMO_FLAGS ;;
  advisory) fail 'Advisory retired: use reviewer; no second poller is supported' ;;
  *) fail 'unknown agent';;
esac
