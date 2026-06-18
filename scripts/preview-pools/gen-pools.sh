#!/usr/bin/env bash
# Generate N additional Preview stake pools (BEAN2..BEAN{1+N}) so stake can be
# delegated to them — more pools ⇒ more slots bean leads ⇒ more blocks to forge
# (Q4 of the block-producer goal). Mirrors lode/runbooks/preview-spo-production.md §1–§2
# for each pool, then builds the pool-registration + stake-registration + delegation
# certs. KEY/CERT GENERATION ONLY — it is offline + free; the on-chain submission
# (funding each payment addr, submitting the registration tx with its ~pool deposit,
# and delegating stake) is the operator's step, printed at the end.
#
# Run via the nix dev shell (needs the cardano-tools cardano-cli + jq + a synced node
# socket for the KES period + deposits):
#   CLI=/tmp/cardano-tools/cardano-cli CARDANO_NODE_SOCKET_PATH=/tmp/oracle.socket \
#     nix develop -c scripts/preview-pools/gen-pools.sh
#
# Output: wallet/preview-pools/BEAN2 .. (gitignored). Point bean's multi-pool producer
# (Q3) at this dir; each subdir is a complete PoolKeys.loadFrom set.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CLI="${CLI:-/tmp/cardano-tools/cardano-cli}"
SOCK="${CARDANO_NODE_SOCKET_PATH:-/tmp/oracle.socket}"
MAGIC="${TESTNET_MAGIC:-2}"                 # Preview
COUNT="${COUNT:-9}"                         # BEAN2..BEAN10
FIRST="${FIRST:-2}"
PREFIX="${PREFIX:-BEAN}"                    # pool name prefix (e.g. JAVA for JAVA0..JAVA9)
MARGIN="${MARGIN:-0}"                       # pool margin in the registration cert (1 = 100%)
RELAY_DNS="${RELAY_DNS:-}"                  # optional single-host-name relay to register
RELAY_PORT="${RELAY_PORT:-3001}"
OUT="${OUT:-$ROOT/wallet/preview-pools}"
SLOTS_PER_KES_PERIOD=129600                 # Preview shelley-genesis

[ -x "$CLI" ] || { echo "no cardano-cli at $CLI (set CLI=...)" >&2; exit 2; }
[ -S "$SOCK" ] || { echo "no node socket at $SOCK (set CARDANO_NODE_SOCKET_PATH=...; run 'make oracle')" >&2; exit 2; }

# Live parameters: the current KES period (for the opcert) + the on-chain deposits.
SLOT=$("$CLI" query tip --testnet-magic "$MAGIC" --socket-path "$SOCK" | jq -r .slot)
KES_PERIOD=$(( SLOT / SLOTS_PER_KES_PERIOD ))
PP=$("$CLI" query protocol-parameters --testnet-magic "$MAGIC" --socket-path "$SOCK")
MIN_POOL_COST=$(jq -r '.minPoolCost // .poolCost // 170000000' <<<"$PP")
POOL_DEPOSIT=$(jq -r '.stakePoolDeposit // .poolDeposit // 500000000' <<<"$PP")
KEY_DEPOSIT=$(jq -r '.stakeAddressDeposit // .keyDeposit // 2000000' <<<"$PP")
echo "▶ slot $SLOT → KES period $KES_PERIOD ; minPoolCost=$MIN_POOL_COST poolDeposit=$POOL_DEPOSIT keyDeposit=$KEY_DEPOSIT"

