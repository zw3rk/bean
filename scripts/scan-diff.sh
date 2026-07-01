#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License").
#
# scan-diff.sh — live differential of bean's cardanoscan-compat surface vs the real cardanoscan.io.
#
# The offline source of truth for "does bean serve cardanoscan's shape?" is the cardanoscan-parity
# unit test (the "stubbed ⇒ null" assertions driven by ScanStubs). This script is the DEPLOYED
# counterpart, in the spirit of `make pluc-diff` / `make onchain-diff`: it points at a RUNNING
# bean CardanoscanHttpServer (default http://127.0.0.1:1444) and, for a small set of live entities
# (a block, a transaction, a pool, an asset), curls bean's `/api/v1/{block,transaction,pool,asset}`
# and the cardanoscan equivalent, then diffs the NON-STUBBED top-level structural fields.
#
# Stubbed fields are EXCLUDED from the diff. The exclusion set is not hard-coded: it is read live
# from bean's own honest registry at `/api/v1/_meta/stubs` (backed by ScanStubs), so the two can
# never drift — a field bean deliberately null-stubs (deep Praos header crypto, scriptDataHash,
# tx-metadata, block timestamp, ledger epoch/reward state, …) is never counted as a mismatch.
#
# The cardanoscan REST API needs an apiKey. When SCAN_ORACLE_KEY is unset the LIVE ORACLE IS
# SKIPPED (no silent failure — it says so): the script still self-checks bean's own shape (every
# entity route serves a JSON object) and its stub contract against `/api/v1/_meta/stubs`. Set
# SCAN_ORACLE_KEY (and, if needed, SCAN_ORACLE_BASE) to additionally diff against cardanoscan.
#
# This is an opt-in dev/verification target (needs the network + a running bean), NOT a CI gate.
#
# Usage:
#   scripts/scan-diff.sh [BEAN_BASE]
#   make scan-diff                                   # self-check only (oracle skipped)
#   SCAN_ORACLE_KEY=<apiKey> make scan-diff          # + live cardanoscan differential
#
# Env:
#   BEAN_BASE           bean CardanoscanHttpServer base (default http://127.0.0.1:1444; also $1)
#   SCAN_ORACLE_BASE    cardanoscan REST base (default https://preview.cardanoscan.io; the documented
#                       REST host is https://api.cardanoscan.io — set this to match your key's network)
#   SCAN_ORACLE_KEY     cardanoscan apiKey; UNSET ⇒ the live oracle is skipped (self-check only)
#   SCAN_BLOCK_HASH / SCAN_BLOCK_HEIGHT   entity selectors; unset ⇒ discovered from bean's block/latest
#   SCAN_TX_HASH        tx id hex; unset ⇒ first tx of the discovered latest block
#   SCAN_POOL_ID        pool id (bech32 pool1… or 28-byte hex); unset ⇒ first of bean's pool/list
#   SCAN_ASSET_ID       asset id (policyIdHex+assetNameHex, or policy.name); unset ⇒ asset leg skipped
#   SCAN_ORACLE_{BLOCK,TX,POOL,ASSET}_PATH   override the oracle's relative path for that entity
#                       (default: bean's own route; e.g. cardanoscan pool detail is /api/v1/pool/stats)
#   TIMEOUT             per-request curl timeout, seconds (default 20)
#
# Exit: 0 = every checked entity's non-stubbed structural fields agree (or oracle skipped, shapes ok);
#       1 = a structural mismatch / an entity route error; 2 = usage / missing tool.
set -euo pipefail

BEAN_BASE="${1:-${BEAN_BASE:-http://127.0.0.1:1444}}"
BEAN_BASE="${BEAN_BASE%/}"
SCAN_ORACLE_BASE="${SCAN_ORACLE_BASE:-https://preview.cardanoscan.io}"
SCAN_ORACLE_BASE="${SCAN_ORACLE_BASE%/}"
SCAN_ORACLE_KEY="${SCAN_ORACLE_KEY:-}"
TIMEOUT="${TIMEOUT:-20}"

C_RST=$'\033[0m'; C_B=$'\033[1m'; C_GRN=$'\033[32m'; C_RED=$'\033[31m'; C_DIM=$'\033[2m'

die() { echo "${C_RED}scan-diff: $*${C_RST}" >&2; exit 2; }

