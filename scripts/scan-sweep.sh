#!/usr/bin/env bash
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License").
#
# scan-sweep.sh — a PROBABILISTIC, broad-sample differential of bean's cardanoscan-compat surface.
#
# Where `scan-diff.sh` hand-picks ~4 entities and diffs them once, this SAMPLES a large, diverse set
# of LIVE entities across eras + feature combos and diffs each against a cardanoscan / node oracle on
# the NON-stubbed fields, reporting a pass-rate + a bounded list of divergences (candidate golden
# cases / bug reports). It is the `make onchain-diff SAMPLE=N` of the cardanoscan surface: an opt-in
# soak (a running bean + the network + an apiKey), NOT a CI gate.
#
# SAMPLING STRATEGY (a walk that fans out across entity kinds, eras and feature combos):
#   1. discover the chain tip height from bean's /api/v1/block/latest (.blockHeight);
#   2. pick SWEEP_BLOCKS heights — RANDOM below the tip (reproducible via SWEEP_SEED) or, when
#      SWEEP_STRIDE is set, every-Kth height down from the tip (a deterministic even spread);
#   3. GET each block (an entity) and, from its body, harvest referenced entities:
#        - up to SWEEP_TX_PER_BLOCK of its transactions (.transactions[] tx hashes),
#        - its slot-leader pool (.slotLeader),
#      and from each sampled transaction:
#        - assets (mint[] + every output/input token: policyId‖assetName),
#        - reward accounts (withdrawals[].rewardAddress);
#   4. top the pool sample up from /api/v1/pool/list.
#   Random heights land in every era the chain has crossed (Byron→Conway) and pull whatever feature
#   combos those blocks carry (mint / certs / withdrawals / scripts) — a diverse corpus by construction.
#
# STUB-MASK REUSE (shared with scan-diff.sh): the exclusion set is read LIVE, once, from bean's own
# honest registry at /api/v1/_meta/stubs (backed by ScanStubs) — a field bean deliberately null-stubs
# is NEVER scored as a divergence, and UN-stubbing a field (removing its key + serving it) auto-enables
# that field's check with no edit here. The registry key is "<resource>.<field>"; the per-resource
# top-level exclusion set is computed exactly as scan-diff.sh's stub_top_fields does.
#
# SCAN_ORACLE_KEY / SCAN_ORACLE_BASE contract (identical to scan-diff.sh): the cardanoscan REST API
# needs an apiKey. When SCAN_ORACLE_KEY is UNSET the LIVE ORACLE IS SKIPPED and the sweep runs in
# SELF-CHECK-ONLY mode — it validates bean's OWN shape over the whole sample (every sampled entity
# route serves a JSON object carrying its identity field, and its stub contract holds). Set
# SCAN_ORACLE_KEY (+ SCAN_ORACLE_BASE) to additionally diff each sampled entity against cardanoscan.
#
# DIVERGENCE REPORT FORMAT: a final line `sampled=N matched=M pass-rate=X%` per entity kind and in
# total, then up to SWEEP_MAX_DIVERGENCES rows `<kind> <selector> · <field>: bean=<..> oracle=<..>`.
# With SWEEP_EMIT_GOLDEN=1 (default in oracle mode) each DIVERGING entity is also written as a
# candidate golden fixture under scan-golden/oracle/ (the SAME name/entity/provenance/expected format
# as scan-capture.sh, provenance "oracle-divergence"), so a divergence becomes a ready bug artifact /
# future golden vector. The CI ScanGoldenVectorsTest ignores scan-golden/oracle/ by design.
#
# Only IDENTICALLY-NAMED, non-stubbed, scalar top-level fields are value-compared, and any oracle
# non-stubbed top-level field bean lacks is a structural divergence — the same low-false-positive
# rule scan-diff.sh uses (cardanoscan↔bean field-NAME mapping is out of scope; a real-apiKey run
# refines it). Nested objects/arrays are not value-diffed.
#
# Usage:
#   scripts/scan-sweep.sh [BEAN_BASE]
#   make scan-sweep                                  # self-check only (oracle skipped)
#   SCAN_ORACLE_KEY=<apiKey> make scan-sweep         # + live cardanoscan differential
#   SWEEP_BLOCKS=50 SWEEP_STRIDE=1000 make scan-sweep
#
# Env (sampling — all optional):
#   SWEEP_BLOCKS        blocks to sample (default 20)
#   SWEEP_TX_PER_BLOCK  transactions sampled per block (default 3)
#   SWEEP_POOLS         pools sampled from /api/v1/pool/list (default 5)
#   SWEEP_ASSETS        distinct assets to sample from the harvested set (default 10)
#   SWEEP_ACCOUNTS      distinct reward accounts to sample (default 10)
#   SWEEP_STRIDE        every-Kth height down from the tip instead of random (unset ⇒ random)
#   SWEEP_MIN_HEIGHT    lowest height to sample (default 1)
#   SWEEP_SEED          RNG seed for reproducible random heights (default: epoch seconds)
#   SWEEP_MAX_DIVERGENCES  cap on reported / captured divergences (default 20)
#   SWEEP_EMIT_GOLDEN   1 ⇒ write diverging entities as candidate goldens (default: 1 in oracle mode)
#   OUT_DIR             candidate-golden output dir (default bean-index/src/test/resources/scan-golden/oracle)
# Env (oracle / transport — shared with scan-diff.sh):
#   BEAN_BASE           bean CardanoscanHttpServer base (default http://127.0.0.1:1444; also $1)
#   SCAN_ORACLE_BASE    cardanoscan REST base (default https://preview.cardanoscan.io)
#   SCAN_ORACLE_KEY     cardanoscan apiKey; UNSET ⇒ self-check only
#   SCAN_ORACLE_POOL_PATH_TMPL  oracle pool-detail path template ('%s' = poolId; default /api/v1/pool/stats?poolId=%s)
#   TIMEOUT             per-request curl timeout, seconds (default 20)
#
# Exit: 0 = the sweep completed and every diffed entity agreed on its non-stubbed fields (or, in
#       self-check mode, every sampled entity served its valid shape); 1 = at least one divergence /
#       shape failure (details above); 2 = usage / missing tool / bean unreachable.
set -euo pipefail

