---
type: Runbook
title: bean-wallet headless CLI (send / braid / flood / balance / rewards / pool)
date: 2026-07-21
---

# bean-wallet headless CLI — send, braid, flood, balance, rewards, pool

The unified ops CLI over bean's own N2C stack: `send` (single payment), `braid`
(a pre-computed chain of self-payments, submitted as fast as possible — the
load-gen shape for the forge land-proof), `flood` (a **rate-paced** chain of
self-payments that sustains a target tx/s for a duration — the load-gen shape
for Leios throughput/soak testing), `balance` (a read-only UTxO/lovelace query
over one or more addresses in a single node connection), `rewards` (a
read-only reward-balance + delegation query over one or more stake
credentials, single node connection), and `pool reregister` (the proven
pool-update flow, namespaced). Closes the tooling gap that bit twice (the
Dijkstra-capable `/tmp/leios-cli` evaporated on reboot; pool registrations
were blocked on it): bean-wallet is **era-agnostic** — txs are built
Conway-shaped and a Dijkstra tip reshapes them at mempool admission, so this
works on magic-164 where a stock cardano-cli cannot (a stock `cardano-cli`
errors `"Dijkstra is not yet supported"`).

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
  --amount 2000000 --dry-run"
```

Queries the `--from` UTxOs over N2C, selects largest-first to cover
`amount + fee`, pays `--to` at output 0 with change back to `--from` at
output 1 (omitted when exact), signs with the payment skey, prints the txid +
full tx. Drop `--dry-run` to submit.

**Fee (P1-b, auto by default).** Omit `--fee` and the CLI queries the node's
live protocol parameters (`GetCurrentPParams`, `minFeeA`/`minFeeB`) and
computes the **exact** fee for the built+signed transaction's real byte size
— the same fixpoint builder `TransactionBuilder.build` already used
elsewhere (select → size the real signed CBOR → `fee = minFeeB + minFeeA *
size` → reselect if under-covered), now wired through `PaymentTxBuilder`.
The resolved fee is always printed, tagged `(auto)` or `(manual)`:

```
  fee: 0.170489 ADA (auto)
```

Pass `--fee <lovelace>` to override with a flat fee instead (unchanged
behavior — useful for the load-gen `braid` shape, or when the node can't be
reached to source the live parameters). If `--fee` is omitted and the node
does not answer `GetCurrentPParams` (an older node), the CLI fails loudly
with a clear message rather than silently falling back to a guessed value —
pass `--fee` explicitly in that case.

Safety: the CLI refuses to sign unless the skey's vkey blake2b-224 hash equals
the `--from` address's payment credential — a wrong-key invocation fails loudly
before any bytes are signed.

## braid — chained self-payments (load-gen / land-proof)

```sh
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="braid \
  --socket /tmp/leios.sock --magic 164 \
  --skey /tmp/keys/BEAN1.payment.skey \
  --addr addr_test1... --count 4 --amount 2000000"
```

Builds a chain of `--count` txs **before any submit**: tx_1 spends the largest
live UTxO at `--addr`; every tx_i pays `--amount` to self and rolls the
remainder forward, which tx_{i+1} spends — each txid is computed locally
(blake2b-256 of the body), so the chain needs no confirmations between hops.
Submission is in chain order and **stops at the first rejection** (exit 2) —
never re-submit a braid blindly; re-query the frontier UTxO first, since a
partial chain moves it.

**Fee (P1-b, auto by default)** — same as `send`: omit `--fee` and each hop's
fee is computed exactly from the node's live `minFeeA`/`minFeeB` (per-hop,
since each hop's real signed size can differ slightly); pass `--fee
<lovelace>` for the old flat-fee-per-hop behavior. Feasibility is no longer a
single up-front `count * (amount + fee) + 1 ADA` estimate (the auto fee isn't
known until each hop is actually sized) — a hop that can't cover `amount +
fee`, or would leave dust change, fails loudly **naming the hop**
(`auto-fee braid hop 3/4: ...`) before anything from that hop is submitted.
Each printed line is tagged `(auto)`/`(manual)`:

```
tx 1/4 txid 6661f694…  spends 2892ffa4…#0  chain->9228.952824 ADA  pay 2.000000 ADA  fee 0.170489 ADA (auto)
```

Verify landing on the node: watch for `⚒️ block N carried M tx(s)` in the node
log, and re-run a UTxO query — the final chain output (and the per-hop
`--amount` payments) live at `--addr`, the intermediate chain outputs spent.

## flood — rate-paced load generator (Leios throughput/soak testing)

**WARNING: this is a load generator.** Point it only at a testnet (preview,
preprod, leios/Musashi) — never mainnet.

```sh
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="flood \
  --socket /tmp/leios.sock --magic 164 \
  --skey /tmp/keys/BEAN1.payment.skey \
  --addr addr_test1... --rate 5 --duration 120"
