#!/usr/bin/env bash
# Register ONE BEAN pool on Preview, funded from the BEAN1 wallet. Builds (auto-balance via a full
# node, which sizes the pool+key deposits), signs (funded payment + pool cold + pool stake keys),
# submits, and prints the txid. Idempotent-ish: refuses if the pool is already registered.
#
#   SOCK=/tmp/oracle.socket WALLET=/abs/wallet/preview \
#     scripts/preview-pools/register-pool.sh wallet/preview-pools/BEAN2
#
# Submits through SOCK (default the oracle; point at bean's socket once it is running to submit
# through bean). The ~502 ADA deposit (500 pool + 2 stake-key) is refundable on de-registration.
set -euo pipefail
POOL="$1"
CLI="${CLI:-/tmp/cardano-tools/cardano-cli}"
SOCK="${SOCK:-/tmp/oracle.socket}"      # submit + build socket (a full node)
MAGIC="${MAGIC:-2}"
WALLET="${WALLET:-/Users/angerman/Projects/iohk/cardano-bean/wallet/preview}"
FUNDED_ADDR="$(cat "$WALLET/payment.addr")"
POOL_ID="$(cat "$POOL/pool.id")"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# Guard: already registered?
if $CLI query stake-pools --testnet-magic "$MAGIC" --socket-path "$SOCK" 2>/dev/null | grep -q "$POOL_ID"; then
  echo "✓ $(basename "$POOL") ($POOL_ID) is ALREADY registered — skipping"
  exit 0
fi

# All current UTxOs at the funded address become candidate inputs (build picks + returns change).
mapfile -t TXINS < <(
  $CLI query utxo --address "$FUNDED_ADDR" --testnet-magic "$MAGIC" --socket-path "$SOCK" --output-json \
    | jq -r 'keys[]'
)
[ "${#TXINS[@]}" -gt 0 ] || { echo "no UTxO at $FUNDED_ADDR — fund it first" >&2; exit 2; }
TXIN_ARGS=(); for u in "${TXINS[@]}"; do TXIN_ARGS+=(--tx-in "$u"); done

echo "▶ building $(basename "$POOL") registration ($POOL_ID) from ${#TXINS[@]} input(s)"
$CLI conway transaction build \
  "${TXIN_ARGS[@]}" \
  --change-address "$FUNDED_ADDR" \
  --certificate-file "$POOL/stake-reg.cert" \
  --certificate-file "$POOL/pool-reg.cert" \
  --certificate-file "$POOL/deleg.cert" \
  --witness-override 3 \
  --testnet-magic "$MAGIC" --socket-path "$SOCK" \
  --out-file "$TMP/tx.raw"

$CLI conway transaction sign --tx-body-file "$TMP/tx.raw" \
  --signing-key-file "$WALLET/payment.skey" \
  --signing-key-file "$POOL/cold.skey" \
  --signing-key-file "$POOL/stake.skey" \
  --testnet-magic "$MAGIC" --out-file "$TMP/tx.signed"

# txid: this cardano-cli emits {"txhash":"…"}; grab the bare 64-hex hash either way.
TXID="$($CLI conway transaction txid --tx-file "$TMP/tx.signed" | grep -oE '[0-9a-f]{64}' | head -1)"
if [ "${DRY_RUN:-0}" = "1" ]; then
  echo "✓ DRY_RUN: $(basename "$POOL") tx built + signed OK (NOT submitted) — txid would be $TXID"
  exit 0
fi
$CLI conway transaction submit --tx-file "$TMP/tx.signed" --testnet-magic "$MAGIC" --socket-path "$SOCK"
echo "✓ submitted $(basename "$POOL") pool-registration: txid $TXID"
echo "$TXID" >"$POOL/pool-reg.txid"
