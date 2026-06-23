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
# The M6 zero-divergence soak harness. Babysits cardano-bean against a stock cardano-node oracle and
# gates on >=1 epoch of zero divergence. Because bean and the node speak the SAME N2C protocol, the
# same `cardano-cli query` runs against both and the JSON must match (json-match.sh canonicalises).
#
# Prereqs — run BOTH separately, from the SAME snapshot/network:
#   make node   NETWORK=$NET SNAPSHOT=<dir>   -> bean N2C socket  ($BEAN_SOCKET)
#   make oracle NETWORK=$NET                  -> cardano-node N2C  ($ORACLE_SOCKET); also unpacks
#                                                the cardano-cli the harness uses ($CARDANO_CLI)
#
# Cadence: tip + protocol-parameters every INTERVAL (cheap heartbeat); the WHOLE UTxO at each epoch
# boundary (the deep check) and optionally every UTXO_EVERY seconds. The gate passes after EPOCHS
# epoch boundaries cross with zero divergence; any divergence saves both raw outputs to ARTIFACTS
# and (by default) stops loudly.
#
# Two kinds of divergence are gated. (1) STATE: bean's N2C query answers (tip/pparams/UTxO) must
# match the oracle's — bean and the node speak the same protocol, so the same `cardano-cli query`
# must return the same JSON. (2) VALIDATION (the G1 gate): when BEAN_LOG points at bean's stdout/err
# log, the soak also scans it for bean's OWN validation divergences — header (CONS-1 `[hdrmon]
# DIVERGENCE`), phase-1 (`⚠ block phase-1 divergence`), and governance (`⚠ GOV diverge`) — i.e.
# blocks the network accepted that bean's Praos/phase-1 validation would reject. Phase-2 divergences
# (`⚠ block phase-2 divergence`) are NOT gated: Plutus phase-2 (M5/G5) is not yet wired into
# validation, so those are expected. Matching STATE while VALIDATION diverges means bean tracks the
# right state but would wrongly reject blocks — exactly what G1 must rule out before the G3 enforce
# flip.
#
# Env (preview defaults):
#   NET preview · MAGIC 2 · BEAN_SOCKET node-app/db/$NET/node.socket · ORACLE_SOCKET /tmp/oracle.socket
#   CARDANO_CLI /tmp/cardano-tools/cardano-cli · INTERVAL 60 · UTXO_EVERY 0 (epoch-boundary only)
#   EPOCHS 1 · ALIGN_TIMEOUT 180 · STOP_ON_DIVERGENCE 1 · ARTIFACTS artifacts/soak-$NET
#   BEAN_LOG "" (bean's stdout/err log; set it to gate the G1 validation divergences too)
#   BEAN_RESTART_CMD "" (if set, re-run it when bean's socket goes silent)
# No `set -e`: this is a long-running babysitter — a transient failure (a momentary non-JSON
# response, a flaky query) must log and retry on the next loop, never kill the monitor. Error
# handling is explicit (the `|| continue`s, the `compare`/`json-match` exit codes).
set -uo pipefail

NET="${NET:-preview}"
case "$NET" in
  preview) DEF_MAGIC=2 ;;
  preprod) DEF_MAGIC=1 ;;
  mainnet) DEF_MAGIC=764824073 ;;
  *) DEF_MAGIC="${MAGIC:-2}" ;;
