---
type: Runbook
title: "Runbook — register a Preview stake pool → hand off to the forge"
jupyter:
  jupytext:
    formats: md,ipynb
    text_representation:
      extension: .md
      format_name: markdown
      format_version: '1.3'
      jupytext_version: 1.17.1
  kernelspec:
    display_name: Bash
    language: bash
    name: bash
---

# Runbook — register a Preview stake pool → hand off to the forge

This is the **executable** companion to taking cardano-bean to block production on
the public **Preview** testnet. It walks through, cell by cell (modelled on
`zw3rk/nixops/wallet.nb/`), the externally-gated SPO steps the node can't do for
itself: generate the pool keys + operational certificate, fund from the faucet,
register the stake address, register the pool, delegate stake, and finally read
the live epoch context (**η, σ, f**) to hand to the forge session.

Launch it from the notebook devshell:

```
nix develop ./lode/runbooks -c jupyter-lab     # or: make notebook
```

The Bash kernel starts in `lode/runbooks/` (the notebook's own directory); the
**first §0 cell `cd`s to the repo root** and exports `$ROOT`, so run §0 first
and every path below resolves correctly.

The Bash kernel runs each code cell as shell. **Read each markdown cell before
running the cell under it** — several steps are external (faucet) or on-chain
(tx submission) and a few span *days* (stake activation), so this is not a
run-all notebook.

### How we query & submit — through cardano-bean

The on-chain steps (§5/§6) and the η/σ reads (§8) go through **cardano-bean as the node**
(§0, `make node`): `cardano-cli … --socket-path "$CARDANO_NODE_SOCKET_PATH"` talks to bean,
which **submits + diffuses** the tx to the network. We build the registration txs with
`transaction build-raw` (the **§5/§6 build-raw cells** — manual balance, no node query),
since the funded-UTxO `query utxo`/`transaction build` is the one remaining bean increment;
`query tip` and (with a snapshot) `query protocol-parameters` come from bean directly.
**(Fallback B) Blockfrost** — §0b sets up a token + the same build-raw → submit over HTTP
if you'd rather not run the node. Key-gen (§1), addresses (§2), faucet (§3), and the
certificates are identical either way.


## What already works vs. what this sets up

**Already proven, network-agnostic (no work here):** the forge itself — KES
(Sum6, 448 B) / VRF (draft-03) / opcert / leader election / header_body / block
body — byte-exact and adopted by a stock node (the devnet M3.5 gate); following
Preview and persisting real Conway blocks (verified live 2026-06-08: handshake
v14, tip blockNo 4359719).

**What Preview production additionally needs — and what this runbook does:**

1. **Pool keys + opcert** — §1 (the exact files `PoolKeys.loadFrom` reads).
2. **Faucet ADA** — §3 (external, rate-limited).
3. **Register stake address** — §5 (on-chain; pays the key deposit).
4. **Register pool + delegate stake** — §6 (on-chain; pays the ~500 ADA pool deposit).
5. **Stake activation delay** — §7 (σ = 0 for ~2 epochs ≈ 2 days; σ = 0 never leads).
6. **Live epoch context η/σ/f** — §8 (the forge-session handoff).

Why it spans days: steps 2/3/4 are on-chain and the faucet is rate-limited; then
a pool's stake is only *active* two epochs after registration (snapshot → mark →
set), and Preview epoch ≈ 1 day. The cardano-bean side is ready; the gate is
Preview's economics and timing, not our code.


## 0. Setup — binaries, network config, the cardano-bean node socket

`cardano-cli` (vendored, cardano 10.15.1.0, Conway) builds and signs the keys and
transactions; **cardano-bean itself is the node** (`make node`) — it follows Preview,
**diffuses our mempool to the network** (N2N TxSubmission2), and serves the local
socket `cardano-cli` talks to. Bean answers **`query tip`**, **submits** (and diffuses)
transactions, and — with a loaded snapshot — **`query protocol-parameters`**. The funded
UTxO that `query utxo` / `transaction build` need is the one remaining bean increment, so
here we build the registration txs with **`transaction build-raw`** (manual balance, no
node query — §5/§6 below) and submit them through bean.