# Fatal-for-the-run note (a real structural/route problem) — flips the exit code but keeps going so
# the report covers every entity.
FAIL=0
note_fail() { echo "  ${C_RED}✗ $*${C_RST}" >&2; FAIL=1; }

command -v curl >/dev/null 2>&1 || die "curl not on PATH (run via 'make scan-diff' for the nix dev shell)"
command -v jq   >/dev/null 2>&1 || die "jq not on PATH (run via 'make scan-diff' for the nix dev shell)"

ORACLE=0
[ -n "$SCAN_ORACLE_KEY" ] && ORACLE=1

# ---- HTTP + JSON helpers -----------------------------------------------------------------------

# http_get <base> <relpath> [apiKey] — echoes the body, then a final line with the HTTP status code.
# The `-w '\n%{http_code}'` trick keeps a multi-line JSON body intact; the caller splits on the last
# newline. curl's own failures (DNS, connect, timeout) surface as a non-200 synthetic "000".
http_get() {
  local base="$1" path="$2" key="${3:-}"
  local -a hdr=()
  [ -n "$key" ] && hdr=(-H "apiKey: $key")
  curl -sS --connect-timeout "$TIMEOUT" --max-time "$TIMEOUT" \
       -w $'\n%{http_code}' "${hdr[@]}" "$base$path" 2>/dev/null || printf '\n000'
}

# Membership test in a newline-separated list (exact, fixed-string).
in_list() { grep -qxF -- "$1" <<<"$2"; }

# Stub registry (global, fetched once). The reshaper's registry keys are "<resource>.<field-path>".
STUBS_JSON=""
# Top-level stubbed field names for a resource (remainder has no further dot) — the diff exclusion set.
stub_top_fields() { jq -r --arg r "$1" \
  'keys[] | select(startswith($r + ".")) | ltrimstr($r + ".") | select(contains(".") | not)' \
  <<<"$STUBS_JSON"; }
# Every stubbed field path for a resource (incl. nested, e.g. operationalCert.kesPeriod) — for the
# self-check's null-contract report.
stub_paths() { jq -r --arg r "$1" \
  'keys[] | select(startswith($r + ".")) | ltrimstr($r + ".")' <<<"$STUBS_JSON"; }

# ---- Per-entity check --------------------------------------------------------------------------

# check_entity <resource> <bean-relpath> <oracle-relpath>
#   resource      registry prefix: block | transaction | pool | asset
#   bean-relpath  relative path on BEAN_BASE (already includes the selector query)
#   oracle-relpath  relative path on SCAN_ORACLE_BASE (default: same as bean's)
check_entity() {
  local res="$1" bean_path="$2" oracle_path="$3"
  echo "${C_B}── $res ──${C_RST}"
  echo "  bean:   $BEAN_BASE$bean_path"

  local resp code body
  resp="$(http_get "$BEAN_BASE" "$bean_path")"
  code="${resp##*$'\n'}"; body="${resp%$'\n'*}"
  case "$code" in
    200) ;;
    503) echo "  ${C_DIM}⏭  bean 503 (projection not wired) — skipping $res${C_RST}"; return ;;
    *)   note_fail "$res: bean HTTP $code at $bean_path"; return ;;
  esac
  if [ "$(jq -r 'type' <<<"$body" 2>/dev/null)" != "object" ]; then
    note_fail "$res: bean response is not a JSON object"; return
  fi
  if [ "$(jq -r '.decoded // empty' <<<"$body")" = "false" ]; then
    echo "  ${C_DIM}⏭  bean returned a non-Conway (decoded:false) $res — skipping field checks${C_RST}"
    return
  fi

  self_check "$res" "$body"

  if [ "$ORACLE" != 1 ]; then
    echo "  ${C_DIM}(oracle skipped — SCAN_ORACLE_KEY unset)${C_RST}"
    return
  fi
  echo "  oracle: $SCAN_ORACLE_BASE$oracle_path"
  local oresp ocode obody
  oresp="$(http_get "$SCAN_ORACLE_BASE" "$oracle_path" "$SCAN_ORACLE_KEY")"
  ocode="${oresp##*$'\n'}"; obody="${oresp%$'\n'*}"
  if [ "$ocode" != 200 ]; then
    note_fail "$res: cardanoscan HTTP $ocode at $oracle_path (check SCAN_ORACLE_BASE / key / path)"
    return
  fi
  if [ "$(jq -r 'type' <<<"$obody" 2>/dev/null)" != "object" ]; then
    note_fail "$res: cardanoscan response is not a JSON object"; return
  fi
  diff_fields "$res" "$body" "$obody"
}