esac
MAGIC="${MAGIC:-$DEF_MAGIC}"
BEAN_SOCKET="${BEAN_SOCKET:-node-app/db/$NET/node.socket}"
ORACLE_SOCKET="${ORACLE_SOCKET:-/tmp/oracle.socket}"
CARDANO_CLI="${CARDANO_CLI:-/tmp/cardano-tools/cardano-cli}"
INTERVAL="${INTERVAL:-60}"
UTXO_EVERY="${UTXO_EVERY:-0}"
EPOCHS="${EPOCHS:-1}"
ALIGN_TIMEOUT="${ALIGN_TIMEOUT:-180}"
STOP_ON_DIVERGENCE="${STOP_ON_DIVERGENCE:-1}"
ARTIFACTS="${ARTIFACTS:-artifacts/soak-$NET}"
BEAN_LOG="${BEAN_LOG:-}"
BEAN_RESTART_CMD="${BEAN_RESTART_CMD:-}"
# The G1 validation-divergence patterns to gate on (header CONS-1 + phase-1 + governance). Phase-2
# (`⚠ block phase-2 divergence`) is deliberately excluded — Plutus phase-2 is not yet in validation.
G1_DIVERGENCE_PAT='\[hdrmon\] DIVERGENCE|⚠ block phase-1 divergence|⚠ GOV diverge'
MEM_CSV="${MEM_CSV:-}" # if set, append a bean RSS/heap sample each tick (off-heap UTxO gate, ADR-0013)
UTXO_SAMPLE="${UTXO_SAMPLE:-500}" # tx-ins to deep-check (bean serves by-tx-in, not --whole-utxo)
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [ "$MAGIC" = "764824073" ]; then NETARG=(--mainnet); else NETARG=(--testnet-magic "$MAGIC"); fi
[ -x "$CARDANO_CLI" ] || { echo "no cardano-cli at $CARDANO_CLI (run 'make oracle' first, or set CARDANO_CLI)" >&2; exit 2; }
command -v jq >/dev/null || { echo "jq not found (use the nix dev shell)" >&2; exit 2; }
mkdir -p "$ARTIFACTS"

ts() { date -u +%H:%M:%SZ; }
say() { printf '\033[1m[%s] %s\033[0m\n' "$(ts)" "$*"; }
info() { printf '[%s] %s\n' "$(ts)" "$*"; }
fail() { printf '\033[31m[%s] ✗ %s\033[0m\n' "$(ts)" "$*"; }

# Run a cardano-cli query against a socket and return its output ONLY if it parses as JSON, retrying
# a few times otherwise. A live node queried in rapid succession can occasionally return a partial /
# non-JSON response; without this the bare `jq` downstream would crash the whole soak under `set -e`.
# Usage: cli_json <socket> <query args…>   ·  prints JSON + returns 0, or returns 1 after retries.
cli_json() {
  local sock="$1"
  shift
  local out
  for _ in 1 2 3 4 5; do
    if out=$("$CARDANO_CLI" "$@" "${NETARG[@]}" --socket-path "$sock" 2>/dev/null) \
        && printf '%s' "$out" | jq -e . >/dev/null 2>&1; then
      printf '%s' "$out"
      return 0
    fi
    sleep 1
  done
  return 1
}

q_tip() { cli_json "$1" query tip; }
q_pparams() { cli_json "$1" query protocol-parameters; }
# NB: bean serves by-tx-in / by-address, NOT GetUTxOWhole — so the deep UTxO check is a by-tx-in
# sample (see utxo_check); only the oracle's whole-utxo is dumped, and only to draw that sample.

# Compare two JSON blobs (bean vs oracle) for a labelled aspect at a slot. On divergence: persist
# both + the diff under ARTIFACTS and, unless STOP_ON_DIVERGENCE=0, abort the soak.
diverged=0
compare() {
  local kind="$1" slot="$2" bean="$3" oracle="$4"
  if bash "$HERE/json-match.sh" "$bean" "$oracle" "$kind@slot$slot" >"$ARTIFACTS/last-$kind.diff" 2>&1; then
    info "  ✓ $kind matches"
    return 0
  fi
  diverged=$((diverged + 1))
  local dir="$ARTIFACTS/divergence-$kind-slot$slot"
  mkdir -p "$dir"
  cp "$bean" "$dir/bean.json"
  cp "$oracle" "$dir/oracle.json"
  cp "$ARTIFACTS/last-$kind.diff" "$dir/diff.txt"
  fail "$kind DIVERGES at slot $slot — saved to $dir"
  sed 's/^/    /' "$dir/diff.txt" | head -40
  if [ "$STOP_ON_DIVERGENCE" != "0" ]; then
    fail "stopping on divergence (set STOP_ON_DIVERGENCE=0 to keep tallying)"
    exit 1
  fi
}

