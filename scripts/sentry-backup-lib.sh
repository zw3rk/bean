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
# Shared helpers for the bean-sentry crown-jewel backup (J2 ship / J3 restore) of
# ${SENTRY_BACKUP_LOG} (Box A's append-only events.cbor.log — the ONE non-re-derivable
# local file; sentry.events + block_contents + tx_identity all re-derive from it + the R2
# bodies) to the R2 bucket `bean-sentry-backup`.
#
# This file is SOURCED, never executed. It defines the storage-client abstraction
# (r2_put / r2_get / r2_ls_files / r2_ls_dirs) with two backends selected by
# SENTRY_BACKUP_CLIENT:
#
#   rclone (default) — Cloudflare R2 over its native S3 API. Credentials come from the
#                      environment (R2_ACCESS_KEY_ID / R2_SECRET_ACCESS_KEY + endpoint),
#                      NEVER hardcoded; backup_require_creds fails closed if absent.
#   local            — a local directory (SENTRY_BACKUP_LOCAL_DIR) standing in for the
#                      bucket. Used ONLY by the offline byte-exact test (no R2 needed).
#
# Portability: helpers use only POSIX-ish coreutils (stat/tail/head/cp/printf) with a
# GNU-or-BSD fallback for `stat`, so the offline test runs on macOS AND the systemd
# service runs on NixOS/Linux with identical semantics.

# ---------------------------------------------------------------------------------------
# Tunables (env-overridable). Object layout in the bucket:
#     <OBJECT_ROOT>/<PREFIX>/<lineage>/seg-<start>-<end>.cbor
# where <start>/<end> are zero-padded byte offsets (fixed width ⇒ lexicographic sort ==
# numeric sort), and <lineage> is a monotonic id minted at first run and rotated whenever
# the log shrinks (rotation/truncation). Segments within a lineage tile [0, size) with no
# gaps or overlaps, so restore = download-in-order + concatenate = byte-exact.
# ---------------------------------------------------------------------------------------
SENTRY_BACKUP_OBJECT_ROOT="${SENTRY_BACKUP_OBJECT_ROOT:-events-cbor}"
SENTRY_BACKUP_BUCKET="${SENTRY_BACKUP_BUCKET:-bean-sentry-backup}"
# Width of the zero-padded offsets in a segment key. 15 digits ⇒ up to 1 PB, far beyond
# any events.cbor.log; all segments in a lineage MUST share one width for the sort to hold.
SENTRY_BACKUP_OFFSET_WIDTH="${SENTRY_BACKUP_OFFSET_WIDTH:-15}"

# rclone remote name synthesised purely from env vars (see backup_require_creds); it never
# touches a persisted rclone.conf, so the service is hermetic under systemd.
_SB_REMOTE="R2BACKUP"

# file_size <path> — byte size of a regular file. GNU `stat -c %s`, else BSD `stat -f %z`.
file_size() {
  stat -c %s "$1" 2>/dev/null || stat -f %z "$1"
}

# pad <n> — zero-pad an integer to SENTRY_BACKUP_OFFSET_WIDTH digits.
pad() {
  printf "%0${SENTRY_BACKUP_OFFSET_WIDTH}d" "$1"
}

# extract_range <file> <start> <len> <out> — copy the byte range [start, start+len) of
# <file> into <out>, byte-exactly, WITHOUT reading the whole file. `tail -c +N` (1-based)
# seeks on a regular file; `head -c LEN` bounds the length. Portable across GNU and BSD.
extract_range() {
  local file="$1" start="$2" len="$3" out="$4"
  # `head -c LEN` closes the pipe after LEN bytes; on a non-final chunk `tail` still has the rest of a
  # multi-GB file to write, gets SIGPIPE/broken-pipe, and exits non-zero — EXPECTED. Shield it from the
  # caller's `set -o pipefail`/`errexit`; correctness is enforced by the caller's exact-size check (a
  # genuine short read yields the wrong size and is caught there), not by tail's exit status.
  { tail -c "+$((start + 1))" "$file" 2>/dev/null | head -c "$len" >"$out"; } || true
}

