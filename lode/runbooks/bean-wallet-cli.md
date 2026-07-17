---
type: Runbook
title: bean-wallet headless CLI (send / braid / pool)
date: 2026-07-17
---

# bean-wallet headless CLI — send, braid, pool

The unified ops CLI over bean's own N2C stack: `send` (single payment), `braid`
(a pre-computed chain of self-payments — the load-gen shape for the forge
land-proof), and `pool reregister` (the proven pool-update flow, namespaced).
Closes the tooling gap that bit twice (the Dijkstra-capable `/tmp/leios-cli`
evaporated on reboot; pool registrations were blocked on it): bean-wallet is
**era-agnostic** — txs are built Conway-shaped and a Dijkstra tip reshapes them
at mempool admission, so this works on magic-164 where a stock cardano-cli
cannot.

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

- 2026-07-17: first live braid smoke on Musashi (magic 164) — see
  leios-pool-reregistration.md §History for the funding-frontier context.
