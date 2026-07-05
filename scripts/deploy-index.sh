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
#   Gate 2 — Post-restart health probe (after mtime flip, with --restart):
#     After each `systemctl restart`, poll the unit's /api/v1/health endpoint on its
#     assigned port for up to HEALTH_PROBE_POLLS×10s (default 600s).  If the unit
#     does not report healthy within the timeout the script exits non-zero with a
#     clear message — a corrupt bundle that manages to start but crash-loops is
#     caught here rather than silently leaving the service degraded.
#
# If the integrity check fails, the newest-mtime pointer is never advanced and the
# running units are left untouched.
#
# Usage:
#   scripts/deploy-index.sh [--rev <git-rev>] [--build] [--restart] [--networks "preview preprod mainnet"]
#
#   --rev <rev>    Name the bundle cardano-bean-index-<rev>-linux-x86_64 (default: git rev-parse --short HEAD).
#   --build        Rebuild the dist on the build host first (rsync src + make-dist-index.sh).
#   --restart      systemctl restart the units after a successful integrity check + flip.
#   --networks     Space-separated nets to restart/verify (default: preview preprod mainnet).
#
# Hosts (override via env): BUILD_HOST, IDX_HOST, IDX_ROOT.
set -euo pipefail

BUILD_HOST="${BUILD_HOST:-x86_64-linux-1.zw3rk.com}"
IDX_HOST="${IDX_HOST:-idx.kalxas.com}"
IDX_ROOT="${IDX_ROOT:-cardano-bean}"          # ~/cardano-bean on the idx box
SRC_DIR="${SRC_DIR:-cardano-bean-src}"        # ~/cardano-bean-src on the build host
EXPECT_JARS="${EXPECT_JARS:-48}"              # a complete index bundle ships this many jars
HEALTH_PROBE_POLLS="${HEALTH_PROBE_POLLS:-60}" # polls × 10s = default 600s health-probe window
SSH="ssh -o BatchMode=yes"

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
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

BUNDLE="cardano-bean-index-${REV}-linux-x86_64"
say() { printf '\033[1;36m▶ %s\033[0m\n' "$*"; }
die() { printf '\033[1;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

if [ "$DO_BUILD" = 1 ]; then
  say "build $REV on $BUILD_HOST"
  nix run nixpkgs#rsync -- -az --delete \
    --exclude='.git' --exclude='build' --exclude='*/build' --exclude='dist' --exclude='.gradle' \
    --exclude='*.db' --exclude='db' --exclude='keys' --exclude='wallet' \
    ./ "$BUILD_HOST:$SRC_DIR/"
  # shellcheck disable=SC2029
  $SSH "$BUILD_HOST" "cd ~/$SRC_DIR && chmod -R u+w dist 2>/dev/null; rm -rf dist && nix develop --accept-flake-config -c bash scripts/make-dist-index.sh"
fi

say "rename dist -> $BUNDLE + direct transfer $BUILD_HOST -> $IDX_HOST"
# shellcheck disable=SC2029
$SSH "$BUILD_HOST" "cd ~/$SRC_DIR/dist \
  && rm -rf '$BUNDLE' \
  && cp -a cardano-bean-index-dev-linux-x86_64 '$BUNDLE' \
  && test \$(ls '$BUNDLE'/lib/*.jar | wc -l) -ge $EXPECT_JARS \
  && (cd '$BUNDLE'/lib && sha256sum ./*.jar > MANIFEST.sha256) \
  && rsync -a -e 'ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes' '$BUNDLE' $IDX_HOST:$IDX_ROOT/dist/"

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

if [ "$DO_RESTART" = 1 ]; then
  say "restart + health probe (×${HEALTH_PROBE_POLLS}×10s each): $NETWORKS"
  for n in $NETWORKS; do $SSH "root@$IDX_HOST" "systemctl restart bean-index-$n" || $SSH "$IDX_HOST" "sudo systemctl restart bean-index-$n"; done
  for n in $NETWORKS; do
    p="${PORT[$n]}"
    ok=""
    for _ in $(seq 1 "$HEALTH_PROBE_POLLS"); do
      if $SSH "$IDX_HOST" "curl -s --max-time 4 http://127.0.0.1:$p/api/v1/health" 2>/dev/null | grep -q ok; then ok=1; break; fi
      sleep 10
    done
    if [ -n "$ok" ]; then
      printf '  \033[1;32m✓\033[0m %s :%s serving\n' "$n" "$p"
    else
      die "health probe FAILED: bean-index-$n :$p on $IDX_HOST did not report healthy within $((HEALTH_PROBE_POLLS * 10))s — bundle may be corrupt or service crash-looping; check: ssh $IDX_HOST 'systemctl status bean-index-$n'"
    fi
  done
fi
say "deployed $BUNDLE"