BEAN_BASE="${1:-${BEAN_BASE:-http://127.0.0.1:1444}}"; BEAN_BASE="${BEAN_BASE%/}"
SCAN_ORACLE_BASE="${SCAN_ORACLE_BASE:-https://preview.cardanoscan.io}"; SCAN_ORACLE_BASE="${SCAN_ORACLE_BASE%/}"
SCAN_ORACLE_KEY="${SCAN_ORACLE_KEY:-}"
TIMEOUT="${TIMEOUT:-20}"

SWEEP_BLOCKS="${SWEEP_BLOCKS:-20}"
SWEEP_TX_PER_BLOCK="${SWEEP_TX_PER_BLOCK:-3}"
SWEEP_POOLS="${SWEEP_POOLS:-5}"
SWEEP_ASSETS="${SWEEP_ASSETS:-10}"
SWEEP_ACCOUNTS="${SWEEP_ACCOUNTS:-10}"
SWEEP_STRIDE="${SWEEP_STRIDE:-}"
SWEEP_MIN_HEIGHT="${SWEEP_MIN_HEIGHT:-1}"
SWEEP_SEED="${SWEEP_SEED:-$(date +%s)}"
SWEEP_MAX_DIVERGENCES="${SWEEP_MAX_DIVERGENCES:-20}"
OUT_DIR="${OUT_DIR:-bean-index/src/test/resources/scan-golden/oracle}"
SCAN_ORACLE_POOL_PATH_TMPL="${SCAN_ORACLE_POOL_PATH_TMPL:-/api/v1/pool/stats?poolId=%s}"

C_RST=$'\033[0m'; C_B=$'\033[1m'; C_GRN=$'\033[32m'; C_RED=$'\033[31m'; C_DIM=$'\033[2m'; C_YEL=$'\033[33m'

die() { echo "${C_RED}scan-sweep: $*${C_RST}" >&2; exit 2; }

command -v curl >/dev/null 2>&1 || die "curl not on PATH (run via 'make scan-sweep' for the nix dev shell)"
command -v jq   >/dev/null 2>&1 || die "jq not on PATH (run via 'make scan-sweep' for the nix dev shell)"
command -v awk  >/dev/null 2>&1 || die "awk not on PATH"