```

Where `braid` bursts a **fixed count** of chained txs as fast as possible,
`flood` runs for a **wall-clock duration** and paces submits to sustain a
target `--rate` tx/s — the shape for "hold N tx/s against a Leios relay for M
minutes" throughput/soak testing, not a one-shot land-proof. Same
forward-chaining discipline as `braid`: the `--addr` UTxOs are queried
**once** at start (the largest is the starting point); every hop then pays
`--amount` to self and forward-chains to the next hop off **its own**
remainder output — no UTxO re-query per tx, so pacing is never bottlenecked on
a node round trip, **unless a submit is rejected** (see **Reject resilience**
below), which falls back to a re-query to recover.

Usage:

```
flood --socket <p> --magic <n> --skey <payment.skey>
      --addr <self> --rate <txPerSec> --duration <seconds>
      [--amount <lovelace>] [--fee <lovelace>]
      [--roll-forward] [--chains <n>] [--independent]
```

- `--rate <txPerSec>` — target sustained submit rate; may be fractional (e.g.
  `--rate 0.5` for one tx every two seconds).
- `--duration <seconds>` — how long to run.
- `--amount <lovelace>` — self-payment per tx (default 2000000 = 2 ADA);
  ignored by `--roll-forward` and `--independent` (both below).
- `--fee <lovelace>` — manual override, applied to every hop; omit for
  **auto-fee** (P1-b, same fixpoint `send`/`braid` use — the exact fee from
  the node's live `minFeeA`/`minFeeB`, computed per hop since each hop's real
  signed size can differ slightly). A manual `--fee` never touches the node's
  protocol-parameters query — it works even when the node doesn't answer
  `GetCurrentPParams`.
- `--roll-forward` — non-siphoning fuel mode: each hop is a single-input,
  single-output self-send (`prev -> prev - fee`), so the fuel burned per hop
  is the fee ONLY, turning the buildable backlog from `balance/(amount+fee)`
  into `balance/fee`.
- `--chains <n>` — run N concurrent **forward chains**, seeded from the N
  largest UTxOs at `--addr`, each on its own N2C connection + virtual thread
  (fewer are used, and it's logged, if `--addr` doesn't have N UTxOs).
  `--rate` is the PER-CHAIN target; counters aggregate into one combined
  progress + final summary. Default 1 (the original single-chain shape). With
  `--independent` (below), `--chains` means something different — see there.
- `--independent` — each hop spends a **distinct, pre-existing** UTxO at
  `--addr` instead of the previous hop's own output (see below).

**Pacing.** Each hop's window is `1000 / rate` ms; after a successful submit,
`flood` sleeps out the remainder of that window. If building + submitting a
hop is itself slower than the window (a slow node, a large `--rate`), `flood`
does **not** try to catch up by bursting later — it just runs flat out for
that hop, and the printed achieved rate honestly reports the shortfall
against the target:

```
flood: t=30.0s submitted=148 accepted=148 rejected=0 rate=4.93 tx/s
```

A progress line like the above prints roughly every 5-10s; the final line
summarises the whole run:

```
flood done: 600 submitted (600 accepted, 0 rejected, 0 recoveries) over 120.0s = 5.00 tx/s (target 5.00) · fees ~102.293400 ADA · remaining UTxO 8930.412600 ADA
```

**Reject resilience.** A live sustained run can hit a *transient* node
REJECT — observed on Musashi: after ~243 clean submits at ~40 tx/s, one
submit was rejected with `input <txid>#1 not found in UTxO`, a momentary
mempool/forge visibility race on the just-submitted output (not a real
double-spend or a broken chain). `flood` no longer treats every reject as
fatal:

