#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
set -eu
journal=${1:-/journal}
[ -d "$journal" ] && [ ! -L "$journal" ] || exit 2
listing=$(LC_ALL=C ls -1A -- "$journal") || exit 2
[ "${#listing}" -le 2000000 ] || exit 2
count=0
while IFS= read -r name; do
  [ -n "$name" ] || continue
  count=$((count + 1))
  [ "$count" -le 10000 ] || exit 2
  case "$name" in
    *.progress|*.progress.owner)
      echo 'Refused: independent worker progress requires explicit reconciliation; state retained.' >&2
      exit 2 ;;
  esac
  case "$name" in
    babycdf-vote-v1-*|babycdf-resolve-v1-*|babycdf-execute-v1-*)
      [ ! -L "$journal/$name" ] || exit 2
      ;;
  esac
  case "$name" in
    babycdf-vote-v1-*.intent|babycdf-resolve-v1-*.intent|babycdf-execute-v1-*.intent)
      stem=${name%.intent}
      key=${stem##*-}
      [ "${#key}" -eq 64 ] || exit 2
      case "$key" in *[!0-9a-f]*) exit 2 ;; esac
      intent="$journal/$name"
      receipt="$journal/$stem.receipt"
      for evidence in "$intent" "$receipt"; do
        [ ! -L "$evidence" ] && [ -f "$evidence" ] && [ -r "$evidence" ] || exit 2
        size=$(wc -c < "$evidence") || exit 2
        [ "$size" -gt 0 ] && [ "$size" -le 1000000 ] || exit 2
      done
      ;;
  esac
done <<EOF
$listing
EOF