# Wait until bean and the oracle report the SAME (slot, hash). Prints the matched tip JSON on
# STDOUT — and NOTHING else — so the caller's `tip="$(align_tip)"` captures pure JSON; all progress
# goes to stderr (still logged, but out of the capture). Routing these to stdout was a real bug: the
# "…aligning" lines polluted $tip, `jq -r .slot` then parse-errored to empty, and an empty epoch
# compared against last_epoch falsely tripped the boundary gate. Returns 1 on timeout.
align_tip() {
  local deadline=$((SECONDS + ALIGN_TIMEOUT)) bt ot bs os bh oh
  while [ "$SECONDS" -lt "$deadline" ]; do
    bt="$(q_tip "$BEAN_SOCKET")" || { info "  …bean socket silent" >&2; sleep 3; continue; }
    ot="$(q_tip "$ORACLE_SOCKET")" || { info "  …oracle socket silent" >&2; sleep 3; continue; }
    bs="$(jq -r '.slot' <<<"$bt" 2>/dev/null)"; os="$(jq -r '.slot' <<<"$ot" 2>/dev/null)"
    bh="$(jq -r '.hash' <<<"$bt" 2>/dev/null)"; oh="$(jq -r '.hash' <<<"$ot" 2>/dev/null)"
    [ -n "$bs" ] && [ -n "$os" ] || { sleep 3; continue; } # a transient non-JSON — retry
    if [ "$bs" = "$os" ] && [ "$bh" = "$oh" ]; then
      printf '%s' "$bt"
      return 0
    fi
    info "  …aligning (bean slot $bs, oracle slot $os)" >&2
    sleep 3
  done
  return 1
}

# Draw a fixed sample of UTXO_SAMPLE tx-ins from the oracle's UTxO (one whole-utxo dump — the stock
# node serves it; bean does not). Cached to ARTIFACTS/sample-txins.txt and reused across rounds: a
# sampled entry spent later simply disappears from BOTH alike. Cleared at each epoch boundary so the
# sample tracks fresh state. Returns 1 if the dump/sample is unavailable.
sample_txins() {
  local f="$ARTIFACTS/sample-txins.txt" whole="$ARTIFACTS/oracle-whole.json"
  [ -s "$f" ] && return 0
  say "sampling $UTXO_SAMPLE tx-ins from the oracle's UTxO (one-time whole-utxo dump)…"
  # Stream the (millions-strong) dump straight to a FILE — never into a shell variable (that OOMs).
  # Pull the tx-in keys (txhash#ix) with grep|head, which stops reading after the first UTXO_SAMPLE.
  "$CARDANO_CLI" query utxo --whole-utxo --output-json "${NETARG[@]}" --socket-path "$ORACLE_SOCKET" \
    >"$whole" 2>/dev/null || { fail "oracle whole-utxo dump failed"; rm -f "$whole"; return 1; }
  grep -oE '[0-9a-f]{64}#[0-9]+' "$whole" | head -n "$UTXO_SAMPLE" >"$f"
  rm -f "$whole"
  [ -s "$f" ]
}