1. On a reject, it abandons the in-flight forward chain (which assumed the
   rejected tx's own output existed), waits ~1s for the mempool/forge to
   settle, and **re-queries** `--addr`'s current on-ledger UTxO set.
2. If the re-query finds a UTxO, `flood` **re-anchors** on the largest one and
   keeps going — printing `RECOVER txid … reason … — re-anchored to …`,
   counting the attempt, and resuming the normal pace.
3. This is bounded: after **5 consecutive recoveries with no accepted submit
   in between**, `flood` concludes the node is genuinely (not transiently)
   rejecting and gives up — `gave up after 5 recoveries …`. Any accepted
   submit resets the consecutive-recovery count, so an occasional isolated
   reject never accumulates toward the bound.

**Stop conditions.**

- **Duration elapses** — the normal case; exit 0.
- **Gave up after 5 consecutive recoveries** — the node kept rejecting even
  after re-anchoring on a confirmed UTxO, so this isn't the transient race
  the recovery path exists for. `flood` stops and exits **2** — same
  convention as `send`/`braid`'s single-reject stop used to be.
- **UTxO exhaustion** — either the working UTxO can no longer cover
  `--amount + fee` (plus the 1-ADA chain floor), or a recovery re-query finds
  no UTxO at all (funds are genuinely gone, not just momentarily invisible).
  Both are an expected end state for a bounded wallet, not an error: `flood`
  prints `UTxO exhausted …` and exits **0**.

Re-query the frontier UTxO (`balance`) before starting another `flood`/`braid`
run against the same `--addr` — a run that stopped mid-chain (give-up or
exhaustion) moves it.

### Leios load-test example

Hold 5 tx/s against the Musashi relay for 10 minutes, from a BEAN pool
address with a well-funded UTxO:

```sh
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="flood \
  --socket /tmp/leios.sock --magic 164 \
  --skey /tmp/keys/BEAN1.payment.skey \
  --addr addr_test1vq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7g96tj2v \
  --rate 5 --duration 600"
```

Watch the node log for `⚒️ block N carried M tx(s)` climbing steadily across
the run, and cross-check the achieved rate in the final summary against the
target — a sustained shortfall points at node/relay backpressure, not
`flood` itself (it never banks/bursts to compensate).

### --independent — mutually-independent txs (P3, no forward-chain)

See `lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md` §5
(hypothesis H4) for why this mode exists: the deep self-chain `--chains`
builds (`tx_n` spends `tx_{n-1}`'s own output) drains slowly once forging
resumes, because each tx must wait for its parent to land first — an
adversarial drain-throttle that the tip-wedge RCA suspected was hiding a
genuine fork-lock bug. `--independent` builds the opposite shape: every hop
spends a **distinct, pre-existing** UTxO at `--addr`, never a prior hop's own
output, so submitted txs have **no producer-order dependency on each other** —
a producer can forge them in any order the instant they're all in the
mempool.

Mechanically: `--independent` always uses `--roll-forward`'s single-input,
single-output self-send shape (`--amount` ignored) — combining the two flags
outright is a **usage error** (exit 1), since independent mode already
implies that shape and there is no sensible way to also chain. The
sustainable tx count is bounded by the number of spendable UTxOs at `--addr`,
**not** balance/fee — logged up front:

```
independent: 1500 spendable UTxO(s) at addr_test1... -> up to 1500 tx(s)
```

`--chains N` composes with `--independent`, but means something different
than in chained mode: instead of seeding N chains from the N largest UTxOs,
the **whole** UTxO set is round-robin **partitioned** across N workers (one
N2C connection + virtual thread each, same concurrency model as chained
`--chains`), so no two workers are ever handed the same UTxO — no
cross-worker double-spend is possible **by construction**, not just by
self-healing recovery (contrast the chained multi-chain path, whose recovery
re-query can in principle race another chain's frontier — see the code
comment in `FloodRunner`). Exhausting a worker's slice (initially, or via a
reject-triggered recovery re-query that comes back empty) stops that worker
cleanly — the same `UTxO exhausted` end state as the chained modes.

A prerequisite most addresses won't already meet: `--independent` needs the
UTxO set to actually **be** fragmented into many small UTxOs (a wallet with
one large UTxO gives you exactly one independent tx). Either point it at an
address the fragmented-wallet tooling already split, or pre-split with a
`--chains`-chained `flood --roll-forward` run first (its N forward chains
each leave one UTxO per hop — run it to completion, then re-run with
`--independent` against the same `--addr`).

Example — partition ~1500 UTxOs across 8 independent workers, 2 tx/s each
(≈16 tx/s aggregate), against Musashi:

```sh
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="flood \
  --socket /tmp/leios.sock --magic 164 \
  --skey /tmp/keys/BEAN1.payment.skey \
  --addr addr_test1vq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7g96tj2v \
  --rate 2 --duration 600 --fee 200000 \
  --independent --chains 8"
```

Final summary shape matches chained `--chains` (aggregate counters), except
`remaining UTxO (sum)` now reports what's left **unspent in the worklists**
(there is no single rolling frontier to report, since nothing chains):

```
flood done: 1500 submitted (1500 accepted, 0 rejected, 0 recoveries) over 187.5s = 8.00 tx/s aggregate (target 2.00 tx/s/chain × 8 chains) · fees ~300.000000 ADA · remaining UTxO (sum) 0.000000 ADA
```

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

## rewards — reward balance + delegation query (P1-c)

```sh
# one stake address
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="rewards \
  --socket /tmp/leios.sock --magic 164 \
  --stake-addr stake_test1..."

# several credentials in one call (repeat --stake-addr, or a file, or vkeys)
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="rewards \
  --socket /tmp/leios.sock --magic 164 \
  --stake-addr stake_test1uq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrjg9htgs2 \
  --stake-addr stake_test1uzyz3... \
  --stake-vkey /tmp/keys/BEAN1.stake.vkey"

# all N leios pool reward accounts from a file (one bech32 per line)
nix develop -c gradle :bean-wallet:cli --console=plain --offline --args="rewards \
  --socket /tmp/leios.sock --magic 164 --stake-addr-file /tmp/keys/leios-pool-stake-addrs.txt"
```

Usage:

```
rewards --socket <path> --magic <n>
        ( --stake-addr <bech32> [--stake-addr <bech32> ...]
          | --stake-addr-file <path>
          | --stake-vkey <file> [--stake-vkey <file> ...] )
```

This is the read-side completion of **P1-a** (node plumbing — binding the live
`LedgerStateTracker`'s `LedgerState` into the snapshot-less magic-164 query
path, so `GetFilteredDelegationsAndRewardAccounts`/tag 10 answers truthfully
there too, not just on the snapshot path). Every credential is resolved and
validated **before** the node connection opens (a bad bech32/vkey anywhere
fails fast, matching `send`/`braid`/`balance`), then queried together in
**one** LocalStateQuery round trip (`NodeSession.stakeInfo`,
`BeanNodeSession` → `LocalStateQueryClient.getDelegationsAndRewardsQuery` →
`StakeInfoParser`) — not one query per credential.

A `--stake-vkey` (a cardano-cli stake verification-key text envelope) is
turned into its credential by hashing: `Blake2b.hash224(vkey)`, the same
28-byte key hash CIP-19 puts in a `stake`/`stake_test` bech32 address
(`AddressBuilder.decodeStakeKeyHash` does the inverse for `--stake-addr`).

Output: one line per credential, then a grand total —

```
stake stake_test1uq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrjg9htgs2: reward 12.345678 ADA  ·  delegated 8f9b2b6a…  ·  registered yes
TOTAL 3 account(s), rewards 12.345678 ADA
```

An unregistered/undelegated credential is **not** an error — it reports
`reward 0.000000 ADA  ·  delegated —  ·  registered no`. Exit codes: 0 ok
(including every credential unregistered), 1 usage/decode error (no node
connection opens on a bad input), `rewards` never submits so exit 2 does not
apply.

**Accuracy caveat (magic-164).** Delegation and `registered` status are
**authoritative** — they come from the tracked delegation state, the same
state `send`/`braid`/`pool` rely on. The reward **balance** on the
snapshot-less (magic-164) path reflects bean's own from-genesis Dijkstra
reward accounting, **unverified against an external oracle on Dijkstra** — no
stock `cardano-cli` can query magic-164 at all, so there is no live oracle to
cross-check against (the same caveat P1-a's node plumbing documents:
`lode/plan/bean-wallet-gaps.md` §Gap 1 risk). `rewards --help` surfaces this.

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

- 2026-07-23: **`flood --independent`** (P3) — every hop spends a distinct, pre-existing UTxO at
  `--addr` instead of the previous hop's own output, so submitted txs have no producer-order
  dependency on each other (contrast the deep self-chains `--roll-forward`/`--chains` build).
  Motivated by `lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md` §5
  (hypothesis H4): the RCA predicted the fork-lock reproduces with independent traffic too, and
  that independent txs drain faster once forging resumes — `--independent` exists to test both.
  Always uses `--roll-forward`'s single-input, single-output self-send shape (`--amount`
  ignored); combining `--independent` with `--roll-forward` is a usage error (exit 1) rather than
  picking one silently. `--chains N` composes but means "partition the UTxO set round-robin
  across N workers" instead of "seed N chains from the N largest UTxOs" — no two workers can ever
  be handed the same UTxO (no cross-worker double-spend by construction). Exhausting the pool
  (initially, or via a reject-triggered recovery re-query) is the same `UTxO exhausted` clean stop
  (exit 0) the chained modes use; the sustainable tx count is the UTxO count, not balance/fee, and
  is logged up front. New: `FloodRunner.runIndependentChain`/`runSingleIndependent`/
  `runMultiIndependent`/`partitionRoundRobin`; reuses `PaymentTxBuilder.buildFloodRollHop`/
  `buildFloodRollHopAuto` unchanged. See `WalletCliMainFloodIndependentTest`.
