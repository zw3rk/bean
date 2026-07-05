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
# J2 — bean-sentry crown-jewel BACKUP ship. Offset-tracked CHUNKED incremental upload of
# Box A's append-only events.cbor.log to the R2 bucket `bean-sentry-backup`, so a Box A
# hardware loss is recoverable (events.cbor.log is the ONE non-re-derivable local file;
# sentry.events + block_contents + tx_identity all re-derive from it + the R2 bodies).
#
# Each run:
#   cur = size(events.cbor.log)
#   offset = last shipped byte (persisted in ${statedir}/.backup-offset, 0 first run)
#   if cur < offset  → SHRINK GUARD: the log rotated/truncated. Mint a FRESH lineage and
#                      restart the offset at 0, so the truncated file gets its own tiling
#                      and the old lineage's segments stay intact + independently
#                      restorable. (A monotonic lineage id keeps the two apart.)
#   if cur == offset → nothing new; exit 0.
#   if cur > offset  → upload the new range [offset, cur) as one or more objects, each at
#                      most SENTRY_BACKUP_CHUNK_MAX bytes, keyed by the START offset:
#                          <root>/<prefix>/<lineage>/seg-<start>-<end>.cbor
#                      advancing the persisted offset after EACH successful chunk (so a
#                      crash mid-run resumes from the last shipped chunk, never re-uploads
#                      a completed one, never leaves a gap).
#
# Arbitrary byte-range chunking is safe: records in events.cbor.log are length-prefixed,
# but restore concatenates the segments byte-for-byte, so chunk boundaries need not align
# to record boundaries.
#
# Credentials (rclone/R2) come from the environment — NEVER hardcoded; the run fails
# closed if they are absent (see backup_require_creds in sentry-backup-lib.sh).
#
# Config (env, all optional except the R2 creds for the rclone backend):
#   SENTRY_BACKUP_LOG        log to back up   (default /var/lib/sentry-ingest/data/events.cbor.log)
#   SENTRY_BACKUP_STATE_DIR  state dir        (default: dirname of the log)
#   SENTRY_BACKUP_PREFIX     path segment     (default: short hostname)
#   SENTRY_BACKUP_CHUNK_MAX  max bytes/object (default 268435456 = 256 MiB)
#   SENTRY_BACKUP_BUCKET     R2 bucket        (default bean-sentry-backup)
#   SENTRY_BACKUP_CLIENT     rclone | local   (default rclone; `local` is for the offline test)
#   R2_ACCESS_KEY_ID / R2_SECRET_ACCESS_KEY / (R2_ENDPOINT | R2_ACCOUNT_ID)  — R2 creds
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=scripts/sentry-backup-lib.sh
. "$HERE/sentry-backup-lib.sh"

LOG="${SENTRY_BACKUP_LOG:-/var/lib/sentry-ingest/data/events.cbor.log}"
STATE_DIR="${SENTRY_BACKUP_STATE_DIR:-$(dirname "$LOG")}"
PREFIX="${SENTRY_BACKUP_PREFIX:-$(hostname -s 2>/dev/null || echo host)}"
CHUNK_MAX="${SENTRY_BACKUP_CHUNK_MAX:-268435456}"
OFFSET_FILE="$STATE_DIR/.backup-offset"
LINEAGE_FILE="$STATE_DIR/.backup-lineage"

# new_lineage — mint a monotonic, lexicographically sortable lineage id. UTC timestamp so
# a later lineage always sorts after an earlier one; a random suffix avoids a same-second
# collision on rapid re-truncation.
new_lineage() {
  printf 'lin-%s-%04x' "$(date -u +%Y%m%dT%H%M%SZ)" "$((RANDOM))"
}

main() {
  backup_require_creds
  mkdir -p "$STATE_DIR"

  if [ ! -f "$LOG" ]; then
    echo "sentry-backup-ship: no log at $LOG yet — nothing to ship"
    return 0
  fi

  local cur offset lineage
  cur="$(file_size "$LOG")"
  offset="$(cat "$OFFSET_FILE" 2>/dev/null || echo 0)"
  lineage="$(cat "$LINEAGE_FILE" 2>/dev/null || echo "")"

  # First run ever: mint the initial lineage, start at offset 0.
  if [ -z "$lineage" ]; then
    lineage="$(new_lineage)"
    printf '%s' "$lineage" >"$LINEAGE_FILE"
    offset=0
    printf '%s' "$offset" >"$OFFSET_FILE"
    echo "sentry-backup-ship: new lineage $lineage"
  fi

  # SHRINK GUARD: log smaller than what we already shipped ⇒ rotation/truncation. Start a
  # fresh lineage from 0; the old lineage's objects remain intact + independently restorable.
  if [ "$cur" -lt "$offset" ]; then
    local old="$lineage" old_offset="$offset"
    lineage="$(new_lineage)"
    printf '%s' "$lineage" >"$LINEAGE_FILE"
    offset=0
    printf '%s' "$offset" >"$OFFSET_FILE"
    echo "sentry-backup-ship: shrink detected (cur=$cur < offset=$old_offset); rotated lineage $old → $lineage"
  fi

  if [ "$cur" -eq "$offset" ]; then
    echo "sentry-backup-ship: up to date at offset $offset (lineage $lineage)"
    return 0
  fi

  # Ship [offset, cur) in <= CHUNK_MAX pieces, advancing the persisted offset per chunk.
  local start="$offset" end len key tmp actual n=0
  while [ "$start" -lt "$cur" ]; do
    end=$((start + CHUNK_MAX))
    [ "$end" -gt "$cur" ] && end="$cur"
    len=$((end - start))
    key="$SENTRY_BACKUP_OBJECT_ROOT/$PREFIX/$lineage/seg-$(pad "$start")-$(pad "$end").cbor"

    tmp="$(mktemp)"
    # shellcheck disable=SC2064  # expand $tmp now: clean up THIS chunk's temp on any exit
    trap "rm -f '$tmp'" RETURN
    extract_range "$LOG" "$start" "$len" "$tmp"
    actual="$(file_size "$tmp")"
    if [ "$actual" -ne "$len" ]; then
      echo "sentry-backup-ship: extracted $actual bytes, expected $len for $key — aborting" >&2
      rm -f "$tmp"
      return 5
    fi

    r2_put "$tmp" "$key"
    rm -f "$tmp"
    trap - RETURN

    # Advance the durable offset ONLY after a fully successful chunk upload.
    printf '%s' "$end" >"$OFFSET_FILE"
    n=$((n + 1))
    echo "sentry-backup-ship: shipped $key ($len bytes)"
    start="$end"
  done

  echo "sentry-backup-ship: done — lineage $lineage now at $cur bytes ($n new segment(s))"
}

main "$@"
