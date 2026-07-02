#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License").
#
# scan-capture.sh — RECORD a real cardanoscan.io / node response into a golden fixture, so the
# deterministic synthetic golden corpus (ScanGoldenVectorsTest) can be complemented later with
# real-oracle vectors. This is the recording counterpart to `make scan-diff` (which compares live)
# and to the hand-authored synthetic fixtures under bean-index/src/test/resources/scan-golden/.
#
# WHY A SEPARATE DIRECTORY. The CI golden test (ScanGoldenVectorsTest) rebuilds each fixture's input
# through ScanGoldenScenario (synthetic records only) and asserts partial, stub-masked equality — it
# is deterministic and network-free. A real-oracle capture cannot be rebuilt from a synthetic input,
# so it is written under scan-golden/oracle/ (which the CI loader deliberately ignores — it lists
# only *.json files directly in scan-golden/). A future live-comparison harness can consume these.
#
# WHAT IT WRITES. A fixture JSON with:
#   name, entity, provenance ("real-oracle" when an oracle key is set, else "bean-live"),
#   capturedAt, selector, beanBase / oracleBase, stubPrefix, the live /_meta/stubs snapshot, and
#   `expected` = the oracle response (or bean's own response when no oracle key is available).
# The format mirrors the synthetic fixtures (name/entity/provenance/expected) so a later harness can
# treat both uniformly; see lode/research/indexer/scan-golden-vectors.md.
#
# NO APIKEY HERE. cardanoscan's REST API needs an apiKey (SCAN_ORACLE_KEY). Unset ⇒ the oracle leg
# is skipped and the capture records bean's OWN live response (provenance "bean-live"), which is
# still a useful regression snapshot. Set SCAN_ORACLE_KEY (+ SCAN_ORACLE_BASE) to capture the real
# cardanoscan response.
#
# Usage:
#   scripts/scan-capture.sh <entity> <selector> [name]
#   make scan-capture ENTITY=pool SELECTOR=pool1xyz...           # bean-live capture
#   SCAN_ORACLE_KEY=<apiKey> make scan-capture ENTITY=pool SELECTOR=pool1xyz...   # + cardanoscan
#
#   <entity>    one of: block transaction pool asset account govAction drep networkParams
#               networkState epoch
#   <selector>  the entity id (block hash, tx hash, pool id, assetId, reward address, action id,
#               drep id, or epoch number); ignored for networkParams / networkState
#   [name]      fixture base name (default: "<entity>-<short-selector>")
#
# Env:
#   BEAN_BASE          bean CardanoscanHttpServer base (default http://127.0.0.1:1444)
#   SCAN_ORACLE_BASE   cardanoscan REST base (default https://api.cardanoscan.io)
#   SCAN_ORACLE_KEY    cardanoscan apiKey; UNSET ⇒ oracle skipped, bean-live capture only
#   OUT_DIR            output directory (default bean-index/src/test/resources/scan-golden/oracle)
#   TIMEOUT            per-request curl timeout, seconds (default 20)
#
# Exit: 0 = a fixture was written; 2 = usage / missing tool / unreachable bean.
set -euo pipefail

C_RST=$'\033[0m'; C_B=$'\033[1m'; C_GRN=$'\033[32m'; C_RED=$'\033[31m'; C_DIM=$'\033[2m'
die() { echo "${C_RED}scan-capture: $*${C_RST}" >&2; exit 2; }

command -v curl >/dev/null 2>&1 || die "curl not on PATH (run via 'make scan-capture')"
command -v jq   >/dev/null 2>&1 || die "jq not on PATH (run via 'make scan-capture')"

ENTITY="${1:-}"
SELECTOR="${2:-}"
NAME="${3:-}"
[ -n "$ENTITY" ] || die "usage: scan-capture.sh <entity> <selector> [name]"

BEAN_BASE="${BEAN_BASE:-http://127.0.0.1:1444}"; BEAN_BASE="${BEAN_BASE%/}"
SCAN_ORACLE_BASE="${SCAN_ORACLE_BASE:-https://api.cardanoscan.io}"; SCAN_ORACLE_BASE="${SCAN_ORACLE_BASE%/}"
SCAN_ORACLE_KEY="${SCAN_ORACLE_KEY:-}"
OUT_DIR="${OUT_DIR:-bean-index/src/test/resources/scan-golden/oracle}"
TIMEOUT="${TIMEOUT:-20}"

# entity → bean relative route + stub-registry prefix. The oracle route defaults to bean's own; for
# entities where cardanoscan differs (pool detail = /api/v1/pool/stats) set SCAN_ORACLE_PATH.
bean_path() {
  case "$1" in
    block)         echo "/api/v1/block?blockHash=$SELECTOR" ;;
    transaction)   echo "/api/v1/transaction?hash=$SELECTOR" ;;
    pool)          echo "/api/v1/pool?poolId=$SELECTOR" ;;
    asset)         echo "/api/v1/asset?assetId=$SELECTOR" ;;
    account)       echo "/api/v1/rewardAccount?rewardAddress=$SELECTOR" ;;
    govAction)     echo "/api/v1/governance/action?actionId=$SELECTOR" ;;
    drep)          echo "/api/v1/governance/dRep?dRepId=$SELECTOR" ;;
    networkParams) echo "/api/v1/network/protocolParams" ;;
    networkState)  echo "/api/v1/network/state" ;;
    epoch)         echo "/api/v1/epoch?epoch=$SELECTOR" ;;
    *) die "unknown entity '$1' (block|transaction|pool|asset|account|govAction|drep|networkParams|networkState|epoch)" ;;
  esac
}