**One-time ledger bootstrap (for real pparams):** `make snapshot` (in-node Mithril
download — the certified ledger-state ancillary, no cardano-node replay), then run bean with it:
`make node SNAPSHOT=db/preview/db/ledger/<slot>` (auto-discovered if omitted). Until a snapshot is loaded bean
serves placeholder protocol parameters; `build-raw` needs none, so registration still works.

*Path B (Blockfrost) users: still run the first setup cell below (it `cd`s to the
repo root and sets `ROOT`/`CLI`/`MAGIC`/`KEYS`), then skip the node-start + tip
cells and jump to §0b.*

```bash
# Anchor at the repo root no matter where Jupyter launched the kernel (it starts
# in lode/runbooks/). git first, with a two-levels-up fallback. cwd persists
# across cells, and every path below is built from $ROOT.
cd "$(git rev-parse --show-toplevel 2>/dev/null || (cd "$PWD/../.." && pwd))"
export ROOT="$PWD"

# --- binaries on PATH (system tools first, then the vendored cardano binaries) ---
export PATH=/usr/bin:/bin:$ROOT/devnet/bin:$PATH
export CLI="cardano-cli"
export MAGIC=2                                   # Preview network magic

# --- where all the keys/certs for this pool live (this dir IS the forge handoff) ---
export KEYS="$ROOT/devnet/data/preview-pool"
mkdir -p "$KEYS"

# --- cardano-bean's Node-to-Client socket cardano-cli will talk to ---
# `make node` runs :node-app:fullNode with CWD=node-app/, so the socket lands under node-app/db/.
export CARDANO_NODE_SOCKET_PATH="$ROOT/node-app/db/preview/node.socket"

$CLI --version
echo "ROOT=$ROOT"
echo "KEYS=$KEYS"
```

Fetch (or refresh) the Preview network config. The script is idempotent —
it downloads only missing files: `config.json`, `topology.json`, the genesis
files, and the `checkpoints.json` that `config.json` references (the node refuses
to start without it).

```bash
( cd "$ROOT" && nix develop -c ./scripts/fetch-network-config.sh preview )
ls "$ROOT/config/preview/"
```

Start **cardano-bean** as the node (its own terminal, or backgrounded). It follows
Preview, diffuses our mempool to the network, and serves the socket above — `query tip`
and `submit` work as soon as it connects; pass `SNAPSHOT=…` (from `make snapshot`) for real
`query protocol-parameters`. No `syncProgress = 100` wait is needed for the build-raw →
submit path used below (it queries nothing).

```bash
nohup nix develop -c make node NETWORK=preview \
  > "$ROOT/db/preview/node.log" 2>&1 &
echo $! > "$ROOT/db/preview/node.pid"
echo "cardano-bean node pid $(cat "$ROOT/db/preview/node.pid") — tail $ROOT/db/preview/node.log"
```

Wait for full sync, then sanity-check the tip (re-run until `syncProgress` is `"100.00"`):

```bash
$CLI query tip --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" | jq .
```

## 0b. (Optional) No local node — query & submit via Blockfrost

If you'd rather not run/sync a node, Blockfrost serves the same queries and a tx
submit endpoint. On this path: **skip the node-start + tip cells in §0**, take
deposits/fee params from the cell here (not §4), use the **Blockfrost variant**
cells in §5/§6 to build → sign → submit, and read η/σ from Blockfrost in §8.
Building uses `transaction build-raw` (manual balance) because `transaction
build` needs a node. (Idioms modelled on
`zw3rk/pluc-claude-code/cabol-preprod.nb/`.)

Set a **Preview** Blockfrost token (network-specific; never commit it — `$KEYS`
lives under the gitignored `/devnet/`):