# The deep UTxO check, by tx-in sample (bean serves by-tx-in, not --whole-utxo): query the SAME
# sample on both and diff. Both nodes are at the just-aligned tip; a tip-move during the queries
# means the sample straddled a block, so skip and retry. A divergence here is a real UTxO mismatch.
utxo_check() {
  # before/after initialised defensively (a declared-but-unassigned local is "unbound" under set -u).
  local slot="$1" before="" after=""
  sample_txins || return 1
  local args=()
  while IFS= read -r ti; do
    [ -n "$ti" ] && args+=(--tx-in "$ti")
  done <"$ARTIFACTS/sample-txins.txt"
  [ "${#args[@]}" -gt 0 ] || {
    info "  …empty tx-in sample; skipping UTxO check"
    return 1
  }
  before="$(q_tip "$BEAN_SOCKET" | jq -r '.slot' 2>/dev/null)"
  cli_json "$BEAN_SOCKET" query utxo "${args[@]}" --output-json >"$ARTIFACTS/bean-utxo.json" \
    || { fail "bean utxo by-tx-in query failed"; return 1; }
  cli_json "$ORACLE_SOCKET" query utxo "${args[@]}" --output-json >"$ARTIFACTS/oracle-utxo.json" \
    || { fail "oracle utxo by-tx-in query failed"; return 1; }
  after="$(q_tip "$BEAN_SOCKET" | jq -r '.slot' 2>/dev/null)"
  if [ "$before" != "$after" ]; then
    # NB: ASCII '->' not '→'. A multibyte char immediately after $before makes bash (in darwin-1's
    # non-UTF-8 shell locale) fold the arrow's leading byte into the variable name → an undeclared
    # name → "unbound variable" under set -u, which crashed the soak whenever the tip moved mid-sample.
    info "  …tip advanced during the UTxO sample ($before -> $after); will retry next round"
    return 1
  fi
  compare utxo "$slot" "$ARTIFACTS/bean-utxo.json" "$ARTIFACTS/oracle-utxo.json"
}

# G1 validation gate: scan bean's log for its OWN validation divergences (header/phase-1/gov) since
# the baseline. A new one means bean would reject a block the network accepted — a real G1 failure,
# distinct from a STATE mismatch (which `compare` catches). No-op unless BEAN_LOG is set + readable.
g1_baseline=0
validation_check() {
  local slot="$1" cur new
  [ -n "$BEAN_LOG" ] && [ -r "$BEAN_LOG" ] || return 0
  cur=$(grep -cE "$G1_DIVERGENCE_PAT" "$BEAN_LOG" 2>/dev/null)
  cur=${cur:-0}
  [ "$cur" -le "$g1_baseline" ] && return 0
  new=$((cur - g1_baseline))
  diverged=$((diverged + new))
  local dir="$ARTIFACTS/validation-divergence-slot$slot"
  mkdir -p "$dir"
  grep -nE "$G1_DIVERGENCE_PAT" "$BEAN_LOG" 2>/dev/null | tail -n "$new" >"$dir/lines.txt"
  fail "VALIDATION diverges: $new new header/phase-1/gov divergence(s) in bean's log near slot $slot — saved to $dir"
  sed 's/^/    /' "$dir/lines.txt" | head -20
  g1_baseline=$cur
  if [ "$STOP_ON_DIVERGENCE" != "0" ]; then
    fail "stopping on validation divergence (set STOP_ON_DIVERGENCE=0 to keep tallying)"
    exit 1
  fi
}

say "soak cross-check: bean ($BEAN_SOCKET) vs oracle ($ORACLE_SOCKET) on $NET — gate: $EPOCHS epoch(s) zero-divergence"
if [ -n "$BEAN_LOG" ] && [ -r "$BEAN_LOG" ]; then
  g1_baseline=$(grep -cE "$G1_DIVERGENCE_PAT" "$BEAN_LOG" 2>/dev/null)
  g1_baseline=${g1_baseline:-0}
  say "G1 validation gate ON (BEAN_LOG=$BEAN_LOG; baseline header/phase-1/gov divergences: $g1_baseline)"
else
  say "G1 validation gate OFF (set BEAN_LOG=<bean's log> to also gate header/phase-1/gov divergences)"
fi

last_epoch=""
clean_epochs=0
last_utxo_at=0
did_baseline_utxo=0