# self_check <resource> <bean-body> — bean's own shape: the entity is a non-empty object and its
# stub contract is reported (each registered stub field null = contract honored, non-null = the
# indexer now derives it, i.e. the registry entry is conservative). Never fatal on its own.
self_check() {
  local res="$1" body="$2" p val n_null=0 n_pop=0
  while IFS= read -r p; do
    [ -n "$p" ] || continue
    val="$(jq -c --arg p "$p" 'getpath($p | split("."))' <<<"$body")"
    if [ "$val" = "null" ]; then
      n_null=$((n_null + 1))
    else
      n_pop=$((n_pop + 1))
      echo "  ${C_DIM}ℹ $res.$p is populated (derived on this index; registry lists it stubbable)${C_RST}"
    fi
  done < <(stub_paths "$res")
  echo "  ${C_GRN}✓${C_RST} $res served — $(jq -r 'keys_unsorted | length' <<<"$body") top-level keys;" \
       "stub contract: $n_null null / $n_pop populated"
}

# diff_fields <resource> <bean-body> <scan-body> — compare the NON-STUBBED top-level field sets.
# A cardanoscan field bean does not mirror is a parity break (fatal). A bean field cardanoscan lacks
# is informational (bean deliberately enriches: poolIdHex, marginRatio, absSlot, slotLeaderHash, …).
diff_fields() {
  local res="$1" bean="$2" scan="$3"
  local excl bean_keys scan_keys k mism=0
  excl="$(stub_top_fields "$res")"
  bean_keys="$(jq -r 'keys_unsorted[]' <<<"$bean")"
  scan_keys="$(jq -r 'keys_unsorted[]' <<<"$scan")"

  while IFS= read -r k; do
    [ -n "$k" ] || continue
    in_list "$k" "$excl" && continue                 # deliberately stubbed → not a mismatch
    if ! in_list "$k" "$bean_keys"; then
      echo "  ${C_RED}✗ cardanoscan field '$k' is MISSING from bean's $res${C_RST}"
      mism=$((mism + 1))
    fi
  done <<<"$scan_keys"

  while IFS= read -r k; do
    [ -n "$k" ] || continue
    in_list "$k" "$excl" && continue
    in_list "$k" "$scan_keys" || \
      echo "  ${C_DIM}ℹ bean field '$k' has no cardanoscan counterpart (bean enrichment)${C_RST}"
  done <<<"$bean_keys"

  if [ "$mism" -gt 0 ]; then
    note_fail "$res: $mism non-stubbed cardanoscan field(s) unmirrored by bean"
  else
    echo "  ${C_GRN}✓${C_RST} $res: every non-stubbed cardanoscan field is mirrored by bean"
  fi
}

# ---- Preamble: the stub registry (also proves bean is up) --------------------------------------

echo "${C_B}🔎 scan-diff${C_RST} — bean cardanoscan-compat surface vs cardanoscan.io"
echo "  bean base    : $BEAN_BASE"
if [ "$ORACLE" = 1 ]; then
  echo "  oracle base  : $SCAN_ORACLE_BASE ${C_DIM}(apiKey set)${C_RST}"
else
  echo "  oracle base  : ${C_DIM}<skipped — SCAN_ORACLE_KEY unset; self-checking bean shape only>${C_RST}"
fi
echo

_r="$(http_get "$BEAN_BASE" "/api/v1/_meta/stubs")"
_c="${_r##*$'\n'}"; STUBS_JSON="${_r%$'\n'*}"
[ "$_c" = 200 ] || die "GET $BEAN_BASE/api/v1/_meta/stubs → HTTP $_c — is the CardanoscanHttpServer running? (make index-serve)"
jq -e 'type == "object"' >/dev/null 2>&1 <<<"$STUBS_JSON" || die "the /api/v1/_meta/stubs response is not a JSON object"
echo "  ${C_GRN}✓${C_RST} stub registry: $(jq -r 'keys | length' <<<"$STUBS_JSON") null-stubbed fields"
echo