```bash
# export BLOCKFROST_PROJECT_ID=previewXXXX  before launching jupyter, or:
#   printf 'export BLOCKFROST_PROJECT_ID=previewXXXX\n' > "$KEYS/blockfrost.env"
[ -f "$KEYS/blockfrost.env" ] && . "$KEYS/blockfrost.env"
export BF_BASE="https://cardano-preview.blockfrost.io/api/v0"
if [ -z "${BLOCKFROST_PROJECT_ID:-}" ]; then
  echo "WARN: BLOCKFROST_PROJECT_ID unset — Blockfrost cells will fail."
else
  echo "token set (${#BLOCKFROST_PROJECT_ID} chars) · $BF_BASE"
fi
```

Helpers — a GET wrapper, a raw-CBOR submit (the cli signs to a *text-envelope*
JSON; Blockfrost wants the raw CBOR, so we extract `.cborHex` and `xxd -r -p`
it), and a build-raw→sign→submit that balances the fee itself. These
registration txs carry no scripts, so `fee = min_fee_a·size + min_fee_b` is
exact. Paths must be space-free.

```bash
bf() { curl -fsSL -H "project_id: $BLOCKFROST_PROJECT_ID" "$BF_BASE/$1"; }   # GET

bf_submit() {                       # $1 = a cardano-cli *.signed (text-envelope) file
  jq -r .cborHex "$1" | xxd -r -p > "$1.cbor"
  curl -fsSL -X POST "$BF_BASE/tx/submit" \
    -H "project_id: $BLOCKFROST_PROJECT_ID" -H "Content-Type: application/cbor" \
    --data-binary @"$1.cbor"; echo
}

# bsr OUT_PREFIX DEPOSIT "CERT_FLAGS" "SKEY_FLAGS" — spends $TX_IN/$TX_IN_LOVELACE,
# change back to payment.addr, two passes to size the fee, submits iff RUN_SUBMIT=1.
bsr() {
  local out="$1" dep="$2" certs="$3" skeys="$4" addr; addr="$(cat "$KEYS/payment.addr")"
  $CLI conway transaction build-raw --tx-in "$TX_IN" \
      --tx-out "$addr+$(( TX_IN_LOVELACE - dep ))" $certs --fee 0 --out-file "$out.draft"
  $CLI conway transaction sign --testnet-magic $MAGIC \
      --tx-body-file "$out.draft" $skeys --out-file "$out.draft.signed"
  local size; size=$(( $(jq -r .cborHex "$out.draft.signed" | tr -d '\n' | wc -c) / 2 ))
  local fee=$(( FEE_A * size + FEE_B + 200 ))      # +200 lovelace: fee field grows in pass 2
  $CLI conway transaction build-raw --tx-in "$TX_IN" \
      --tx-out "$addr+$(( TX_IN_LOVELACE - dep - fee ))" $certs --fee "$fee" --out-file "$out.body"
  $CLI conway transaction sign --testnet-magic $MAGIC \
      --tx-body-file "$out.body" $skeys --out-file "$out.signed"
  echo "size=${size}B fee=${fee} change=$(( TX_IN_LOVELACE - dep - fee )) → $out.signed"
  if [ "${RUN_SUBMIT:-0}" = 1 ]; then bf_submit "$out.signed";
  else echo "(RUN_SUBMIT≠1: built, not submitted — set RUN_SUBMIT=1 to send)"; fi
}
```

Deposits + fee coefficients + the epoch nonce η, straight from Blockfrost — no
node (confirm field names against docs.blockfrost.io; they are JSON strings,
which bash arithmetic coerces):

```bash
P=$(bf epochs/latest/parameters)
export FEE_A=$(jq -r .min_fee_a     <<<"$P")
export FEE_B=$(jq -r .min_fee_b     <<<"$P")
export STAKE_DEPOSIT=$(jq -r .key_deposit   <<<"$P")
export POOL_DEPOSIT=$(jq -r .pool_deposit   <<<"$P")
export MIN_POOL_COST=$(jq -r .min_pool_cost <<<"$P")
echo "fee a=$FEE_A b=$FEE_B · keyDeposit=$STAKE_DEPOSIT poolDeposit=$POOL_DEPOSIT minPoolCost=$MIN_POOL_COST"
echo "eta (epoch nonce η) = $(jq -r .nonce <<<"$P")"
```