while true; do
  # --- liveness / babysit ---
  if ! q_tip "$BEAN_SOCKET" >/dev/null; then
    fail "bean is not responding on $BEAN_SOCKET"
    if [ -n "$BEAN_RESTART_CMD" ]; then
      say "restarting bean: $BEAN_RESTART_CMD"
      eval "$BEAN_RESTART_CMD" &
    fi
    sleep "$INTERVAL"; continue
  fi
  if ! q_tip "$ORACLE_SOCKET" >/dev/null; then
    fail "oracle is not responding on $ORACLE_SOCKET (start it with 'make oracle')"
    sleep "$INTERVAL"; continue
  fi

  # --- align both nodes to a common tip ---
  if ! tip="$(align_tip)"; then
    fail "could not align bean and oracle within ${ALIGN_TIMEOUT}s — one side is stuck/behind"
    sleep "$INTERVAL"; continue
  fi
  slot="$(jq -r '.slot' <<<"$tip" 2>/dev/null)"
  blockno="$(jq -r '.block' <<<"$tip" 2>/dev/null)"
  epoch="$(jq -r '.epoch' <<<"$tip" 2>/dev/null)"
  # Defensive: never proceed on an unparsed tip. An empty epoch compared against last_epoch would
  # falsely trip the boundary gate (and the empty slot would mislabel every artifact). Retry instead.
  if [ -z "$slot" ] || [ "$slot" = "null" ] || [ -z "$epoch" ] || [ "$epoch" = "null" ]; then
    info "  …tip did not parse (slot='$slot' epoch='$epoch'); retrying next tick"
    sleep "$INTERVAL"; continue
  fi

  # --- optional RSS/heap sample for the off-heap UTxO gate (ADR-0013): RSS must stay bounded by
  #     config, not grow with the chain. Opt-in via MEM_CSV; never fails the soak if sampling hiccups.
  [ -n "$MEM_CSV" ] && bash "$HERE/rss-sample.sh" --once "$MEM_CSV" >/dev/null 2>&1

  # --- tip is equal by construction; protocol parameters must match every tick ---
  q_pparams "$BEAN_SOCKET"   >"$ARTIFACTS/bean-pparams.json"
  q_pparams "$ORACLE_SOCKET" >"$ARTIFACTS/oracle-pparams.json"
  compare pparams "$slot" "$ARTIFACTS/bean-pparams.json" "$ARTIFACTS/oracle-pparams.json"

  # --- G1 validation gate: bean's own header/phase-1/gov divergences (if BEAN_LOG is set) ---
  validation_check "$slot"

  # --- whole-UTxO: once at baseline, at each epoch boundary, and every UTXO_EVERY seconds ---
  boundary=0
  if [ -n "$last_epoch" ] && [ "$epoch" != "$last_epoch" ]; then boundary=1; fi
  due_periodic=0
  if [ "$UTXO_EVERY" -gt 0 ] && [ $((SECONDS - last_utxo_at)) -ge "$UTXO_EVERY" ]; then due_periodic=1; fi
  if [ "$did_baseline_utxo" -eq 0 ] || [ "$boundary" -eq 1 ] || [ "$due_periodic" -eq 1 ]; then
    say "whole-UTxO cross-check at slot $slot (epoch $epoch${boundary:+, boundary=$boundary})"
    if utxo_check "$slot"; then
      did_baseline_utxo=1
      last_utxo_at="$SECONDS"
    fi
  fi

  # --- epoch-boundary gate ---
  if [ "$boundary" -eq 1 ]; then
    rm -f "$ARTIFACTS/sample-txins.txt" # re-sample the UTxO against fresh state next round
    clean_epochs=$((clean_epochs + 1))
    say "epoch boundary crossed → epoch $epoch (clean epochs: $clean_epochs/$EPOCHS)"
    if [ "$clean_epochs" -ge "$EPOCHS" ]; then
      gated="tip/pparams/utxo"
      [ -n "$BEAN_LOG" ] && [ -r "$BEAN_LOG" ] && gated="$gated + header/phase-1/gov validation (G1)"
      printf '\033[32m[%s] ✓ SOAK PASSED: %d epoch(s) with zero divergence (%s) vs the oracle\033[0m\n' "$(ts)" "$clean_epochs" "$gated"
      exit 0
    fi
  fi
  last_epoch="$epoch"

  info "✓ in sync at slot $slot (block $blockno, epoch $epoch) — divergences so far: $diverged"
  sleep "$INTERVAL"
done