ORACLE=0
[ -n "$SCAN_ORACLE_KEY" ] && ORACLE=1
# Candidate-golden capture defaults ON when an oracle is diffed, OFF in self-check mode (no oracle
# body to record) — overridable with SWEEP_EMIT_GOLDEN.
SWEEP_EMIT_GOLDEN="${SWEEP_EMIT_GOLDEN:-$ORACLE}"

# ---- HTTP + JSON helpers (shared verbatim with scan-diff.sh) ------------------------------------

# http_get <base> <relpath> [apiKey] — echoes the body, then a final line with the HTTP status code.
# curl's own failures (DNS, connect, timeout) surface as a non-200 synthetic "000".
http_get() {
  local base="$1" path="$2" key="${3:-}"
  local -a hdr=()
  [ -n "$key" ] && hdr=(-H "apiKey: $key")
  curl -sS --connect-timeout "$TIMEOUT" --max-time "$TIMEOUT" \
       -w $'\n%{http_code}' "${hdr[@]}" "$base$path" 2>/dev/null || printf '\n000'
}

# Membership test in a newline-separated list (exact, fixed-string).
in_list() { grep -qxF -- "$1" <<<"$2"; }

# Stub registry (global, fetched once). Keys are "<resource>.<field-path>".
STUBS_JSON=""
# Top-level stubbed field names for a resource (remainder has no further dot) — the diff exclusion
# set. Identical to scan-diff.sh's stub_top_fields.
stub_top_fields() { jq -r --arg r "$1" \
  'keys[] | select(startswith($r + ".")) | ltrimstr($r + ".") | select(contains(".") | not)' \
  <<<"$STUBS_JSON"; }

# Per-resource exclusion set, cached (recomputing per entity would re-fork jq needlessly).
declare -A EXCL_CACHE=()
excl_for() {
  local r="$1"
  if [ -z "${EXCL_CACHE[$r]+x}" ]; then EXCL_CACHE[$r]="$(stub_top_fields "$r")"; fi
  printf '%s' "${EXCL_CACHE[$r]}"
}

# ---- Tally + divergence bookkeeping ------------------------------------------------------------

declare -A SAMPLED=() MATCHED=() SKIPPED=()   # per-resource counters
DIVERGENCES=()                                # rendered "kind selector · field: bean/oracle" rows
DIV_ENTITIES=""                               # newline set of "<res>\t<selector>" already captured
FAIL=0

# Increment the associative-array counter <arrayName>[<key>]. The arithmetic runs on a plain scalar
# (never an array subscript inside `$(( … ))`, which would mis-treat the string key arithmetically),
# and it is an assignment (not `(( … ))`) to stay safe under `set -e` when the incremented value is 0.
bump() { local -n arr="$1"; local cur="${arr[$2]:-0}"; arr[$2]=$(( cur + 1 )); }

# The identity field every served entity of a resource must carry (non-stubbed, structural) — the
# self-check shape assertion.
identity_field() {
  case "$1" in
    block)         echo "blockHeight" ;;
    transaction)   echo "hash" ;;
    pool)          echo "poolIdHex" ;;
    asset)         echo "assetId" ;;
    rewardAccount) echo "stakeCredential" ;;
    *)             echo "" ;;
  esac
}

# record_div <res> <selector> <field> <beanval> <oracleval> — append a bounded divergence row.
record_div() {
  FAIL=1
  if [ "${#DIVERGENCES[@]}" -lt "$SWEEP_MAX_DIVERGENCES" ]; then
    DIVERGENCES+=("$1 $2 · $3: bean=$4 oracle=$5")
  fi
}