UTxO query equivalent (replaces the node `query utxo` cells in §5/§6):

```bash
bf "addresses/$(cat "$KEYS/payment.addr")/utxos" \
  | jq -r '.[] | "\(.tx_hash)#\(.output_index)  \([.amount[]|select(.unit=="lovelace").quantity][0]) lovelace"'
```

## 1. Generate the pool keys + operational certificate

The cold key is the pool's offline identity; VRF drives leader election; KES is
the hot, evolving signing key; the operational certificate binds the current KES
key to the cold key for a KES-period window. These produce exactly the files the
forge reads via `PoolKeys.loadFrom`: **`cold.vkey`, `vrf.skey`, `vrf.vkey`,
`kes.skey`, `opcert.cert`** (same set as `devnet/data/pools-keys/pool1`).

Cold operator key + the operational-certificate issue counter:

```bash
$CLI conway node key-gen \
  --cold-verification-key-file                 "$KEYS/cold.vkey" \
  --cold-signing-key-file                      "$KEYS/cold.skey" \
  --operational-certificate-issue-counter-file "$KEYS/opcert.counter"
```

VRF key pair:

```bash
$CLI conway node key-gen-VRF \
  --verification-key-file "$KEYS/vrf.vkey" \
  --signing-key-file      "$KEYS/vrf.skey"
```

KES key pair (the hot key; rotate every ≤ `maxKESEvolutions × slotsPerKESPeriod`):

```bash
$CLI conway node key-gen-KES \
  --verification-key-file "$KEYS/kes.vkey" \
  --signing-key-file      "$KEYS/kes.skey"
```

Compute the current KES period — Preview `slotsPerKESPeriod = 129600` (from
`config/preview/shelley-genesis.json`):

```bash
SLOT=$($CLI query tip --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" | jq -r .slot)
export KES_PERIOD=$(( SLOT / 129600 ))
echo "slot $SLOT -> KES period $KES_PERIOD"
```

Issue the operational certificate for that period:

```bash
$CLI conway node issue-op-cert \
  --kes-verification-key-file                  "$KEYS/kes.vkey" \
  --cold-signing-key-file                      "$KEYS/cold.skey" \
  --operational-certificate-issue-counter-file "$KEYS/opcert.counter" \
  --kes-period                                 "$KES_PERIOD" \
  --out-file                                   "$KEYS/opcert.cert"
```

Derive the pool id (hex — the form the queries below want) and list the key set:

```bash
$CLI conway stake-pool id --cold-verification-key-file "$KEYS/cold.vkey" \
  --output-hex --out-file "$KEYS/pool.id"
$CLI conway stake-pool id --cold-verification-key-file "$KEYS/cold.vkey" \
  --output-bech32 --out-file "$KEYS/pool.id.bech32"   # Blockfrost (§0b/§8) wants this form
echo "POOL_ID=$(cat "$KEYS/pool.id")  ($(cat "$KEYS/pool.id.bech32"))"
ls -la "$KEYS"
```

## 2. Payment + stake (owner / reward) keys and addresses

The pool owner needs a payment key (to pay fees and hold the pledge) and a stake
key (the reward account + the owner stake that satisfies the pledge). The base
address combines both, so funds sent there count toward the pledge once the stake
key is delegated to the pool (§6).

```bash
$CLI conway address key-gen \
  --verification-key-file "$KEYS/payment.vkey" \
  --signing-key-file      "$KEYS/payment.skey"

$CLI conway stake-address key-gen \
  --verification-key-file "$KEYS/stake.vkey" \
  --signing-key-file      "$KEYS/stake.skey"
```

