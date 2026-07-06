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
#
# deploy-index.sh — build + integrity-checked deploy of a bean-index dist bundle to the
# idx box, matching the systemd launcher's newest-mtime bundle selection
# (infra: modules/bean-index.nix). The idx launcher runs whichever
# dist/cardano-bean-index-* directory has the newest mtime, so a *partial* transfer that
# leaves an incomplete bundle newest silently crash-loops every unit with
# `ClassNotFoundException: BeanIndexMain` (observed 2026-07-02 after a broken-pipe rsync).
#
# This script makes that class of failure impossible via two gates:
#
#   Gate 1 — Integrity check (before flipping the newest-mtime pointer):
#     (a) jar-count + BeanIndexMain presence (the 2026-07-02 guard).
#     (b) SHA-256 checksum manifest: generated on the build host inside the bundle's
#         lib/ dir (MANIFEST.sha256), transferred as part of the rsync, then verified
#         on idx with `sha256sum -c` before the mtime flip.  A truncated / bit-flipped
#         jar fails here; the mtime pointer is NEVER advanced and running units are
#         left untouched.
#
#   Gate 2 — Sequential, restore-aware health probe (with --restart):
#     Units are restarted one at a time in small→large order (preview → preprod → mainnet)
#     so that the cheap units validate the bundle before the expensive mainnet fold starts.
#     After each `systemctl restart`, the script:
#       (a) waits 30 s for the JVM to emit its first startup log lines, then reads the
#           unit journal to detect the startup mode:
#             "folding settled store from genesis"    → cold fold  (mainnet: ~90 min)
#             "restored ledger-accounting checkpoint" → warm restore (minutes)
#       (b) polls /api/v1/health every 10 s for up to the effective probe window:
#             warm: capped at 300 s regardless of the per-net default
#             cold / unknown: full HEALTH_TIMEOUT_<NET> (default 7200 s for mainnet)
#       (c) prints progress every 60 s so a legitimately-folding cold unit is never
#           mistaken for a crash-loop; only hard-fails after the timeout expires.
#     Only when the current unit is healthy does the script proceed to the next.
#
# If the integrity check fails, the newest-mtime pointer is never advanced and the
# running units are left untouched.
#
# Usage:
#   scripts/deploy-index.sh [--rev <git-rev>] [--build] [--restart] [--networks "preview preprod mainnet"]
#
#   --rev <rev>    Name the bundle cardano-bean-index-<rev>-linux-x86_64 (default: git rev-parse --short HEAD).
#   --build        Rebuild the dist on the build host first (rsync src + make-dist-index.sh).
#   --restart      Restart the units SEQUENTIALLY after a successful integrity check + flip.
#   --networks     Space-separated nets to restart/verify (default: "preview preprod mainnet").
#
# Hosts (override via env): BUILD_HOST, IDX_HOST, IDX_ROOT.
# IDX_HOST may be set to a raw IP address (e.g. IDX_HOST=159.69.57.53) when the build host
# cannot resolve the hostname — both the local SSH connection and the inter-host rsync use
# this variable directly.
#
# Per-network health-probe timeouts (seconds, override via env):
#   HEALTH_TIMEOUT_PREVIEW  — default 600  (warm restores typical; cold cap applies)
#   HEALTH_TIMEOUT_PREPROD  — default 600
#   HEALTH_TIMEOUT_MAINNET  — default 7200 (allows a full cold from-genesis fold, ~90 min)
#
# Warm-restore cap: if the journal confirms a checkpoint restore, the effective probe window
# is capped at 300 s regardless of the per-net timeout.
set -euo pipefail

BUILD_HOST="${BUILD_HOST:-x86_64-linux-1.zw3rk.com}"
IDX_HOST="${IDX_HOST:-idx.kalxas.com}"
IDX_ROOT="${IDX_ROOT:-cardano-bean}"          # ~/cardano-bean on the idx box
SRC_DIR="${SRC_DIR:-cardano-bean-src}"        # ~/cardano-bean-src on the build host
EXPECT_JARS="${EXPECT_JARS:-48}"              # a complete index bundle ships this many jars
SSH="ssh -o BatchMode=yes"