# emit_golden <res> <selector> <bean-body> <oracle-body-or-empty> — write a diverging entity as a
# candidate golden fixture (scan-capture.sh format), once per entity, capped at SWEEP_MAX_DIVERGENCES.
emit_golden() {
  local res="$1" sel="$2" bean="$3" oracle="$4"
  [ "$SWEEP_EMIT_GOLDEN" = 1 ] || return 0
  local tag; tag="$(printf '%s\t%s' "$res" "$sel")"
  in_list "$tag" "$DIV_ENTITIES" && return 0
  local n_capt; n_capt="$(printf '%s' "$DIV_ENTITIES" | grep -c . || true)"
  [ "$n_capt" -lt "$SWEEP_MAX_DIVERGENCES" ] || return 0
  DIV_ENTITIES="${DIV_ENTITIES:+$DIV_ENTITIES$'\n'}$tag"
  mkdir -p "$OUT_DIR"
  local name; name="$res-$(printf '%s' "$sel" | tr -c 'A-Za-z0-9' '-' | cut -c1-24)-div"
  local expected="$bean" provenance="bean-live" obase="null"
  if [ -n "$oracle" ]; then expected="$oracle"; provenance="oracle-divergence"; obase="$(jq -Rn --arg b "$SCAN_ORACLE_BASE" '$b')"; fi
  jq -n \
    --arg name "$name" --arg entity "$res" --arg provenance "$provenance" \
    --arg capturedAt "$(date -u +%Y-%m-%dT%H:%M:%SZ)" --arg selector "$sel" \
    --arg beanBase "$BEAN_BASE" --argjson oracleBase "$obase" --arg stubPrefix "$res" \
    --argjson stubs "$STUBS_JSON" --argjson bean "$bean" --argjson expected "$expected" \
    '{name:$name, entity:$entity, provenance:$provenance, capturedAt:$capturedAt,
      note:"Recorded by scripts/scan-sweep.sh on a non-stubbed field divergence; a candidate golden vector / bug report. NOT consumed by the deterministic ScanGoldenVectorsTest.",
      input:{selector:$selector}, beanBase:$beanBase, oracleBase:$oracleBase,
      stubPrefix:$stubPrefix, capturedStubs:($stubs|keys), bean:$bean, expected:$expected}' \
    >"$OUT_DIR/$name.json" 2>/dev/null || true
}

# ---- The per-entity differential ----------------------------------------------------------------

# check_entity <res> <bean-relpath> <oracle-relpath> <selector-label>
# Fetches bean, applies the skip rules, asserts the identity shape, and — in oracle mode — diffs the
# non-stubbed scalar fields against the oracle. Updates the tallies + divergence list.
check_entity() {
  local res="$1" bean_path="$2" oracle_path="$3" sel="$4"
  local resp code body
  resp="$(http_get "$BEAN_BASE" "$bean_path")"
  code="${resp##*$'\n'}"; body="${resp%$'\n'*}"
  case "$code" in
    200) ;;
    404|503) bump SKIPPED "$res"; return ;;   # entity vanished mid-sweep / projection not wired
    *)       bump SKIPPED "$res"; record_div "$res" "$sel" "<http>" "$code" "-"; return ;;
  esac
  [ "$(jq -r 'type' <<<"$body" 2>/dev/null)" = object ] || { bump SKIPPED "$res"; record_div "$res" "$sel" "<shape>" "not-object" "-"; return; }
  # Non-Conway (Byron/EBB) bodies decode partially — bean flags them; skip field checks, they are not
  # a divergence.
  [ "$(jq -r '.decoded // empty' <<<"$body")" = false ] && { bump SKIPPED "$res"; return; }

  # Shape assertion: the identity field must be present (self-check verdict + oracle-mode precondition).
  local idf; idf="$(identity_field "$res")"
  if [ -n "$idf" ] && [ "$(jq -r --arg k "$idf" 'has($k)' <<<"$body")" != true ]; then
    bump SAMPLED "$res"; record_div "$res" "$sel" "$idf" "<absent>" "-"; emit_golden "$res" "$sel" "$body" ""; return
  fi

  if [ "$ORACLE" != 1 ]; then
    # Self-check-only: a served, well-shaped entity is a match.
    bump SAMPLED "$res"; bump MATCHED "$res"; return
  fi

  # Oracle leg.
  local oresp ocode obody
  oresp="$(http_get "$SCAN_ORACLE_BASE" "$oracle_path" "$SCAN_ORACLE_KEY")"
  ocode="${oresp##*$'\n'}"; obody="${oresp%$'\n'*}"
  if [ "$ocode" != 200 ] || [ "$(jq -r 'type' <<<"$obody" 2>/dev/null)" != object ]; then
    # cardanoscan doesn't serve this entity (coverage gap) — not a bean divergence; excluded from the
    # oracle-diffed denominator.
    bump SKIPPED "$res"; return
  fi

  bump SAMPLED "$res"
  local excl div=0
  excl="$(excl_for "$res")"

  # (a) oracle non-stubbed top-level field missing from bean → structural divergence.
  local k
  while IFS= read -r k; do
    [ -n "$k" ] || continue
    in_list "$k" "$excl" && continue
    if [ "$(jq -r --arg k "$k" 'has($k)' <<<"$body")" != true ]; then
      record_div "$res" "$sel" "$k" "<absent>" "$(jq -rc --arg k "$k" '.[$k]' <<<"$obody")"
      div=$((div + 1))
    fi
  done < <(jq -r 'keys_unsorted[]' <<<"$obody")

  # (b) identically-named, non-stubbed, scalar field with a differing value → value divergence.
  local bv otv otype ov
  while IFS=$'\t' read -r k bv; do
    [ -n "$k" ] || continue
    in_list "$k" "$excl" && continue
    # oracle value for the same key, only when it is itself a scalar (skip object/array schema drift).
    otv="$(jq -r --arg k "$k" '
      if (has($k)|not) then "none\t"
      else ((.[$k]|type) as $t | if ($t=="object" or $t=="array") then "obj\t" else "scalar\t" + (.[$k]|tostring) end)
      end' <<<"$obody")"
    otype="${otv%%$'\t'*}"; ov="${otv#*$'\t'}"
    [ "$otype" = scalar ] || continue
    if [ "$bv" != "$ov" ]; then
      record_div "$res" "$sel" "$k" "$bv" "$ov"
      div=$((div + 1))
    fi
  done < <(jq -r 'to_entries[] | select(.value | type as $t | $t != "object" and $t != "array") | [.key, (.value|tostring)] | @tsv' <<<"$body")

  if [ "$div" -eq 0 ]; then
    bump MATCHED "$res"
  else
    emit_golden "$res" "$sel" "$body" "$obody"
  fi
}