Build the base (payment+stake) address and the stake/reward address:

```bash
$CLI conway address build \
  --payment-verification-key-file "$KEYS/payment.vkey" \
  --stake-verification-key-file   "$KEYS/stake.vkey" \
  --testnet-magic $MAGIC --out-file "$KEYS/payment.addr"

$CLI conway stake-address build \
  --stake-verification-key-file "$KEYS/stake.vkey" \
  --testnet-magic $MAGIC --out-file "$KEYS/stake.addr"

echo "payment: $(cat "$KEYS/payment.addr")"
echo "stake:   $(cat "$KEYS/stake.addr")"
```

## 3. Fund the payment address from the Preview faucet

Send Preview test ADA to the base address. You need enough for the **pool deposit
(~500 ADA)** + **stake-key deposit (~2 ADA)** + your **pledge** + tx fees. The
faucet is rate-limited; request once and wait for the UTxO to appear.

Faucet: https://docs.cardano.org/cardano-testnets/tools/faucet (choose
**Preview**). Paste the address printed below.

```bash
cat "$KEYS/payment.addr"
```

Confirm the funds arrived (re-run until you see a UTxO):

```bash
$CLI query utxo --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --address "$(cat "$KEYS/payment.addr")"
```

## 4. Read the live deposits & minimum pool cost

Deposits and `minPoolCost` are **protocol parameters** (the genesis JSON has them
as `null`), so read them from the chain:

```bash
$CLI query protocol-parameters --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  > "$KEYS/pparams.json"
export STAKE_DEPOSIT=$(jq -r '.stakeAddressDeposit' "$KEYS/pparams.json")
export POOL_DEPOSIT=$(jq -r '.poolDeposit'          "$KEYS/pparams.json")
export MIN_POOL_COST=$(jq -r '.minPoolCost'         "$KEYS/pparams.json")
echo "stakeAddressDeposit=$STAKE_DEPOSIT  poolDeposit=$POOL_DEPOSIT  minPoolCost=$MIN_POOL_COST  (lovelace)"
```

## 5. Register the stake (reward) address

The reward account must exist on-chain before a pool can name it. This certificate
pays the refundable stake-key deposit.

```bash
$CLI conway stake-address registration-certificate \
  --stake-verification-key-file "$KEYS/stake.vkey" \
  --key-reg-deposit-amt         "$STAKE_DEPOSIT" \
  --out-file                    "$KEYS/stake-reg.cert"
```

Pick a UTxO to spend (copy one `TxHash#Ix` from the table), then build → sign →
submit (witnessed by the payment + stake keys):

```bash
$CLI query utxo --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --address "$(cat "$KEYS/payment.addr")"
```

```bash
export TX_IN="<txhash>#<idx>"     # <-- set from the table above
echo "$TX_IN"
```

```bash
$CLI conway transaction build \
  --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --tx-in           "$TX_IN" \
  --change-address  "$(cat "$KEYS/payment.addr")" \
  --certificate-file "$KEYS/stake-reg.cert" \
  --witness-override 2 \
  --out-file        "$KEYS/stake-reg.tx.raw"

$CLI conway transaction sign \
  --testnet-magic $MAGIC \
  --tx-body-file     "$KEYS/stake-reg.tx.raw" \
  --signing-key-file "$KEYS/payment.skey" \
  --signing-key-file "$KEYS/stake.skey" \
  --out-file         "$KEYS/stake-reg.tx.signed"

$CLI conway transaction submit --testnet-magic $MAGIC \
  --socket-path "$CARDANO_NODE_SOCKET_PATH" --tx-file "$KEYS/stake-reg.tx.signed"
```

**Blockfrost variant (no node)** — pick a UTxO, then build-raw → sign → submit
via the `bsr`/`bf_submit` helpers from §0b:

```bash
bf "addresses/$(cat "$KEYS/payment.addr")/utxos" \
  | jq -r '.[] | "\(.tx_hash)#\(.output_index)  \([.amount[]|select(.unit=="lovelace").quantity][0])"'
```