# Per-network health-probe timeouts (seconds).
# These govern cold folds and unknown-mode cases; confirmed warm restores cap at 300 s.
HEALTH_TIMEOUT_PREVIEW="${HEALTH_TIMEOUT_PREVIEW:-600}"
HEALTH_TIMEOUT_PREPROD="${HEALTH_TIMEOUT_PREPROD:-600}"
HEALTH_TIMEOUT_MAINNET="${HEALTH_TIMEOUT_MAINNET:-7200}"

# Maximum probe window for a confirmed warm (checkpoint) restore — minutes, not hours.
HEALTH_TIMEOUT_WARM="${HEALTH_TIMEOUT_WARM:-300}"

REV="$(git rev-parse --short HEAD)"
DO_BUILD=0 DO_RESTART=0
NETWORKS="preview preprod mainnet"
declare -A PORT=( [preview]=1444 [preprod]=1454 [mainnet]=1464 )

while [ $# -gt 0 ]; do
  case "$1" in
    --rev) REV="$2"; shift 2 ;;
    --build) DO_BUILD=1; shift ;;
    --restart) DO_RESTART=1; shift ;;
    --networks) NETWORKS="$2"; shift 2 ;;
    *) printf 'unknown arg: %s\n' "$1" >&2; exit 2 ;;
  esac
done