- 2026-07-20: **`flood` verb** — a rate-paced self-payment generator for Leios load-testing,
  alongside `braid`'s fixed-count burst. Runs for `--duration` seconds pacing submits to sustain
  `--rate` tx/s (may be fractional); the `--addr` UTxOs are queried once at start and every hop
  forward-chains off its own remainder output (`PaymentTxBuilder.buildFloodHop`/
  `buildFloodHopAuto`, an `Optional`-returning per-hop primitive — `flood` doesn't know its hop
  count ahead of time the way `braid`'s up-front feasibility check does, so exhaustion is a
  per-hop signal, not a thrown exception). A node REJECT stops the run cleanly (exit 2, matching
  `send`/`braid`); running out of UTxO funds stops cleanly too (exit 0 — an expected end state,
  not an error). If a hop is slower than its `1/rate` window, `flood` runs flat out rather than
  bursting later to catch up, and reports the achieved rate honestly. Pacing (`WalletCliMain`'s
  new `Clock` seam) is real system time/sleep in production; unit tests inject a virtual clock
  whose `sleep` advances the reading instantly, so a "10 tx/s for 1s" pacing test runs in
  milliseconds of real test time. See `WalletCliMainFloodTest`,
  `PaymentTxBuilderTest`/`PaymentTxBuilderAutoFeeTest`'s flood-hop cases.