```bash
export TX_IN="<txhash>#<idx>"          # from the table above
export TX_IN_LOVELACE=<lovelace>       # the number next to it
RUN_SUBMIT=1 bsr "$KEYS/stake-reg" "$STAKE_DEPOSIT" \
  "--certificate-file $KEYS/stake-reg.cert" \
  "--signing-key-file $KEYS/payment.skey --signing-key-file $KEYS/stake.skey"
```

Confirm the stake address is registered (a few seconds after the tx is in a block):

```bash
$CLI query stake-address-info --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --address "$(cat "$KEYS/stake.addr")" | jq .
```

## 6. Register the pool and delegate the owner's stake

The registration certificate replaces the **entire** pool record (there is no
separate "update" — re-stating everything updates a pool already registered). It
must be signed by the **cold key + owner stake key + payment key**. In the same
transaction we delegate the owner's stake to the pool so the pledge is satisfied.

Set the economics — `POOL_COST` must be ≥ `minPoolCost` from §4. Relays are
optional for a test pool (add `--single-host-pool-relay <host> --pool-relay-port
<port>` per relay); metadata is optional (omit both `--metadata-url` /
`--metadata-hash` or supply both):

```bash
export POOL_PLEDGE=10000000      # 10 ADA pledge (must be ≤ stake at the base addr)
export POOL_COST="$MIN_POOL_COST"
export POOL_MARGIN=0.0
echo "pledge=$POOL_PLEDGE cost=$POOL_COST margin=$POOL_MARGIN"
```

Build the pool registration certificate:

```bash
$CLI conway stake-pool registration-certificate \
  --cold-verification-key-file                 "$KEYS/cold.vkey" \
  --vrf-verification-key-file                  "$KEYS/vrf.vkey" \
  --pool-pledge                                "$POOL_PLEDGE" \
  --pool-cost                                  "$POOL_COST" \
  --pool-margin                                "$POOL_MARGIN" \
  --pool-reward-account-verification-key-file  "$KEYS/stake.vkey" \
  --pool-owner-stake-verification-key-file     "$KEYS/stake.vkey" \
  --testnet-magic $MAGIC \
  --out-file                                   "$KEYS/pool-reg.cert"
```

Build the delegation certificate (owner stake → this pool):

```bash
$CLI conway stake-address stake-delegation-certificate \
  --stake-verification-key-file "$KEYS/stake.vkey" \
  --cold-verification-key-file  "$KEYS/cold.vkey" \
  --out-file                    "$KEYS/deleg.cert"
```

Build → sign → submit (note `--witness-override 3`; the ~500 ADA pool deposit is
paid here). Set `TX_IN` again from a current UTxO:

```bash
$CLI query utxo --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --address "$(cat "$KEYS/payment.addr")"
export TX_IN="<txhash>#<idx>"     # <-- set from the table above
```

```bash
$CLI conway transaction build \
  --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --tx-in            "$TX_IN" \
  --change-address   "$(cat "$KEYS/payment.addr")" \
  --certificate-file "$KEYS/pool-reg.cert" \
  --certificate-file "$KEYS/deleg.cert" \
  --witness-override 3 \
  --out-file         "$KEYS/pool-reg.tx.raw"

$CLI conway transaction sign \
  --testnet-magic $MAGIC \
  --tx-body-file     "$KEYS/pool-reg.tx.raw" \
  --signing-key-file "$KEYS/payment.skey" \
  --signing-key-file "$KEYS/stake.skey" \
  --signing-key-file "$KEYS/cold.skey" \
  --out-file         "$KEYS/pool-reg.tx.signed"

$CLI conway transaction submit --testnet-magic $MAGIC \
  --socket-path "$CARDANO_NODE_SOCKET_PATH" --tx-file "$KEYS/pool-reg.tx.signed"
```

