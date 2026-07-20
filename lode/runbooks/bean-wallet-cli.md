---
type: Runbook
title: bean-wallet headless CLI (send / braid / balance / pool)
date: 2026-07-20
---

# bean-wallet headless CLI — send, braid, balance, pool

The unified ops CLI over bean's own N2C stack: `send` (single payment), `braid`
(a pre-computed chain of self-payments — the load-gen shape for the forge
land-proof), `balance` (a read-only UTxO/lovelace query over one or more
addresses in a single node connection), and `pool reregister` (the proven
pool-update flow, namespaced). Closes the tooling gap that bit twice (the
Dijkstra-capable `/tmp/leios-cli` evaporated on reboot; pool registrations were
blocked on it): bean-wallet is **era-agnostic** — txs are built Conway-shaped
and a Dijkstra tip reshapes them at mempool admission, so this works on
magic-164 where a stock cardano-cli cannot (a stock `cardano-cli` errors
`"Dijkstra is not yet supported"`).

Source: `bean-wallet/src/main/java/com/zw3rk/bean/wallet/cli/`
(`WalletCliMain` dispatch, `PaymentTxBuilder` pure build+sign, `BeanNodeSession`
N2C). Exit codes: **0** ok (incl. `--dry-run`), **1** usage/build error,
**2** the node rejected a submit.

## Invocation

All through the one gradle task (run from the repo root, in the dev shell):

```sh
nix develop -c gradle :bean-wallet:cli --console=plain --offline \
  --args="<subcommand> <flags>"        # or -PcliArgs="<subcommand> <flags>"
```

`--args="--help"` lists subcommands; `--args="send --help"` etc. per-subcommand.

## Reaching a node socket (SSH unix-socket tunnel)

Same method as [leios-pool-reregistration.md](leios-pool-reregistration.md):
keys and the node socket live on `darwin-2`; forward the socket and copy the
needed **testnet** signing keys to a gitignored scratch dir (never `git add`):

```sh
ssh -f -N -L /tmp/leios.sock:/Users/angerman/bean/leios/db/leios/node.socket darwin-2
scp darwin-2:'~/bean/keys-leios/BEAN1/payment.skey' /tmp/keys/BEAN1.payment.skey
```

## send — one payment

```sh
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="send \
  --socket /tmp/leios.sock --magic 164 \
  --skey /tmp/keys/BEAN1.payment.skey \
  --from addr_test1... --to addr_test1... \
  --amount 2000000 --fee 200000 --dry-run"
```

Queries the `--from` UTxOs over N2C, selects largest-first to cover
`amount + fee`, pays `--to` at output 0 with change back to `--from` at
output 1 (omitted when exact), signs with the payment skey, prints the txid +
full tx. Drop `--dry-run` to submit. The fee is a **flat** testnet-sane
200000 lovelace by default (well above min-fee for these 1-in/2-out shapes).

Safety: the CLI refuses to sign unless the skey's vkey blake2b-224 hash equals
the `--from` address's payment credential — a wrong-key invocation fails loudly
before any bytes are signed.

## braid — chained self-payments (load-gen / land-proof)

```sh
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="braid \
  --socket /tmp/leios.sock --magic 164 \
  --skey /tmp/keys/BEAN1.payment.skey \
  --addr addr_test1... --count 4 --amount 2000000 --fee 200000"
```

Builds a chain of `--count` txs **before any submit**: tx_1 spends the largest
live UTxO at `--addr`; every tx_i pays `--amount` to self (output 1) and rolls
the remainder forward as **output 0**, which tx_{i+1} spends — each txid is
computed locally (blake2b-256 of the body), so the chain needs no confirmations
between hops. Feasibility is checked up-front
(`count * (amount + fee) + 1 ADA` chain floor); a chain that would run dry is
refused before anything is built. Submission is in chain order and **stops at
the first rejection** (exit 2) — never re-submit a braid blindly; re-query the
frontier UTxO first, since a partial chain moves it.

Verify landing on the node: watch for `⚒️ block N carried M tx(s)` in the node
log, and re-run a UTxO query — the final chain output (and the per-hop
`--amount` payments) live at `--addr`, the intermediate chain outputs spent.

## balance — read-only UTxO/lovelace query (single or many addresses)