# ---- Preamble: stub registry (also proves bean is up) ------------------------------------------

echo "${C_B}🧹 scan-sweep${C_RST} — probabilistic broad-sample cardanoscan differential"
echo "  bean base    : $BEAN_BASE"
if [ "$ORACLE" = 1 ]; then
  echo "  oracle base  : $SCAN_ORACLE_BASE ${C_DIM}(apiKey set)${C_RST}"
else
  echo "  oracle base  : ${C_DIM}<skipped — SCAN_ORACLE_KEY unset; self-checking bean shape over the sample>${C_RST}"
fi
if [ -n "$SWEEP_STRIDE" ]; then
  echo "  sampling     : every ${SWEEP_STRIDE}th of $SWEEP_BLOCKS heights from the tip"
else
  echo "  sampling     : $SWEEP_BLOCKS random heights (seed $SWEEP_SEED, min $SWEEP_MIN_HEIGHT)"
fi
echo

_r="$(http_get "$BEAN_BASE" "/api/v1/_meta/stubs")"
_c="${_r##*$'\n'}"; STUBS_JSON="${_r%$'\n'*}"
[ "$_c" = 200 ] || die "GET $BEAN_BASE/api/v1/_meta/stubs → HTTP $_c — is the CardanoscanHttpServer running? (make index-serve)"
jq -e 'type == "object"' >/dev/null 2>&1 <<<"$STUBS_JSON" || die "the /api/v1/_meta/stubs response is not a JSON object"
echo "  ${C_GRN}✓${C_RST} stub registry: $(jq -r 'keys | length' <<<"$STUBS_JSON") null-stubbed fields"

# ---- Discover the tip + choose heights ----------------------------------------------------------

_r="$(http_get "$BEAN_BASE" "/api/v1/block/latest")"; _c="${_r##*$'\n'}"; _b="${_r%$'\n'*}"
[ "$_c" = 200 ] || die "GET /api/v1/block/latest → HTTP $_c — bean has no tip yet (still bootstrapping?)"
TIP="$(jq -r '.blockHeight // empty' <<<"$_b")"
[ -n "$TIP" ] && [ "$TIP" -ge 1 ] 2>/dev/null || die "could not read a numeric .blockHeight tip from /api/v1/block/latest"
echo "  ${C_GRN}✓${C_RST} tip height: $TIP"
echo

