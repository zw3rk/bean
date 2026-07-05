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
# OFFLINE byte-exact gate for the J2/J3 crown-jewel backup (needs NO R2). Uses the `local`
# storage backend (a directory standing in for the bucket) to prove the property that makes
# the backup worth having: a restore reconstructs the log BYTE-FOR-BYTE (sha256 match).
#
# Covered:
#   T1  growing log across several appends, small CHUNK_MAX ⇒ many segments spanning appends
#       → restore is byte-identical (cmp + sha256).
#   T2  segment tiling — the shipped segments cover [0, size) with no gaps/overlaps and the
#       last segment's end equals the log size.
#   T3  idempotent no-op — a ship with nothing appended uploads no new segment and holds
#       the offset.
#   T4  SHRINK GUARD — truncate the log to a smaller fresh file ⇒ a new lineage; restoring
#       the LATEST lineage yields the post-truncation bytes, while the OLD lineage still
#       restores to the pre-truncation bytes (both byte-exact).
#   T5  FAIL-CLOSED creds — the rclone backend with no R2 creds in the env aborts non-zero
#       with a clear message (never a silent no-op).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SHIP="$HERE/../sentry-backup-ship.sh"
RESTORE="$HERE/../sentry-backup-restore.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
fails=0

sha() { shasum -a 256 "$1" 2>/dev/null | awk '{print $1}' || sha256sum "$1" | awk '{print $1}'; }
ok()   { printf '  \033[32m✓\033[0m %s\n' "$1"; }
bad()  { printf '  \033[31m✗\033[0m %s\n' "$1"; fails=$((fails + 1)); }

# The shared local-backend environment for ship/restore in this test: a directory bucket, a
# tiny CHUNK_MAX so a single append is split across several segments, and a fixed prefix.
LOG="$TMP/events.cbor.log"
STATE="$TMP/state"
BUCKET_DIR="$TMP/bucket"
mkdir -p "$STATE"
export SENTRY_BACKUP_CLIENT=local
export SENTRY_BACKUP_LOCAL_DIR="$BUCKET_DIR"
export SENTRY_BACKUP_LOG="$LOG"
export SENTRY_BACKUP_STATE_DIR="$STATE"
export SENTRY_BACKUP_PREFIX="testhost"
export SENTRY_BACKUP_CHUNK_MAX=1024   # force multi-segment tiling from a small fixture

# append <bytes> — grow the fake log by <bytes> of deterministic-but-arbitrary binary data.
append() {
  head -c "$1" /dev/urandom >>"$LOG"
}

# --- T1 + T2: growing log, multi-segment, byte-exact restore ---------------------------
append 3000        # > CHUNK_MAX ⇒ several segments in run 1
"$SHIP" >/dev/null
append 500         # a small tail in run 2 (new segment(s), contiguous with run 1)
"$SHIP" >/dev/null
append 4096        # a larger tail in run 3 ⇒ more segments
"$SHIP" >/dev/null

restored="$TMP/restored.cbor.log"
SENTRY_BACKUP_OUT="$restored" "$RESTORE" >/dev/null
if cmp -s "$LOG" "$restored" && [ "$(sha "$LOG")" = "$(sha "$restored")" ]; then
  ok "T1 restore is byte-identical after 3 appends (sha256 $(sha "$LOG" | cut -c1-12)…)"
else
  bad "T1 restore diverged from the original log"
fi

# T2: the shipped segments tile [0, size) with no gap/overlap and end at the log size.
lineage_dir="$(find "$BUCKET_DIR/events-cbor/testhost" -mindepth 1 -maxdepth 1 -type d | head -1)"
seg_count="$(find "$lineage_dir" -name 'seg-*.cbor' | wc -l | tr -d ' ')"
expect=0; tile_ok=1
while IFS= read -r seg; do
  name="$(basename "$seg")"; name="${name#seg-}"; name="${name%.cbor}"
  s="$((10#${name%%-*}))"; e="$((10#${name#*-}))"
  [ "$s" -eq "$expect" ] || tile_ok=0
  expect="$e"