# backup_require_creds — validate configuration and, for rclone, wire the R2 remote from
# env. FAILS CLOSED (non-zero exit, clear message) if required creds are absent. Never
# echoes secret values.
backup_require_creds() {
  local client="${SENTRY_BACKUP_CLIENT:-rclone}"
  case "$client" in
    local)
      : "${SENTRY_BACKUP_LOCAL_DIR:?SENTRY_BACKUP_LOCAL_DIR must be set for SENTRY_BACKUP_CLIENT=local}"
      mkdir -p "$SENTRY_BACKUP_LOCAL_DIR"
      ;;
    rclone)
      command -v rclone >/dev/null 2>&1 || {
        echo "sentry-backup: rclone not found on PATH (install it / add to runtimeInputs)" >&2
        exit 4
      }
      # R2 S3 credentials — operator-provided (agenix secret → systemd EnvironmentFile).
      # NEVER hardcoded; the :? expansion aborts with a clear message when unset/empty.
      : "${R2_ACCESS_KEY_ID:?R2_ACCESS_KEY_ID must be set (R2 S3 access-key-id) — from the agenix secret / EnvironmentFile}"
      : "${R2_SECRET_ACCESS_KEY:?R2_SECRET_ACCESS_KEY must be set (R2 S3 secret) — from the agenix secret / EnvironmentFile}"
      local endpoint="${R2_ENDPOINT:-}"
      if [ -z "$endpoint" ]; then
        : "${R2_ACCOUNT_ID:?R2_ENDPOINT or R2_ACCOUNT_ID must be set (endpoint is https://<ACCOUNT_ID>.r2.cloudflarestorage.com)}"
        endpoint="https://${R2_ACCOUNT_ID}.r2.cloudflarestorage.com"
      fi
      # Synthesise the remote via RCLONE_CONFIG_<REMOTE>_* env (no rclone.conf on disk).
      export "RCLONE_CONFIG_${_SB_REMOTE}_TYPE=s3"
      export "RCLONE_CONFIG_${_SB_REMOTE}_PROVIDER=Cloudflare"
      export "RCLONE_CONFIG_${_SB_REMOTE}_ACCESS_KEY_ID=${R2_ACCESS_KEY_ID}"
      export "RCLONE_CONFIG_${_SB_REMOTE}_SECRET_ACCESS_KEY=${R2_SECRET_ACCESS_KEY}"
      export "RCLONE_CONFIG_${_SB_REMOTE}_ENDPOINT=${endpoint}"
      export "RCLONE_CONFIG_${_SB_REMOTE}_REGION=auto"
      # R2 tokens usually lack CreateBucket; skip the pre-flight HEAD/create on the bucket.
      export "RCLONE_CONFIG_${_SB_REMOTE}_NO_CHECK_BUCKET=true"
      ;;
    *)
      echo "sentry-backup: unknown SENTRY_BACKUP_CLIENT='$client' (want rclone|local)" >&2
      exit 4
      ;;
  esac
}

# r2_put <src> <key> — upload local file <src> to object <key> (relative to the bucket).
r2_put() {
  local src="$1" key="$2"
  case "${SENTRY_BACKUP_CLIENT:-rclone}" in
    local)
      local dst="${SENTRY_BACKUP_LOCAL_DIR}/${key}"
      mkdir -p "$(dirname "$dst")"
      cp "$src" "$dst"
      ;;
    rclone)
      rclone copyto "$src" "${_SB_REMOTE}:${SENTRY_BACKUP_BUCKET}/${key}"
      ;;
  esac
}

# r2_get <key> <dst> — download object <key> to local file <dst>.
r2_get() {
  local key="$1" dst="$2"
  case "${SENTRY_BACKUP_CLIENT:-rclone}" in
    local)
      cp "${SENTRY_BACKUP_LOCAL_DIR}/${key}" "$dst"
      ;;
    rclone)
      rclone copyto "${_SB_REMOTE}:${SENTRY_BACKUP_BUCKET}/${key}" "$dst"
      ;;
  esac
}

# r2_ls_files <prefix> — basenames of the FILES directly under <prefix> (one per line).
r2_ls_files() {
  local prefix="$1"
  case "${SENTRY_BACKUP_CLIENT:-rclone}" in
    local)
      local d="${SENTRY_BACKUP_LOCAL_DIR}/${prefix}" f
      [ -d "$d" ] || return 0
      for f in "$d"/*; do
        [ -f "$f" ] || continue
        basename "$f"
      done
      ;;
    rclone)
      rclone lsf --files-only "${_SB_REMOTE}:${SENTRY_BACKUP_BUCKET}/${prefix}/" 2>/dev/null || true
      ;;
  esac
}

# r2_ls_dirs <prefix> — names of the SUB-DIRECTORIES directly under <prefix> (one per
# line, trailing slash stripped). Used to enumerate lineages.
r2_ls_dirs() {
  local prefix="$1"
  case "${SENTRY_BACKUP_CLIENT:-rclone}" in
    local)
      local d="${SENTRY_BACKUP_LOCAL_DIR}/${prefix}" f
      [ -d "$d" ] || return 0
      for f in "$d"/*; do
        [ -d "$f" ] || continue
        basename "$f"
      done
      ;;
    rclone)
      rclone lsf --dirs-only "${_SB_REMOTE}:${SENTRY_BACKUP_BUCKET}/${prefix}/" 2>/dev/null \
        | sed 's:/*$::' || true
      ;;
  esac
}
