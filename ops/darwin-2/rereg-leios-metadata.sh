#!/usr/bin/env bash
# Re-anchor pool METADATA (ticker) for the leios/Musashi pools, magic 164.
#
# WHY THIS EXISTS
# A Musashi respin wipes metadata_url/metadata_hash from the pool registrations, so every pool
# renders with a null ticker on explorers (nameless, unsearchable). It has happened twice:
# fixed 2026-07-16, wiped again by the w32 respin. See the respin checklist in project memory.
#
# WHAT IT DOES
# One pool-cert UPDATE per pool, carrying --metadata-url / --metadata-hash. It is an UPDATE, not a
# fresh registration: no stake-address cert and NO deposit (the pools are already registered), so
# the only cost is the tx fee (~0.5 ADA each). The pool id is preserved because the cert is rebuilt
# from the existing cold.vkey, so delegations and the committee seat are untouched.
#
# DIJKSTRA NOTE
# cardano-cli cannot QUERY a Dijkstra chain, so the input UTxO comes from bean-wallet
# (Dijkstra-native) and the cert/build-raw/sign steps run OFFLINE in the conway era; bean re-wraps
# Conway->Dijkstra on diffusion. Same path as reg-leios-pool.sh, which registered these pools.
#
# ANCHOR SAFETY
# Anchors come from ops/darwin-2/leios-pool-metadata.tsv, generated from PREVIEW's top-level
# metadata_url/metadata_hash (all nets share cold keys => identical pool ids => same metadata).
# Before building anything this script FETCHES each URL and verifies blake2b-256 of the body equals
# the recorded hash. That is not ceremony: BEAN10.json 404s and BEAN10 must use BEAN0.json — a naive
# fetch would anchor the hash of a 404 page and the ticker would silently never resolve.
#
# CHAINING
# All 19 txs spend the same wallet, so they must chain: each tx's change output (index 0) is the
# next tx's input. Submitting 19 txs against the same UTxO would land exactly one.
#
#   Usage:  rereg-leios-metadata.sh [POOL...]      (default: every pool in the TSV)
#   Env:    DRY_RUN=1 (default) build+sign+inspect, no submit.  DRY_RUN=0 to submit.
#
# GOTCHA (cost us a full batch on 2026-07-16): a tx chain submitted just before a node restart is
# DROPPED when the mempool clears and never lands. Do not restart the leios node mid-flight, and
# confirm the chain landed before assuming it is on-chain.
set -euo pipefail

BASE=/Users/angerman/bean
CLI=$HOME/cardano-tools/cardano-cli
SOCK=$BASE/leios/db/leios/node.socket
MAGIC=164
KEYS=$BASE/keys-leios
FUNDED=$KEYS/BEAN1
FUNDED_ADDR=$(cat "$FUNDED/payment.addr")
TSV="${TSV:-$(dirname "$0")/leios-pool-metadata.tsv}"
COST=170000000; MARGIN=1.0; PLEDGE=0
RELAY_DNS1=x.zw3rkpool.com; RELAY_DNS2=y.zw3rkpool.com; RELAY_PORT=3003
DRY_RUN="${DRY_RUN:-1}"
BUNDLE=$(ls -d $BASE/cardano-bean-*-darwin-arm64 2>/dev/null | head -1)
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT

JAVA=("$BUNDLE/jdk/bin/java" --enable-native-access=ALL-UNNAMED
  -Dcardano.bean.libsodium.path="$BUNDLE/lib-native/libsodium.23.dylib"
  -Dcardano.bean.libblst.path="$BUNDLE/lib-native/libblst.dylib"
  -Dcardano.bean.libsecp256k1.path="$BUNDLE/lib-native/libsecp256k1.dylib"
  -cp "$BASE/bean-wallet/lib/*" com.zw3rk.bean.wallet.App)

[ -f "$TSV" ] || { echo "missing anchor table: $TSV" >&2; exit 2; }
[ -x "$CLI" ] || { echo "missing cardano-cli: $CLI" >&2; exit 2; }