# ---- Entity discovery (from bean when selectors are not supplied) ------------------------------

# Block selector — explicit hash/height, else the latest block's hash (and its first tx as a tx id).
BLOCK_SEL=""; DISCOVERED_TX=""
if [ -n "${SCAN_BLOCK_HASH:-}" ]; then
  BLOCK_SEL="blockHash=$SCAN_BLOCK_HASH"
elif [ -n "${SCAN_BLOCK_HEIGHT:-}" ]; then
  BLOCK_SEL="blockHeight=$SCAN_BLOCK_HEIGHT"
else
  _r="$(http_get "$BEAN_BASE" "/api/v1/block/latest")"; _c="${_r##*$'\n'}"; _b="${_r%$'\n'*}"
  if [ "$_c" = 200 ]; then
    _h="$(jq -r '.hash // empty' <<<"$_b")"
    [ -n "$_h" ] && BLOCK_SEL="blockHash=$_h"
    DISCOVERED_TX="$(jq -r '.transactions[0] // empty' <<<"$_b")"
  fi
fi

TX_HASH="${SCAN_TX_HASH:-$DISCOVERED_TX}"

# Pool id — explicit, else the first of bean's pool/list (503/absent ⇒ leg skipped below).
POOL_ID="${SCAN_POOL_ID:-}"
if [ -z "$POOL_ID" ]; then
  _r="$(http_get "$BEAN_BASE" "/api/v1/pool/list")"; _c="${_r##*$'\n'}"; _b="${_r%$'\n'*}"
  [ "$_c" = 200 ] && POOL_ID="$(jq -r 'if type=="array" then (.[0].poolId // empty) else empty end' <<<"$_b")"
fi

ASSET_ID="${SCAN_ASSET_ID:-}"

# ---- Run the checks ----------------------------------------------------------------------------

if [ -n "$BLOCK_SEL" ]; then
  check_entity "block" "/api/v1/block?$BLOCK_SEL" "${SCAN_ORACLE_BLOCK_PATH:-/api/v1/block?$BLOCK_SEL}"
else
  echo "${C_DIM}⏭  block: no selector (bean block/latest unavailable; set SCAN_BLOCK_HASH)${C_RST}"
fi

if [ -n "$TX_HASH" ]; then
  check_entity "transaction" "/api/v1/transaction?hash=$TX_HASH" \
               "${SCAN_ORACLE_TX_PATH:-/api/v1/transaction?hash=$TX_HASH}"
else
  echo "${C_DIM}⏭  transaction: none discovered (empty latest block?); set SCAN_TX_HASH${C_RST}"
fi

if [ -n "$POOL_ID" ]; then
  # cardanoscan's pool DETAIL route is /api/v1/pool/stats; bean serves it at /api/v1/pool. Override
  # SCAN_ORACLE_POOL_PATH if your cardanoscan account uses a different pool path.
  check_entity "pool" "/api/v1/pool?poolId=$POOL_ID" \
               "${SCAN_ORACLE_POOL_PATH:-/api/v1/pool/stats?poolId=$POOL_ID}"
else
  echo "${C_DIM}⏭  pool: none discovered (ledger projection off?); set SCAN_POOL_ID${C_RST}"
fi

if [ -n "$ASSET_ID" ]; then
  check_entity "asset" "/api/v1/asset?assetId=$ASSET_ID" \
               "${SCAN_ORACLE_ASSET_PATH:-/api/v1/asset?assetId=$ASSET_ID}"
else
  echo "${C_DIM}⏭  asset: set SCAN_ASSET_ID=<policyIdHex+assetNameHex> to include the asset leg${C_RST}"
fi

echo
if [ "$FAIL" -eq 0 ]; then
  if [ "$ORACLE" = 1 ]; then
    echo "${C_GRN}${C_B}✓ scan-diff: bean mirrors cardanoscan's non-stubbed fields for every checked entity${C_RST}"
  else
    echo "${C_GRN}${C_B}✓ scan-diff: bean's cardanoscan-compat shape + stub contract verified (oracle skipped)${C_RST}"
  fi
else
  echo "${C_RED}${C_B}✗ scan-diff: structural mismatch(es) above — see the ✗ lines${C_RST}"
fi
exit "$FAIL"