**Blockfrost variant (no node)** — pick a UTxO holding **more than poolDeposit +
fee (~502 ADA)**, then build-raw → sign → submit both certs:

```bash
bf "addresses/$(cat "$KEYS/payment.addr")/utxos" \
  | jq -r '.[] | "\(.tx_hash)#\(.output_index)  \([.amount[]|select(.unit=="lovelace").quantity][0])"'
```

```bash
export TX_IN="<txhash>#<idx>"
export TX_IN_LOVELACE=<lovelace>       # must exceed poolDeposit + fee
RUN_SUBMIT=1 bsr "$KEYS/pool-reg" "$POOL_DEPOSIT" \
  "--certificate-file $KEYS/pool-reg.cert --certificate-file $KEYS/deleg.cert" \
  "--signing-key-file $KEYS/payment.skey --signing-key-file $KEYS/stake.skey --signing-key-file $KEYS/cold.skey"
```

Verify the pool is on-chain:

```bash
$CLI query pool-state --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --stake-pool-id "$(cat "$KEYS/pool.id")" | jq .
```

(Blockfrost: `bf "pools/$(cat "$KEYS/pool.id.bech32")" | jq .`)

## 7. Wait for stake activation (~2 epochs)

A pool's stake enters the leader schedule only after the snapshot pipeline
(mark → set → go): registered this epoch ⇒ active **two** epochs later. Preview
epoch ≈ 1 day, so expect **σ = 0 for ~2 days**, and `σ = 0` never leads
(`p = 1 − (1−f)^σ`). Note the current epoch and come back:

```bash
$CLI query tip --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  | jq '{epoch, slot, block}'
```

## 8. Forge handoff — η, σ, f for the forge session

Once stake is active, collect the three inputs `ForgeService` needs and the keys
directory. Hand these to the later forge session (see project memory
`preview-forge-plan`).

**σ — the pool's active relative stake** (current-epoch "set" snapshot). Inspect
`stake-snapshot.json` if the jq path returns null — the key may be the bare pool
id or prefixed:

```bash
POOL_ID=$(cat "$KEYS/pool.id")
$CLI query stake-snapshot --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --stake-pool-id "$POOL_ID" > "$KEYS/stake-snapshot.json"
jq -r --arg p "$POOL_ID" '
  (.pools[$p].stakeSet // .pools[("\($p)")].stakeSet) as $s |
  .total.stakeSet as $t |
  "pool set stake : \($s)\ntotal set stake: \($t)\nSIGMA (set)    : \(if ($t // 0) > 0 then ($s/$t) else 0 end)"
' "$KEYS/stake-snapshot.json"
```

**η — the epoch nonce** from the protocol state (the `PraosState` in the
headerState; cross-check against `lode/research/crypto/praos-nonce.md`). Inspect
the raw object if `.csNonce` is null on this node version:

```bash
$CLI query protocol-state --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  > "$KEYS/protocol-state.json"
jq -r '.csNonce // .csProtocol.praosState.honestNonce // "INSPECT protocol-state.json"' "$KEYS/protocol-state.json"
```

**Blockfrost variant (no node)** — η is the epoch `nonce`; σ is the pool's
`active_size` *directly* (this is the clean answer to the two "inspect-if-null"
cases above — needs the bech32 pool id from §1):

```bash
echo "eta (η) = $(bf epochs/latest/parameters | jq -r .nonce)"
bf "pools/$(cat "$KEYS/pool.id.bech32")" \
  | jq '{active_stake, active_size, live_stake, declared_pledge}'   # active_size = σ
```

**f — the active-slot coefficient** and clock parameters (Preview fixed values):

```bash
jq '{activeSlotsCoeff, slotLength, epochLength, systemStart}' "$ROOT/config/preview/shelley-genesis.json"
```

Optional cross-check — ask the (synced) node whether this pool leads any slots in
the current/next epoch (needs the VRF signing key + the shelley genesis):