for i in $(seq "$FIRST" $(( FIRST + COUNT - 1 ))); do
  NAME="${PREFIX}$i"
  KEYS="$OUT/$NAME"
  mkdir -p "$KEYS"
  echo "▶ $NAME ($KEYS)"

  # §1 cold / VRF / KES + opcert (the files PoolKeys.loadFrom reads).
  "$CLI" conway node key-gen \
    --cold-verification-key-file "$KEYS/cold.vkey" \
    --cold-signing-key-file "$KEYS/cold.skey" \
    --operational-certificate-issue-counter-file "$KEYS/opcert.counter"
  "$CLI" conway node key-gen-VRF \
    --verification-key-file "$KEYS/vrf.vkey" --signing-key-file "$KEYS/vrf.skey"
  "$CLI" conway node key-gen-KES \
    --verification-key-file "$KEYS/kes.vkey" --signing-key-file "$KEYS/kes.skey"
  "$CLI" conway node issue-op-cert \
    --kes-verification-key-file "$KEYS/kes.vkey" \
    --cold-signing-key-file "$KEYS/cold.skey" \
    --operational-certificate-issue-counter-file "$KEYS/opcert.counter" \
    --kes-period "$KES_PERIOD" --out-file "$KEYS/opcert.cert"
  "$CLI" conway stake-pool id --cold-verification-key-file "$KEYS/cold.vkey" \
    --output-bech32 --out-file "$KEYS/pool.id"

  # §2 payment + stake (owner/reward) keys + addresses.
  "$CLI" conway address key-gen \
    --verification-key-file "$KEYS/payment.vkey" --signing-key-file "$KEYS/payment.skey"
  "$CLI" conway stake-address key-gen \
    --verification-key-file "$KEYS/stake.vkey" --signing-key-file "$KEYS/stake.skey"
  "$CLI" conway address build \
    --payment-verification-key-file "$KEYS/payment.vkey" \
    --stake-verification-key-file "$KEYS/stake.vkey" \
    --testnet-magic "$MAGIC" --out-file "$KEYS/payment.addr"
  "$CLI" conway stake-address build \
    --stake-verification-key-file "$KEYS/stake.vkey" \
    --testnet-magic "$MAGIC" --out-file "$KEYS/stake.addr"

  # Certs the operator submits on-chain (no pledge; margin + optional relay from env).
  "$CLI" conway stake-address registration-certificate \
    --stake-verification-key-file "$KEYS/stake.vkey" \
    --key-reg-deposit-amt "$KEY_DEPOSIT" --out-file "$KEYS/stake-reg.cert"
  RELAY_ARGS=()
  [ -n "$RELAY_DNS" ] && RELAY_ARGS=(--single-host-pool-relay "$RELAY_DNS" --pool-relay-port "$RELAY_PORT")
  "$CLI" conway stake-pool registration-certificate \
    --cold-verification-key-file "$KEYS/cold.vkey" \
    --vrf-verification-key-file "$KEYS/vrf.vkey" \
    --pool-pledge 0 --pool-cost "$MIN_POOL_COST" --pool-margin "$MARGIN" \
    --pool-reward-account-verification-key-file "$KEYS/stake.vkey" \
    --pool-owner-stake-verification-key-file "$KEYS/stake.vkey" \
    "${RELAY_ARGS[@]}" \
    --testnet-magic "$MAGIC" --out-file "$KEYS/pool-reg.cert"
  "$CLI" conway stake-address stake-delegation-certificate \
    --stake-verification-key-file "$KEYS/stake.vkey" \
    --cold-verification-key-file "$KEYS/cold.vkey" --out-file "$KEYS/deleg.cert"

  echo "  $NAME pool id $(cat "$KEYS/pool.id")  payment $(cat "$KEYS/payment.addr")"
done

cat <<EOF

✓ Generated $COUNT pools under $OUT (BEAN$FIRST .. BEAN$(( FIRST + COUNT - 1 ))).
  Each dir is a complete PoolKeys.loadFrom set + the registration/delegation certs.

Next (on-chain — operator; needs ~$(( (POOL_DEPOSIT + KEY_DEPOSIT) / 1000000 )) ADA per pool + fees):
  1. Fund each <pool>/payment.addr from the Preview faucet (https://docs.cardano.org/cardano-testnets/tools/faucet).
  2. Per pool, build+sign+submit ONE tx carrying stake-reg.cert + pool-reg.cert + deleg.cert,
     signed by payment.skey + stake.skey + cold.skey (see preview-spo-production.md §5–§6;
     submit through bean's N2C socket or the node). This registers the pool + delegates the
     owner stake to it.
  3. Request additional stake delegation to each pool id (the more stake, the more blocks).
  4. After ~2 epochs the stake is active; point bean's --producer (Q3 multi-pool) at $OUT.
EOF