BUNDLE="cardano-bean-index-${REV}-linux-x86_64"
say() { printf '\033[1;36m▶ %s\033[0m\n' "$*"; }
die() { printf '\033[1;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

# ── Build phase ──────────────────────────────────────────────────────────────

if [ "$DO_BUILD" = 1 ]; then
  say "build $REV on $BUILD_HOST"
  # Exclude unix sockets (e.g. devnet/node.sock): stray sockets are not regular files and
  # break `nix copy` on the build host when they end up in the transferred source tree.
  nix run nixpkgs#rsync -- -az --delete \
    --exclude='.git' --exclude='build' --exclude='*/build' --exclude='dist' --exclude='.gradle' \
    --exclude='*.db' --exclude='db' --exclude='keys' --exclude='wallet' \
    --exclude='*.sock' \
    ./ "$BUILD_HOST:$SRC_DIR/"
  # shellcheck disable=SC2029
  $SSH "$BUILD_HOST" "cd ~/$SRC_DIR && chmod -R u+w dist 2>/dev/null; rm -rf dist && nix develop --accept-flake-config -c bash scripts/make-dist-index.sh"
fi

# ── Bundle staging: rename + direct-transfer build host → idx ────────────────

say "rename dist -> $BUNDLE + direct transfer $BUILD_HOST -> $IDX_HOST"
# chmod -R u+w after cp -a: the nix-store-sourced JDK bundles read-only legal/ files.
# Making them writable before the rsync ensures the destination can be overwritten when
# the same bundle name is re-transferred (e.g. a hotfix re-deploy under the same rev).
# shellcheck disable=SC2029
$SSH "$BUILD_HOST" "cd ~/$SRC_DIR/dist \
  && rm -rf '$BUNDLE' \
  && cp -a cardano-bean-index-dev-linux-x86_64 '$BUNDLE' \
  && chmod -R u+w '$BUNDLE' \
  && test \$(ls '$BUNDLE'/lib/*.jar | wc -l) -ge $EXPECT_JARS \
  && (cd '$BUNDLE'/lib && sha256sum ./*.jar > MANIFEST.sha256) \
  && rsync -a -e 'ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes' '$BUNDLE' $IDX_HOST:$IDX_ROOT/dist/"

# ── Gate 1: integrity check + checksum verification ──────────────────────────

say "INTEGRITY CHECK + checksum verification on $IDX_HOST (before touching the newest-mtime pointer)"
# shellcheck disable=SC2029
$SSH "$IDX_HOST" "cd ~/$IDX_ROOT/dist/'$BUNDLE' \
  && J=\$(ls lib/*.jar | wc -l) \
  && M=\$(grep -l BeanIndexMain lib/*.jar 2>/dev/null | wc -l) \
  && echo \"jars=\$J beanIndexMain=\$M (expect >=$EXPECT_JARS / 1)\" \
  && [ \"\$J\" -ge $EXPECT_JARS ] && [ \"\$M\" -ge 1 ] \
  && (cd lib && sha256sum -c MANIFEST.sha256 >/dev/null)" \
  || die "integrity check FAILED — incomplete bundle or checksum mismatch; newest-mtime NOT advanced, running units untouched"

say "integrity OK — flip newest-mtime to $BUNDLE"
# shellcheck disable=SC2029
$SSH "$IDX_HOST" "touch ~/$IDX_ROOT/dist/'$BUNDLE'"

# ── Gate 2: sequential, restore-aware restart + health probe ─────────────────

if [ "$DO_RESTART" = 1 ]; then
  say "sequential restart (small→large: preview → preprod → mainnet), health-gated between units"

  for n in $NETWORKS; do

    # Step 1 — restart this unit only; do not touch the next until this one is healthy.
    say "  restarting bean-index-$n …"
    # shellcheck disable=SC2029
    $SSH "root@$IDX_HOST" "systemctl restart bean-index-$n" \
      || $SSH "$IDX_HOST" "sudo systemctl restart bean-index-$n"

    # Step 2 — detect startup mode from the unit journal.
    # Wait long enough for the JVM to start up and emit its first log lines (~10–20 s typical).
    # Two distinguishable modes after #81 restore-aware startup:
    #   "folding settled store from genesis"    → cold fold; mainnet takes ~90 min
    #   "restored ledger-accounting checkpoint" → warm restore; completes in minutes
    say "  waiting 30 s for bean-index-$n to log its startup mode …"
    sleep 30

    # shellcheck disable=SC2029
    journal_recent=$($SSH "$IDX_HOST" \
      "journalctl -u bean-index-$n --since '3 minutes ago' --no-pager -q 2>/dev/null || true")

    # Resolve the per-net ceiling, then tighten for confirmed warm restores.
    case "$n" in
      preview)  net_timeout="$HEALTH_TIMEOUT_PREVIEW" ;;
      preprod)  net_timeout="$HEALTH_TIMEOUT_PREPROD" ;;
      mainnet)  net_timeout="$HEALTH_TIMEOUT_MAINNET" ;;
      *)        net_timeout=600 ;;
    esac

    if echo "$journal_recent" | grep -q 'folding settled store from genesis'; then
      startup_mode="cold (from-genesis fold)"
      effective_timeout="$net_timeout"
    elif echo "$journal_recent" | grep -q 'restored ledger-accounting checkpoint'; then
      startup_mode="warm (checkpoint restore)"
      # A checkpoint restore completes in minutes; cap the window so we don't wait 2 h
      # for a service that is actually crash-looping on a warm restart.
      if [ "$net_timeout" -lt "$HEALTH_TIMEOUT_WARM" ]; then
        effective_timeout="$net_timeout"
      else
        effective_timeout="$HEALTH_TIMEOUT_WARM"
      fi
    else
      # No startup marker yet — journal may be slightly behind; treat as potentially cold.
      startup_mode="mode unknown (no startup marker in journal — treating as cold)"
      effective_timeout="$net_timeout"
    fi
    say "  bean-index-$n: $startup_mode — probe window ${effective_timeout}s"

    # Step 3 — poll /api/v1/health until healthy or the effective timeout is reached.
    # Progress is printed every 60 s so the operator can distinguish a legitimate slow fold
    # from a crash-loop without having to watch the raw journal.
    p="${PORT[$n]}"
    ok=""
    elapsed=0
    while [ "$elapsed" -lt "$effective_timeout" ]; do
      # shellcheck disable=SC2029
      if $SSH "$IDX_HOST" "curl -s --max-time 4 http://127.0.0.1:$p/api/v1/health" \
          2>/dev/null | grep -q ok; then
        ok=1; break
      fi
      sleep 10
      elapsed=$(( elapsed + 10 ))
      # Report progress every 60 s so cold folds don't look like hangs.
      if [ $(( elapsed % 60 )) -eq 0 ]; then
        say "  … bean-index-$n :$p still starting (${elapsed}s / ${effective_timeout}s elapsed, $startup_mode)"
      fi
    done

    if [ -n "$ok" ]; then
      printf '  \033[1;32m✓\033[0m  bean-index-%s :%s healthy (%s, ~%ss)\n' \
        "$n" "$p" "$startup_mode" "$elapsed"
    else
      die "health probe FAILED: bean-index-$n :$p did not become healthy within ${effective_timeout}s ($startup_mode) — check: ssh $IDX_HOST 'journalctl -u bean-index-$n --no-pager | tail -50'"
    fi

  done  # for n in $NETWORKS
fi

say "deployed $BUNDLE"