# Heights: stride (deterministic even spread) or random (reproducible via the seed). Deduped + sorted.
gen_heights() {
  if [ -n "$SWEEP_STRIDE" ]; then
    awk -v tip="$TIP" -v n="$SWEEP_BLOCKS" -v k="$SWEEP_STRIDE" -v lo="$SWEEP_MIN_HEIGHT" \
      'BEGIN{c=0; for(h=tip; h>=lo && c<n; h-=k){print h; c++}}'
  else
    awk -v n="$SWEEP_BLOCKS" -v lo="$SWEEP_MIN_HEIGHT" -v hi="$TIP" -v seed="$SWEEP_SEED" \
      'BEGIN{srand(seed); if(hi<lo)hi=lo; for(i=0;i<n;i++) print lo+int(rand()*(hi-lo+1))}'
  fi
}
mapfile -t HEIGHTS < <(gen_heights | sort -un)

# Harvest sets (deduped as we go).
TX_SET=""; ASSET_SET=""; ACCT_SET=""; POOL_SET=""
add_to() { local -n s="$1"; local v="$2"; [ -n "$v" ] || return 0; in_list "$v" "$s" || s="${s:+$s$'\n'}$v"; }

# ---- Walk the blocks: check each, harvest its referenced entities -------------------------------

echo "${C_B}── blocks (+ harvest) ──${C_RST}"
for h in "${HEIGHTS[@]}"; do
  check_entity block "/api/v1/block?blockHeight=$h" "/api/v1/block?blockHeight=$h" "height=$h"
  # Re-fetch the block body once to harvest referenced entities (cheap; keeps check_entity pure).
  _r="$(http_get "$BEAN_BASE" "/api/v1/block?blockHeight=$h")"; _c="${_r##*$'\n'}"; _b="${_r%$'\n'*}"
  [ "$_c" = 200 ] || continue
  # slot-leader pool.
  add_to POOL_SET "$(jq -r '.slotLeader // empty' <<<"$_b")"
  # up to SWEEP_TX_PER_BLOCK transaction hashes.
  while IFS= read -r t; do add_to TX_SET "$t"; done \
    < <(jq -r --argjson k "$SWEEP_TX_PER_BLOCK" '.transactions // [] | (if length>$k then .[0:$k] else . end)[]' <<<"$_b")
done

