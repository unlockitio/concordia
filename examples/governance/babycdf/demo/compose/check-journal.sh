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
    babycdf-vote-v1-*|babycdf-resolve-v1-*|babycdf-execute-v1-*|babycdf-historical-consumer-v1-*)
      [ ! -L "$journal/$name" ] || exit 2
      ;;
  esac
  case "$name" in
    babycdf-historical-consumer-v1-*)
      case "$name" in *.intent|*.receipt) ;; *) exit 2 ;; esac
      stem=${name%.*}
      key=${stem##*-}
      [ "${#key}" -eq 64 ] || exit 2
      case "$key" in *[!0-9a-f]*) exit 2 ;; esac
      intent="$journal/$stem.intent"
      receipt="$journal/$stem.receipt"
      for evidence in "$intent" "$receipt"; do
        [ ! -L "$evidence" ] && [ -f "$evidence" ] && [ -r "$evidence" ] || exit 2
        size=$(wc -c < "$evidence") || exit 2
        [ "$size" -gt 0 ] && [ "$size" -le 1000000 ] || exit 2
      done
      [ "$(sed -n '1p' "$receipt")" = babycdf-historical-completion/v1 ] || exit 2
      [ "$(wc -l < "$receipt" | tr -d ' ')" -eq 5 ] || exit 2
      digest=$(sed -n '1p' "$intent") || exit 2
      [ "${#digest}" -eq 64 ] || exit 2
      case "$digest" in *[!0-9a-f]*) exit 2 ;; esac
      [ "$(wc -l < "$intent" | tr -d ' ')" -eq 1 ] || exit 2
      encoded=$(sed -n '2p' "$intent") || exit 2
      case "$encoded" in ''|*[!A-Za-z0-9+/=]*) exit 2 ;; esac
      actual=$(printf '%s' "$encoded" | base64 -d | od -An -v -tx1 | tr -d ' \n' | sha256sum) || exit 2
      [ "${actual%% *}" = "$digest" ] || exit 2
      [ "$(sed -n '2p' "$receipt")" = "$digest" ] || exit 2
      contract=$(sed -n '3p' "$receipt") || exit 2
      case "$contract" in ''|*[[:space:]]*) exit 2 ;; esac
      decision=$(sed -n '4p' "$receipt") || exit 2
      [ "${#decision}" -eq 64 ] || exit 2
      case "$decision" in *[!0-9a-f]*) exit 2 ;; esac
      completion=$(sed -n '1,4p' "$receipt" | sha256sum) || exit 2
      [ "${completion%% *}" = "$(sed -n '5p' "$receipt")" ] || exit 2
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