stub_prefix() {
  case "$1" in
    account) echo "rewardAccount" ;;
    govAction|drep) echo "governance" ;;
    networkParams) echo "network.protocolParams" ;;
    networkState) echo "network" ;;
    *) echo "$1" ;;
  esac
}

# http_get <base> <path> [apiKey] — echoes body then a final line with the HTTP status.
http_get() {
  local base="$1" path="$2" key="${3:-}"
  local -a hdr=()
  [ -n "$key" ] && hdr=(-H "apiKey: $key")
  curl -sS --connect-timeout "$TIMEOUT" --max-time "$TIMEOUT" \
       -w $'\n%{http_code}' "${hdr[@]}" "$base$path" 2>/dev/null || printf '\n000'
}

BPATH="$(bean_path "$ENTITY")"
PREFIX="$(stub_prefix "$ENTITY")"
OPATH="${SCAN_ORACLE_PATH:-$BPATH}"

echo "${C_B}📸 scan-capture${C_RST} — recording a golden fixture for ${C_B}$ENTITY${C_RST}"
echo "  bean:   $BEAN_BASE$BPATH"

# The live stub registry (also proves bean is up) — recorded so the fixture documents the mask set
# at capture time.
_r="$(http_get "$BEAN_BASE" "/api/v1/_meta/stubs")"
_c="${_r##*$'\n'}"; STUBS="${_r%$'\n'*}"
[ "$_c" = 200 ] || die "GET $BEAN_BASE/api/v1/_meta/stubs → HTTP $_c — is the CardanoscanHttpServer running? (make index-serve)"

# bean's own live response for this entity.
_r="$(http_get "$BEAN_BASE" "$BPATH")"
BCODE="${_r##*$'\n'}"; BEAN_BODY="${_r%$'\n'*}"
[ "$BCODE" = 200 ] || die "bean returned HTTP $BCODE for $BPATH (entity absent on this index?)"
jq -e 'type == "object"' >/dev/null 2>&1 <<<"$BEAN_BODY" || die "bean response is not a JSON object"

PROVENANCE="bean-live"
EXPECTED="$BEAN_BODY"
ORACLE_BASE_JSON="null"
if [ -n "$SCAN_ORACLE_KEY" ]; then
  echo "  oracle: $SCAN_ORACLE_BASE$OPATH ${C_DIM}(apiKey set)${C_RST}"
  _r="$(http_get "$SCAN_ORACLE_BASE" "$OPATH" "$SCAN_ORACLE_KEY")"
  OCODE="${_r##*$'\n'}"; ORACLE_BODY="${_r%$'\n'*}"
  if [ "$OCODE" = 200 ] && jq -e 'type == "object"' >/dev/null 2>&1 <<<"$ORACLE_BODY"; then
    PROVENANCE="real-oracle"
    EXPECTED="$ORACLE_BODY"
    ORACLE_BASE_JSON="$(jq -Rn --arg b "$SCAN_ORACLE_BASE" '$b')"
  else
    echo "  ${C_RED}✗ oracle HTTP $OCODE / non-object — falling back to a bean-live capture${C_RST}" >&2
  fi
else
  echo "  ${C_DIM}(oracle skipped — SCAN_ORACLE_KEY unset; recording bean's live response)${C_RST}"
fi

[ -n "$NAME" ] || NAME="$ENTITY-$(printf '%s' "${SELECTOR:-latest}" | tr -c 'A-Za-z0-9' '-' | cut -c1-24)"
mkdir -p "$OUT_DIR"
OUT="$OUT_DIR/$NAME.json"

# Assemble the fixture with jq so the captured JSON is embedded verbatim + well-formed.
jq -n \
  --arg name "$NAME" \
  --arg entity "$ENTITY" \
  --arg provenance "$PROVENANCE" \
  --arg capturedAt "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
  --arg selector "$SELECTOR" \
  --arg beanBase "$BEAN_BASE" \
  --argjson oracleBase "$ORACLE_BASE_JSON" \
  --arg stubPrefix "$PREFIX" \
  --argjson stubs "$STUBS" \
  --argjson expected "$EXPECTED" \
  '{name:$name, entity:$entity, provenance:$provenance, capturedAt:$capturedAt,
    note:"Recorded by scripts/scan-capture.sh; NOT consumed by the deterministic ScanGoldenVectorsTest (a future live-comparison harness reads these). Partial + stub-masked by the same rules.",
    input:{selector:$selector}, beanBase:$beanBase, oracleBase:$oracleBase,
    stubPrefix:$stubPrefix, capturedStubs:($stubs|keys), expected:$expected}' \
  >"$OUT"

echo "  ${C_GRN}✓${C_RST} wrote ${C_B}$OUT${C_RST} (provenance: $PROVENANCE, $(jq -r '.expected|keys|length' "$OUT") expected keys)"