# Fan out over the harvested transactions, and from each harvest assets + reward accounts.
echo "${C_B}── transactions (+ harvest) ──${C_RST}"
while IFS= read -r tx; do
  [ -n "$tx" ] || continue
  check_entity transaction "/api/v1/transaction?hash=$tx" "/api/v1/transaction?hash=$tx" "hash=${tx:0:12}…"
  _r="$(http_get "$BEAN_BASE" "/api/v1/transaction?hash=$tx")"; _c="${_r##*$'\n'}"; _b="${_r%$'\n'*}"
  [ "$_c" = 200 ] || continue
  # assets: mint + every resolved token, as policyIdHex‖assetNameHex.
  while IFS= read -r a; do add_to ASSET_SET "$a"; done < <(jq -r '
    [ (.mint // [])[]?,
      (.outputs // [])[]?.value.tokens[]?,
      (.inputs // [])[]?.value.tokens[]?,
      (.referenceInputs // [])[]?.value.tokens[]?,
      (.collateral // [])[]?.value.tokens[]? ]
    | .[] | select(.policyId != null) | (.policyId + (.assetName // ""))' <<<"$_b")
  # reward accounts: withdrawal targets.
  while IFS= read -r w; do add_to ACCT_SET "$w"; done \
    < <(jq -r '(.withdrawals // [])[]? | .rewardAddress // empty' <<<"$_b")
done <<<"$TX_SET"

# Top the pool sample up from pool/list.
_r="$(http_get "$BEAN_BASE" "/api/v1/pool/list")"; _c="${_r##*$'\n'}"; _b="${_r%$'\n'*}"
if [ "$_c" = 200 ]; then
  while IFS= read -r p; do add_to POOL_SET "$p"; done \
    < <(jq -r --argjson k "$SWEEP_POOLS" 'if type=="array" then (.[0:$k][].poolId // empty) else empty end' <<<"$_b")
fi

# head_n <newline-set> <n> — first n non-empty lines.
head_n() { printf '%s\n' "$1" | grep -v '^$' | head -n "$2"; }

echo "${C_B}── pools ──${C_RST}"
while IFS= read -r p; do [ -n "$p" ] || continue
  # cardanoscan's pool DETAIL route differs from bean's; substitute the poolId into the '%s' template.
  check_entity pool "/api/v1/pool?poolId=$p" "${SCAN_ORACLE_POOL_PATH_TMPL/\%s/$p}" "$p"
done < <(head_n "$POOL_SET" "$SWEEP_POOLS")

echo "${C_B}── assets ──${C_RST}"
while IFS= read -r a; do [ -n "$a" ] || continue
  check_entity asset "/api/v1/asset?assetId=$a" "/api/v1/asset?assetId=$a" "${a:0:16}…"
done < <(head_n "$ASSET_SET" "$SWEEP_ASSETS")

echo "${C_B}── reward accounts ──${C_RST}"
while IFS= read -r ra; do [ -n "$ra" ] || continue
  check_entity rewardAccount "/api/v1/rewardAccount?rewardAddress=$ra" "/api/v1/rewardAccount?rewardAddress=$ra" "${ra:0:16}…"
done < <(head_n "$ACCT_SET" "$SWEEP_ACCOUNTS")

# ---- Report -------------------------------------------------------------------------------------

echo
echo "${C_B}── sweep summary ──${C_RST}"
TOT_SAMPLED=0; TOT_MATCHED=0; TOT_SKIPPED=0
for res in block transaction pool asset rewardAccount; do
  cs="${SAMPLED[$res]:-0}"; cm="${MATCHED[$res]:-0}"; ck="${SKIPPED[$res]:-0}"
  TOT_SAMPLED=$((TOT_SAMPLED + cs)); TOT_MATCHED=$((TOT_MATCHED + cm)); TOT_SKIPPED=$((TOT_SKIPPED + ck))
  [ "$cs" -gt 0 ] || [ "$ck" -gt 0 ] || continue
  rate="$(awk -v m="$cm" -v s="$cs" 'BEGIN{printf (s>0)?"%.1f":"n/a", (s>0)?100*m/s:0}')"
  printf "  %-14s sampled=%-3s matched=%-3s pass-rate=%s%%  ${C_DIM}(skipped %s)${C_RST}\n" "$res" "$cs" "$cm" "$rate" "$ck"
done
RATE="$(awk -v m="$TOT_MATCHED" -v s="$TOT_SAMPLED" 'BEGIN{printf (s>0)?"%.1f":"n/a", (s>0)?100*m/s:0}')"
echo
echo "  ${C_B}sampled=$TOT_SAMPLED matched=$TOT_MATCHED pass-rate=$RATE%${C_RST} ${C_DIM}(skipped=$TOT_SKIPPED)${C_RST}"

if [ "${#DIVERGENCES[@]}" -gt 0 ]; then
  echo
  echo "  ${C_YEL}divergences (up to $SWEEP_MAX_DIVERGENCES; candidate golden cases / bug reports):${C_RST}"
  for d in "${DIVERGENCES[@]}"; do echo "    ${C_RED}✗${C_RST} $d"; done
  if [ "$SWEEP_EMIT_GOLDEN" = 1 ] && [ -n "$DIV_ENTITIES" ]; then
    echo "  ${C_DIM}↳ diverging entities written as candidate goldens under $OUT_DIR/${C_RST}"
  fi
fi

echo
if [ "$FAIL" -eq 0 ]; then
  if [ "$ORACLE" = 1 ]; then
    echo "${C_GRN}${C_B}✓ scan-sweep: every sampled entity agreed with cardanoscan on its non-stubbed fields${C_RST}"
  else
    echo "${C_GRN}${C_B}✓ scan-sweep: every sampled entity served its valid cardanoscan-compat shape (oracle skipped)${C_RST}"
  fi
else
  echo "${C_RED}${C_B}✗ scan-sweep: divergence(s) above — triage as candidate goldens / bug reports${C_RST}"
fi
exit "$FAIL"