- 2026-07-20: **P1-c `rewards` verb** — the read-side completion of P1-a (the node now serves
  `GetFilteredDelegationsAndRewardAccounts`/tag 10 truthfully on the snapshot-less magic-164
  path). Accepts multiple stake credentials (`--stake-addr` repeated, `--stake-addr-file`,
  `--stake-vkey`), queries them all in one node connection, and prints reward balance +
  delegated pool + registered status per credential plus a grand total. New:
  `core/StakeInfo`/`StakeInfoParser` (tag-10 result decode), `AddressBuilder.decodeStakeKeyHash`
  (bech32 stake address → credential), `TextEnvelope.ed25519VerificationKey` (vkey file → hash
  via `Blake2b.hash224`), `NodeSession.stakeInfo`/`BeanNodeSession` (tag-10 query builder +
  round trip). See `lode/plan/bean-wallet-gaps.md` §Gap 1 / P1-c for the design + the
  magic-164 reward-accuracy caveat this verb surfaces in `--help`.
- 2026-07-20: **P1-b auto-fee** — `send`/`braid` no longer require a hand-passed `--fee`. The
  exact-fee fixpoint builder (`TransactionBuilder.build`/`buildExplicit` — already tested,
  `TransactionBuilderExplicitTest`, `Regression_tx_fee_covers_full_signed_size`) is now wired
  through `PaymentTxBuilder.buildSendAuto`/`buildBraidAuto`, driven by a new N2C
  `GetCurrentPParams` query + parser (`NodeSession.protocolParams`,
  `ProtocolParamsParser`). `--fee <lovelace>` remains as a manual override (unchanged
  behavior); every resolved fee is printed tagged `(auto)`/`(manual)`. An older node that
  doesn't answer `GetCurrentPParams` fails the auto path loudly (`pass --fee explicitly`) —
  never a silent guessed fee. See `lode/plan/bean-wallet-gaps.md` §Gap 5 / P1-b.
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
