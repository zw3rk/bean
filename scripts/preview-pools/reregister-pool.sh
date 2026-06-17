#!/usr/bin/env bash
# Re-register ONE already-registered pool with UPDATED cost/margin + pool METADATA (so explorers like
# cardanoscan show its name/ticker). A pool re-registration is the same registration certificate
# resubmitted — the ledger treats it as an update, so there is NO new 500-ADA deposit, just a tx fee.
# Funded from WALLET, built+submitted via SOCK (a synced full node).
#
#   CLI=/tmp/cardano-tools/cardano-cli SOCK=/tmp/oracle.socket \
#   WALLET=/abs/wallet/preview \
#     scripts/preview-pools/reregister-pool.sh <pool-dir> <ticker> <metadata-json-file>
#
# DRY_RUN=1 builds+signs without submitting. COST/MARGIN/PLEDGE overridable (defaults 1020 ADA / 5% / 0).
set -euo pipefail
POOL="$1"; TICKER="$2"; METAFILE="$3"
CLI="${CLI:-/tmp/cardano-tools/cardano-cli}"
SOCK="${SOCK:-/tmp/oracle.socket}"
MAGIC="${MAGIC:-2}"
WALLET="${WALLET:-/Users/angerman/Projects/iohk/cardano-bean/wallet/preview}"
COST="${COST:-1020000000}"   # 1020 ADA (must be >= minPoolCost = 170 ADA on Preview)
MARGIN="${MARGIN:-0.05}"     # 5%
PLEDGE="${PLEDGE:-0}"
RELAY_DNS="${RELAY_DNS:-}"   # optional: preserve an existing single-host-name (DNS A/AAAA) relay
RELAY_PORT="${RELAY_PORT:-}"
META_URL="https://raw.githubusercontent.com/angerman/aux/master/${TICKER}.json"
FUNDED_ADDR="$(cat "$WALLET/payment.addr")"
POOL_ID="$(cat "$POOL/pool.id")"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT

META_HASH="$($CLI conway stake-pool metadata-hash --pool-metadata-file "$METAFILE")"

# Guard: the pool MUST already be registered — else this would be a fresh registration (deposit!).
if ! $CLI query stake-pools --testnet-magic "$MAGIC" --socket-path "$SOCK" 2>/dev/null | grep -q "$POOL_ID"; then
  echo "⚠ $TICKER ($POOL_ID) is NOT registered — refusing (would charge a deposit). Run register-pool.sh first." >&2
  exit 2
fi

# Rebuild the registration cert with the SAME params (pledge/owner/reward = self, no relays) PLUS the
# updated cost/margin and the metadata pointer.
RELAY_ARGS=()
if [ -n "$RELAY_DNS" ]; then
  RELAY_ARGS+=(--single-host-pool-relay "$RELAY_DNS" --pool-relay-port "$RELAY_PORT")
fi
$CLI conway stake-pool registration-certificate \
  --cold-verification-key-file "$POOL/cold.vkey" \
  --vrf-verification-key-file "$POOL/vrf.vkey" \
  --pool-pledge "$PLEDGE" --pool-cost "$COST" --pool-margin "$MARGIN" \
  --pool-reward-account-verification-key-file "$POOL/stake.vkey" \
  --pool-owner-stake-verification-key-file "$POOL/stake.vkey" \
  --metadata-url "$META_URL" --metadata-hash "$META_HASH" \
  "${RELAY_ARGS[@]}" \
  --testnet-magic "$MAGIC" --out-file "$TMP/rereg.cert"

# All current UTxOs at the funded address become candidate inputs (build picks + returns change).
mapfile -t TXINS < <(
  $CLI query utxo --address "$FUNDED_ADDR" --testnet-magic "$MAGIC" --socket-path "$SOCK" --output-json \
    | jq -r 'keys[]'
)
[ "${#TXINS[@]}" -gt 0 ] || { echo "no UTxO at $FUNDED_ADDR — fund it first" >&2; exit 2; }
TXIN_ARGS=(); for u in "${TXINS[@]}"; do TXIN_ARGS+=(--tx-in "$u"); done

echo "▶ $TICKER ($POOL_ID): re-register cost=$COST margin=$MARGIN url=$META_URL"
$CLI conway transaction build \
  "${TXIN_ARGS[@]}" \
  --change-address "$FUNDED_ADDR" \
  --certificate-file "$TMP/rereg.cert" \
  --witness-override 3 \
  --testnet-magic "$MAGIC" --socket-path "$SOCK" \
  --out-file "$TMP/tx.raw"

# Re-registration is witnessed by the funded payment key (fee), the pool cold key, and the owner stake key.
$CLI conway transaction sign --tx-body-file "$TMP/tx.raw" \
  --signing-key-file "$WALLET/payment.skey" \
  --signing-key-file "$POOL/cold.skey" \
  --signing-key-file "$POOL/stake.skey" \
  --testnet-magic "$MAGIC" --out-file "$TMP/tx.signed"

TXID="$($CLI conway transaction txid --tx-file "$TMP/tx.signed" | grep -oE '[0-9a-f]{64}' | head -1)"
if [ "${DRY_RUN:-0}" = "1" ]; then
  echo "✓ DRY_RUN: $TICKER built+signed OK (NOT submitted) — txid would be $TXID"
  echo "  fee/outputs:"; $CLI debug transaction view --tx-file "$TMP/tx.signed" 2>/dev/null | jq '{fee, outputs:[.outputs[].amount.lovelace]}' 2>/dev/null || true
  exit 0
fi
$CLI conway transaction submit --tx-file "$TMP/tx.signed" --testnet-magic "$MAGIC" --socket-path "$SOCK"
echo "✓ submitted $TICKER re-registration: txid $TXID"
echo "$TXID" >"$TMP/.txid"  # ephemeral; caller may capture stdout

# Wait for the change output to appear at the funded address (so the next pool's build sees fresh UTxO).
for i in $(seq 1 60); do
  if $CLI query utxo --address "$FUNDED_ADDR" --testnet-magic "$MAGIC" --socket-path "$SOCK" --output-json 2>/dev/null \
       | jq -e --arg t "$TXID" 'keys[]|select(startswith($t))' >/dev/null 2>&1; then
    echo "  confirmed on-chain"; exit 0
  fi
  sleep 5
done
echo "  (submitted; not yet confirmed after 300s — check before the next dependent tx)"
