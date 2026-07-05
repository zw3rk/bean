#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# J3 — bean-sentry crown-jewel RESTORE. Reconstruct events.cbor.log byte-for-byte from the
# segments a lineage shipped to R2 by sentry-backup-ship.sh. Lists all seg-<start>-<end>.cbor
# objects of the lineage, sorts by start offset, downloads + concatenates them IN ORDER, and
# self-verifies:
#   • CONTIGUITY — each segment's start MUST equal the previous segment's end (no gap, no
#     overlap), so the concatenation reproduces the original bytes exactly;
#   • per-segment SIZE — each downloaded object must be exactly (end - start) bytes;
#   • FINAL SIZE — the reconstructed file's size must equal the last segment's end offset.
# These checks are a strong byte-exactness gate that needs no copy of the original.
#
# Config (env):
#   SENTRY_BACKUP_OUT      output path to reconstruct into           (REQUIRED)
#   SENTRY_BACKUP_LINEAGE  lineage to restore (default: latest under <root>/<prefix>)
#   SENTRY_BACKUP_PREFIX   path segment       (default: short hostname)
#   SENTRY_BACKUP_BUCKET   R2 bucket          (default bean-sentry-backup)
#   SENTRY_BACKUP_CLIENT   rclone | local     (default rclone; `local` is for the offline test)
#   R2_ACCESS_KEY_ID / R2_SECRET_ACCESS_KEY / (R2_ENDPOINT | R2_ACCOUNT_ID)  — R2 creds
#
# Usage:  SENTRY_BACKUP_OUT=/path/events.cbor.log sentry-backup-restore.sh
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/sentry-backup-lib.sh
. "$HERE/sentry-backup-lib.sh"

OUT="${SENTRY_BACKUP_OUT:?SENTRY_BACKUP_OUT (output path) must be set}"
PREFIX="${SENTRY_BACKUP_PREFIX:-$(hostname -s 2>/dev/null || echo host)}"

die() { echo "sentry-backup-restore: $*" >&2; exit 1; }

main() {
  backup_require_creds

  local base="$SENTRY_BACKUP_OBJECT_ROOT/$PREFIX"
  local lineage="${SENTRY_BACKUP_LINEAGE:-}"

  # Default to the latest lineage: the greatest sorting lin-* directory (UTC-timestamped).
  if [ -z "$lineage" ]; then
    lineage="$(r2_ls_dirs "$base" | grep -E '^lin-' | sort | tail -1 || true)"
    [ -n "$lineage" ] || die "no lineages found under $base (nothing backed up?)"
    echo "sentry-backup-restore: selected latest lineage $lineage"
  fi

  local linpath="$base/$lineage"
  local segs
  segs="$(r2_ls_files "$linpath" | grep -E '^seg-[0-9]+-[0-9]+\.cbor$' | sort || true)"
  [ -n "$segs" ] || die "no segments under $linpath"

  local tmpout tmpseg seg name start end expect=0 sz n=0
  tmpout="$(mktemp)"
  # shellcheck disable=SC2064  # expand now: clean up the partial reconstruction on any exit
  trap "rm -f '$tmpout'" EXIT
  : >"$tmpout"

  while IFS= read -r seg; do
    [ -n "$seg" ] || continue
    name="${seg#seg-}"; name="${name%.cbor}"
    start="$((10#${name%%-*}))"   # 10# forces base-10 despite the leading zeros
    end="$((10#${name#*-}))"
    [ "$start" -eq "$expect" ] || die "non-contiguous segments: expected start $expect, got $start ($seg)"
    [ "$end" -gt "$start" ] || die "empty/invalid segment range in $seg"

    tmpseg="$(mktemp)"
    r2_get "$linpath/$seg" "$tmpseg"
    sz="$(file_size "$tmpseg")"
    if [ "$sz" -ne "$((end - start))" ]; then
      rm -f "$tmpseg"
      die "segment $seg is $sz bytes, expected $((end - start))"
    fi
    cat "$tmpseg" >>"$tmpout"
    rm -f "$tmpseg"
    expect="$end"
    n=$((n + 1))
  done <<<"$segs"

  local final
  final="$(file_size "$tmpout")"
  [ "$final" -eq "$expect" ] || die "reconstructed $final bytes but segments tile to $expect"

  mkdir -p "$(dirname "$OUT")"
  mv "$tmpout" "$OUT"
  trap - EXIT
  echo "sentry-backup-restore: restored $final bytes from lineage $lineage ($n segment(s)) → $OUT"
}

main "$@"