done < <(find "$lineage_dir" -name 'seg-*.cbor' | sort)
if [ "$tile_ok" -eq 1 ] && [ "$expect" -eq "$(wc -c <"$LOG" | tr -d ' ')" ]; then
  ok "T2 $seg_count segments tile [0, $expect) with no gap/overlap"
else
  bad "T2 segments do not tile the log contiguously (end=$expect, size=$(wc -c <"$LOG"))"
fi

# --- T3: idempotent no-op ship holds the offset + uploads nothing ----------------------
before="$(find "$BUCKET_DIR" -name 'seg-*.cbor' | wc -l | tr -d ' ')"
off_before="$(cat "$STATE/.backup-offset")"
"$SHIP" >/dev/null
after="$(find "$BUCKET_DIR" -name 'seg-*.cbor' | wc -l | tr -d ' ')"
off_after="$(cat "$STATE/.backup-offset")"
if [ "$before" = "$after" ] && [ "$off_before" = "$off_after" ]; then
  ok "T3 no-op ship uploaded 0 new segments, offset held at $off_after"
else
  bad "T3 no-op ship changed state (segs $before→$after, offset $off_before→$off_after)"
fi

# --- T4: shrink guard — truncate to a fresh smaller log ⇒ new lineage ------------------
old_sha="$(sha "$LOG")"
old_lineage="$(cat "$STATE/.backup-lineage")"
# Replace the log with a SMALLER, different file (simulates rotation/truncation).
head -c 800 /dev/urandom >"$LOG"
new_sha="$(sha "$LOG")"
"$SHIP" >/dev/null
new_lineage="$(cat "$STATE/.backup-lineage")"

if [ "$new_lineage" != "$old_lineage" ]; then
  ok "T4a truncation minted a new lineage ($old_lineage → $new_lineage)"
else
  bad "T4a truncation did not rotate the lineage (still $old_lineage)"
fi

# Restoring the LATEST lineage must give the post-truncation bytes.
r_new="$TMP/restored-new.log"
SENTRY_BACKUP_OUT="$r_new" "$RESTORE" >/dev/null
if [ "$(sha "$r_new")" = "$new_sha" ]; then
  ok "T4b latest-lineage restore == post-truncation log (byte-exact)"
else
  bad "T4b latest-lineage restore != post-truncation log"
fi

# Restoring the OLD lineage explicitly must still give the pre-truncation bytes.
r_old="$TMP/restored-old.log"
SENTRY_BACKUP_LINEAGE="$old_lineage" SENTRY_BACKUP_OUT="$r_old" "$RESTORE" >/dev/null
if [ "$(sha "$r_old")" = "$old_sha" ]; then
  ok "T4c old-lineage restore == pre-truncation log (old backup intact)"
else
  bad "T4c old-lineage restore != pre-truncation log"
fi

# --- T5: fail-closed when the rclone backend has no R2 creds ----------------------------
set +e
out="$(env -u SENTRY_BACKUP_CLIENT -u SENTRY_BACKUP_LOCAL_DIR \
        -u R2_ACCESS_KEY_ID -u R2_SECRET_ACCESS_KEY -u R2_ENDPOINT -u R2_ACCOUNT_ID \
        SENTRY_BACKUP_CLIENT=rclone \
        SENTRY_BACKUP_LOG="$LOG" SENTRY_BACKUP_STATE_DIR="$STATE" \
        "$SHIP" 2>&1)"
code=$?
set -e
# Either creds are rejected (fail-closed, non-zero) OR rclone itself is absent (also exit 4,
# also a clear message) — both are acceptable fail-closed outcomes for this negative test.
if [ "$code" -ne 0 ] && printf '%s' "$out" | grep -qiE 'R2_ACCESS_KEY_ID|R2_SECRET_ACCESS_KEY|rclone not found'; then
  ok "T5 rclone backend with no creds fails closed (exit $code, clear message)"
else
  bad "T5 missing-creds run did not fail closed (exit $code): $out"
fi

echo
if [ "$fails" -ne 0 ]; then
  printf '\033[31m✗ sentry-backup: %d test(s) failed\033[0m\n' "$fails"
  exit 1
fi
printf '\033[32m✓ sentry-backup: all byte-exact tests passed\033[0m\n'