# --- select pools -------------------------------------------------------------
WANT=("$@")
POOLS=(); URLS=(); HASHES=(); TICKERS=()
while IFS=$'\t' read -r p t u h; do
  case "$p" in \#*|"") continue;; esac
  if [ ${#WANT[@]} -gt 0 ]; then
    keep=0; for w in "${WANT[@]}"; do [ "$w" = "$p" ] && keep=1; done
    [ $keep -eq 1 ] || continue
  fi
  POOLS+=("$p"); TICKERS+=("$t"); URLS+=("$u"); HASHES+=("$h")
done < "$TSV"
[ ${#POOLS[@]} -gt 0 ] || { echo "no pools selected" >&2; exit 2; }

# --- preflight: every anchor must fetch AND hash-match, or we build nothing ----
echo "== anchor preflight (${#POOLS[@]} pools) =="
bad=0
for i in "${!POOLS[@]}"; do
  f="$TMP/${POOLS[$i]}.json"
  code=$(curl -sS -o "$f" -w '%{http_code}' --max-time 20 "${URLS[$i]}" || echo 000)
  if [ "$code" != "200" ]; then
    printf '  %-7s HTTP %s  %s\n' "${POOLS[$i]}" "$code" "${URLS[$i]}"; bad=1; continue
  fi
  # blake2b-256 via BouncyCastle on the bean-wallet classpath. NOT python3 (absent on darwin-2:
  # xcode-select has no GUI session) and NOT shasum/LibreSSL (no blake2b-256). A missing hasher
  # must fail the pool, never wave it through — an unverified anchor is the whole risk here.
  got=$("$BUNDLE/jdk/bin/java" -cp "$BASE/bean-wallet/lib/*:$(dirname "$0")" \
        "$(dirname "$0")/Blake2b256.java" "$f" 2>/dev/null | grep -oE '[0-9a-f]{64}' | head -1)
  if [ "$got" != "${HASHES[$i]}" ]; then
    printf '  %-7s HASH MISMATCH\n    want %s\n    got  %s\n' "${POOLS[$i]}" "${HASHES[$i]}" "${got:-<none>}"; bad=1; continue
  fi
  printf '  %-7s ok  ticker=%-6s %s\n' "${POOLS[$i]}" "${TICKERS[$i]}" "$(basename "${URLS[$i]}")"
done
[ $bad -eq 0 ] || { echo "anchor preflight FAILED — nothing built, nothing submitted" >&2; exit 1; }

# --- input UTxO: largest at the fee wallet ------------------------------------
if [ -z "${TXIN:-}" ]; then
  U=$("${JAVA[@]}" query-utxo --socket "$SOCK" --magic "$MAGIC" --address "$FUNDED_ADDR" 2>/dev/null \
      | grep -E '#[0-9]+ ' | awk '{a=$2; gsub(/[^0-9.]/,"",a); print $1, a}' | sort -k2 -g -r | head -1)
  TXIN=$(echo "$U" | awk '{print $1}')
  BAL=$(echo "$U" | awk '{printf "%.0f", $2 * 1000000}')
fi
[ -n "${TXIN:-}" ] && [ -n "${BAL:-}" ] || { echo "no usable UTxO at $FUNDED_ADDR" >&2; exit 2; }
echo "== fee input: ${TXIN:0:16}… bal=$BAL lovelace  DRY_RUN=$DRY_RUN =="

PP=$KEYS/BEAN1/pparams.json
[ -f "$PP" ] || PP=$(ls "$KEYS"/*/pparams.json 2>/dev/null | head -1)
[ -f "$PP" ] || { echo "no pparams.json under $KEYS" >&2; exit 2; }

# --- per pool: cert -> tx -> sign -> (submit), chaining the change -------------
for i in "${!POOLS[@]}"; do
  P="${POOLS[$i]}"; POOL="$KEYS/$P"
  [ -d "$POOL" ] || { echo "  $P: no key dir, SKIP"; continue; }

  "$CLI" conway stake-pool registration-certificate \
    --cold-verification-key-file "$POOL/cold.vkey" \
    --vrf-verification-key-file "$POOL/vrf.vkey" \
    --pool-pledge "$PLEDGE" --pool-cost "$COST" --pool-margin "$MARGIN" \
    --pool-reward-account-verification-key-file "$POOL/stake.vkey" \
    --pool-owner-stake-verification-key-file "$POOL/stake.vkey" \
    --single-host-pool-relay "$RELAY_DNS1" --pool-relay-port "$RELAY_PORT" \
    --single-host-pool-relay "$RELAY_DNS2" --pool-relay-port "$RELAY_PORT" \
    --metadata-url "${URLS[$i]}" --metadata-hash "${HASHES[$i]}" \
    --testnet-magic "$MAGIC" --out-file "$TMP/pool.cert"

  "$CLI" conway transaction build-raw --tx-in "$TXIN" --tx-out "$FUNDED_ADDR+$BAL" \
    --certificate-file "$TMP/pool.cert" --fee 0 --out-file "$TMP/tx.draft"
  FEE=$("$CLI" conway transaction calculate-min-fee --tx-body-file "$TMP/tx.draft" \
    --protocol-params-file "$PP" --witness-count 3 2>/dev/null | grep -oE '[0-9]+' | head -1)
  CHANGE=$((BAL - FEE))
  [ "$CHANGE" -gt 1000000 ] || { echo "  $P: change too low (bal=$BAL fee=$FEE)" >&2; exit 2; }

  "$CLI" conway transaction build-raw --tx-in "$TXIN" --tx-out "$FUNDED_ADDR+$CHANGE" \
    --certificate-file "$TMP/pool.cert" --fee "$FEE" --out-file "$TMP/tx.raw"
  "$CLI" conway transaction sign --tx-body-file "$TMP/tx.raw" \
    --signing-key-file "$FUNDED/payment.skey" \
    --signing-key-file "$POOL/cold.skey" \
    --signing-key-file "$POOL/stake.skey" \
    --testnet-magic "$MAGIC" --out-file "$TMP/tx.signed"
  TXID=$("$CLI" conway transaction txid --tx-file "$TMP/tx.signed" | grep -oE '[0-9a-f]{64}' | head -1)

  if [ "$DRY_RUN" = "1" ]; then
    printf '  %-7s DRY  fee=%s change=%s meta=%s txid=%s\n' \
      "$P" "$FEE" "$CHANGE" "$(basename "${URLS[$i]}")" "${TXID:0:16}…"
  else
    "$CLI" conway transaction submit --tx-file "$TMP/tx.signed" \
      --testnet-magic "$MAGIC" --socket-path "$SOCK" >/dev/null
    printf '  %-7s SENT fee=%s change=%s meta=%s txid=%s\n' \
      "$P" "$FEE" "$CHANGE" "$(basename "${URLS[$i]}")" "$TXID"
  fi

  # chain: this tx's only output (index 0) funds the next pool
  TXIN="$TXID#0"; BAL="$CHANGE"
done

echo "== done (${#POOLS[@]} pools, DRY_RUN=$DRY_RUN) =="
[ "$DRY_RUN" = "1" ] && echo "   nothing was submitted; re-run with DRY_RUN=0 to send"
exit 0
