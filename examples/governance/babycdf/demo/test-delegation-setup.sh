#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
set -eu
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
: "${BABYCDF_SETUP_TEST_SCRATCH:?Set an existing private task scratch directory}"
DAR=${BABYCDF_SETUP_TEST_DAR:-"$HERE/.daml/dist/cap-example-babycdf-demo-0.1.0.dar"}
for scenario in governor expiry partial-withdrawn digest validity two-grants two-proposals two-consents; do
  input="$BABYCDF_SETUP_TEST_SCRATCH/setup-negative-$scenario.json"
  log="$BABYCDF_SETUP_TEST_SCRATCH/setup-negative-$scenario.log"
  printf '"%s"\n' "$scenario" > "$input"
  if dpm script --ide-ledger --static-time --dar "$DAR" \
    --script-name Cap.Examples.BabyCdf.DelegationSetupNegative:refusedSetup \
    --input-file "$input" > "$log" 2>&1; then
    echo "FAIL: setup unexpectedly accepted $scenario" >&2
    exit 1
  fi
  case "$scenario" in
    governor) expected='configured governor is not active';;
    expiry) expected='expired collective grant';;
    partial-withdrawn) expected='a partially accepted collective delegation references a withdrawn or expired individual credential';;
    validity) expected='refused delegation configuration';;
    two-consents) expected='multiple reusable individual credentials for one stakeholder';;
    two-grants) expected='multiple collective grants match the configuration';;
    two-proposals) expected='more than one collective delegation proposal matches this configuration; take the demo down first';;
    digest) expected='existing collective proposal configuration mismatch';;
  esac
  grep -q "$expected" "$log" || { echo "FAIL: unrelated error for $scenario; see $log" >&2; exit 1; }
  printf 'PASS: whole setup refuses %s\n' "$scenario"
done