```bash
$CLI query leadership-schedule --testnet-magic $MAGIC --socket-path "$CARDANO_NODE_SOCKET_PATH" \
  --genesis "$ROOT/config/preview/shelley-genesis.json" \
  --stake-pool-id "$(cat "$KEYS/pool.id")" \
  --vrf-signing-key-file "$KEYS/vrf.skey" \
  --current | head -20
```

Summary to hand to the forge session:

```bash
echo "=== forge handoff ==="
echo "keys dir : $KEYS   (forge reads cold.vkey, vrf.skey, vrf.vkey, kes.skey, opcert.cert)"
echo "pool id  : $(cat "$KEYS/pool.id")"
echo "f        : 0.05"
echo "eta (η)  : (from protocol-state above)"
echo "sigma (σ): (from stake-snapshot above)"
```

## 9. Cleanup

Stop the Preview node we started in §0 (skip if you ran it in its own terminal):

```bash
test -f "$ROOT/db/preview/node.pid" && kill "$(cat "$ROOT/db/preview/node.pid")" && rm -f "$ROOT/db/preview/node.pid"
echo done
```

## Notes & gotchas

- **Deposits live in protocol parameters**, not genesis (`poolDeposit`,
  `stakeAddressDeposit` are `null` in `*-genesis.json`) — §4 reads them from the
  chain.
- **KES period validity:** the opcert covers `[KES_PERIOD, KES_PERIOD +
  maxKESEvolutions)` with Preview `maxKESEvolutions = 62`, `slotsPerKESPeriod =
  129600`. If forging starts after that window, re-issue the opcert (the KES
  rotation flow) and re-hand the keys.
- **Stake activation is 2 epochs** (snapshot → mark → set); `σ = 0` until then
  and `σ = 0` never leads.
- **Pledge** must be met by stake delegated to the owner key (the §2 base address
  funds, once delegated in §6), or the pool produces blocks but earns no rewards.
- **Forge reads** `cold.vkey, vrf.skey, vrf.vkey, kes.skey, opcert.cert` from the
  keys dir (`PoolKeys.loadFrom`) — the other files (`*.skey` for payment/stake,
  `opcert.counter`) are for registration/rotation only.
- The **one new code piece** for the forge session: forge on Preview's *current
  tip* (block ≈ 4.36M) rather than the devnet's genesis successor — follow Preview
  into the `ChainDb`, then `ForgeLoop` chains onto that tip (next `block_no`,
  `prev_hash` = parent hash). Everything else is the proven, network-agnostic forge.

### No-node (Blockfrost) path — gotchas

- **Token** is **preview**-specific; a `403`/`project_id` error means it's wrong
  or unset (`BLOCKFROST_PROJECT_ID`).
- **`build` needs a node; `build-raw` doesn't** — the Blockfrost path uses `bsr`
  (two-pass `build-raw`, `fee = min_fee_a·size + min_fee_b + 200`). Raise the
  `+200` margin if you ever hit `FeeTooSmallUTxO`.
- Pick an input that **exceeds deposit + fee** (≈ 502 ADA for the pool tx):
  change below the min-UTxO → `OutputTooSmallUTxO`; a reused/spent input →
  `BadInputsUTxO`; a wrong `TX_IN_LOVELACE`/deposit → `ValueNotConservedUTxO`.
- Blockfrost runs **full ledger validation**, so its rejection is authoritative
  even when `transaction sign` produced a well-formed file.
- **Field names** used (`min_fee_a`, `min_fee_b`, `key_deposit`, `pool_deposit`,
  `min_pool_cost`, `active_size`, `nonce`) — confirm against docs.blockfrost.io;
  they are JSON strings (bash arithmetic coerces them).

Related: `lode/research/crypto/praos-nonce.md` (η),
`lode/research/consensus/header-and-forge.md` (leader check),
`lode/decisions/0004-conway-snapshot-bootstrap.md`. Reference notebooks modelled
on: `zw3rk/nixops/wallet.nb/{Pool Update,KES Rotate}.ipynb`.