```sh
# one address
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="balance \
  --socket /tmp/leios.sock --magic 164 \
  --addr addr_test1..."

# several addresses in one call (repeat --addr), plus the per-UTxO breakdown
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="balance \
  --socket /tmp/leios.sock --magic 164 \
  --addr addr_test1vq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7g96tj2v \
  --addr addr_test1vzyz3... \
  --utxos"

# all N leios pool addresses in one call, from a file (one bech32 per line,
# blank lines and '#' comments ignored) — the reason this verb exists
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="balance \
  --socket /tmp/leios.sock --magic 164 --addr-file /tmp/keys/leios-pool-addrs.txt"
```

Usage:

```
balance --socket <path> --magic <n>
        ( --addr <bech32> [--addr <bech32> ...] | --addr-file <path> )
        [--utxos]
```

Opens **one** node connection and queries each address's UTxOs over N2C
(`session.utxosAt`, same query `send`/`braid` use). Prints one line per
address (`addr <bech32>: <N> UTxO(s), total <ADA>`), optionally the UTxOs
themselves under `--utxos` (`  <txidHex>#<ix>  <ADA>`), then a grand total
(`TOTAL <M> address(es), <K> UTxO(s), <ADA>`). An address with no UTxOs is
**not** an error — it reports `0 UTxO(s), total 0.000000 ADA`. `--addr` is
repeatable and combines with `--addr-file`; at least one address (from either
source) is required, else a usage error (exit 1). A malformed bech32 anywhere
in the list also fails before any query is issued (exit 1) — addresses are
decoded up front, matching `send`/`braid`.

Read-only: `balance` never builds, signs, or submits a transaction, and (like
`UtxoParser`) reports **lovelace only** — native assets in a UTxO's multiasset
map are not summed. Exit codes: 0 ok, 1 usage/decode error (no node connection
is ever opened when an argument is bad — see `never()` in
`WalletCliMainTest`).

## pool — stake-pool operations

`pool reregister` delegates mechanically to the proven `PoolRegMain` flow (the
`:bean-wallet:poolReregister` task keeps working and drives the same main):

```sh
nix develop -c gradle :bean-wallet:cli --console=plain --offline \
  --args="pool reregister --socket /tmp/leios.sock --magic 164 ..."
```

Flags + the full method (metadata hash, relays, owner keys, verification):
[leios-pool-reregistration.md](leios-pool-reregistration.md).

## History

- 2026-07-20: added the `balance` verb — closes the gap where the only way to
  read a balance was to abuse `braid --dry-run` for its side-effect balance
  print, and `send`/`braid` only ever look at one `--from`/`--addr`. `balance`
  accepts many addresses (`--addr` repeated and/or `--addr-file`) over a
  single node connection, so all N leios pool addresses can be queried in one
  call instead of N separate `braid --dry-run` invocations.
- 2026-07-17: **first live braid smoke on Musashi (magic 164)** — a 4-tx braid
  from the BEAN1 frontier (`addr_test1vq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7g96tj2v`,
  vkey→addr binding verified `1faeec19…3979` before signing), amount 2 ADA,
  fee 0.2 ADA, tx_1 spending the 9239.32-ADA `2892ffa4…#0` frontier:
  - txids (all 4 ACCEPTED over N2C, node reshaped `shape=3el` at admission):
    `6661f69494f98c5da5fb37131dad7490695bef8494e2d08aea20328a0730fb49` →
    `26b3523e459f173e8a3d024273d6c86334ea4ebd4e31bce5d425824f6cb56183` →
    `308c5bb8c9e27e40121bbdedd35c5341ae099222f4beebf6bc12b6d156fa8348` →
    `e68bfc7b2a43944c9935c5301ac7370a5eb9356618a052ab6d7c9238d73f63af`.
  - all 4 landed in **bean's own forged block 58754** (slot 1435073, hash
    `c42c0a70d13969ca003c1c0ffc820c2cd5740b5940ea763b30f3f23574d96041`):
    node log `⚒️ block 58754 carried 4 tx(s)` + `[mempool] REMOVE n=4
    (drained/landed) size→0`; kleioscan confirms `block_no=58754`,
    `tx_count=4`, `fee=200000`, `deposit=0` per tx.
  - post-state exact: final chain output `e68bfc7b…#0` = 9230.518824 ADA live,
    the four 2-ADA payments live, every intermediate chain output spent —
    total moved down by exactly the 4×0.2-ADA fees. Re-proves the forge
    land-path end-to-end on bean's own tooling.
