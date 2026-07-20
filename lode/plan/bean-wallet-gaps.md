---
type: Report
title: "bean-wallet P1/P2 feature-gap plan — stake/reward + fees, then wallet parity"
date: 2026-07-20
---

# bean-wallet P1/P2 feature-gap plan

Grounded gap analysis + staged roadmap for the `bean-wallet` component. **Design/research pass
only — no production code changes here.** Every recommendation cites `file:line` reality.

## Why this matters (no fallback on Dijkstra)

On Dijkstra/Musashi (magic-164) a stock `cardano-cli 10.25` hard-errors `"Dijkstra is not yet
supported"` on **every** query/build. So for magic-164, `bean-wallet` is the *only* tool: each gap
below has **no fallback**. bean-wallet is era-agnostic by construction — it builds Conway-shaped txs
and the node reshapes at mempool admission on a Dijkstra tip (`WalletCliMain` javadoc, lines 29-38;
`BeanNodeSession.submit` wraps the genTx in the Conway telescope arm, `BeanNodeSession.java:62-76`).

**Scope note:** P0 (a `balance` verb) is being implemented on a separate branch
(`feat/bean-wallet-balance`) and is **out of scope** here. This plan is P1 (stake/reward + fees) and
P2 (broader wallet parity).

## Current surface (what exists to build on)

- **Headless CLI** (`WalletCliMain`): `send` (single payment, `WalletCliMain.java:137`), `braid`
  (self-payment chain, `:167`), `pool reregister` (delegates to `PoolRegMain`, `:240-262`). Exit
  codes 0 ok / 1 usage-build / 2 rejected.
- **Core (pure, no I/O):** `Bip39`, `Bip32Ed25519`, `HdWallet`, `AddressBuilder`, `Bech32`,
  `CoinSelector`, `CertificateBuilder`, `TransactionBuilder`, `TxCborEncoder`, `UtxoParser`,
  `Signer`/`RegSigner`.
- **N2C layer:** `BeanNodeSession` (implements `NodeSession` — only `utxosAt` + `submit`,
  `NodeSession.java:27-44`), `node/LocalStateQueryClient`, `WalletSubmitter`.
- **GUI (JavaFX):** `ui/*` + `state/*` + `engine/*` (out of scope for the CLI gaps; parity notes only).
- **Cert-tx harness:** `PoolRegMain.buildAndReport(...)` funds a cert-carrying tx from an input UTxO,
  balances `input = change + fee`, signs with N keys, submits (`PoolRegMain.java:140-168`). This is a
  **reusable harness** for every other certificate flow (gaps 3, 4).

## The architecture seam: wallet-side vs node-side

Every gap splits along one seam — does the missing piece live in the **wallet** (build/query/parse)
or in the **node's N2C query surface** (`node-app/.../localclient`)?

The N2C query dispatcher (`LocalStateQueryDispatcher`) already **decodes and routes** the full
staking query set — `GetFilteredDelegationsAndRewardAccounts` (tag 10), `GetStakePools` (16),
`GetStakeDelegDeposits` (22), `GetStakePoolParams` (17), `GetStakeDistribution2` (37),
`GetCurrentPParams` (3), `GetUTxOByAddress/TxIn` (6/15) — and **accepts both era index 6 (Conway) and
7 (Dijkstra)** (`LocalStateQueryDispatcher.java:151-159`; case labels `:165-202`). The *data source*
for each is the `NodeQueryState` seam (`NodeQueryState.java`), whose defaults answer the empty/unsynced
form.

## KEY FINDING — the reward state already exists; the magic-164 lift is plumbing, not a rewrite

The prompt frames gap #1 (reward-account balance) as "the biggest lift … bean tracks the UTxO, NOT
deleg/reward state." That framing is **out of date at the ledger layer.** Reading the code:

1. **`LedgerState` already tracks reward + delegation state.** It holds a live per-credential
   `rewardBalances` map (`LedgerState.java:175-176`) and a `delegations` map (`:80-81`), folds every
   stake cert (`applyStakeCerts`, `:261`), applies withdrawals by emptying the reward account
   (`applyTransaction`, `:630-644`), applies MIR (`:315`), returns pool/gov deposits to reward
   accounts at the boundary (`:509-519`, `:646-653`), and computes the epoch reward update
   (`computeRewardUpdate`, `:1353`). Public accessors already exist: `rewardBalanceOf` (`:1340`),
   `delegatedPool` (`:765`), `isRegistered` (`:802`), `stakeDepositOf` (`:814`),
   `poolDistributionForEpoch` (`:1611`).

2. **The node maintains that `LedgerState` on BOTH paths.** `FullNodeMain.buildLedgerStateTracker`
   builds a reward-bearing `LedgerStateTracker` from a Mithril snapshot **and** from shelley-genesis
   on the snapshot-less magic-164 path (`FullNodeMain.java:3434-3459`, seeds σ + rewards from genesis
   then ticks each boundary). `LedgerStateTracker` folds valid txs' stake certs into that state as it
   follows the chain (`LedgerStateTracker.java` class javadoc).

3. **The N2C query path already serves reward balances — but only on the snapshot path.**
   `SnapshotNodeQueryState.delegationsAndRewardsCbor` (tag 10) reads `ls.rewardBalanceOf(c)` /
   `ls.delegatedPool(c)` for the queried creds (`SnapshotNodeQueryState.java:267-285`), wired in via
   `snapshotQueryState.bindLedgerState(...)` — **but only `if (snapshotQueryState != null …)`**
   (`FullNodeMain.java:1147-1156`).

4. **The gap is exactly the snapshot-less (magic-164) branch.** There, `N2cWiring.buildQueryDispatch`
   wires `ChainNodeQueryState` (`N2cWiring.java:70-73`), which serves **only tip + UTxO**
   (`ChainNodeQueryState.java:57-71`). Tags 10/16/22/17/37 fall to the empty `NodeQueryState`
   defaults → reward balance reads as **unregistered/0** even though the `LedgerStateTracker` holds
   the true value. Stock cli can't reach it either — this is the no-fallback case.

**Consequence:** gap #1's node-side work is *plumbing the `LedgerStateTracker`'s existing
`LedgerState` into the snapshot-less query path* (the same `bindLedgerState` seam the snapshot path
already uses), **not** building reward tracking from scratch. That reclassifies it from L → **M**
(with a residual correctness risk, below).

---

## P1 — stake/reward + fees (pool operations)

### Gap 1 — Reward-account balance (query `stake-address-info`)

- **Current state.** Wallet: no reward query at all — `node/LocalStateQueryClient` only builds
  `getChainPointQuery`/`getCurrentPParamsQuery`/`getUtxoByAddressQuery`
  (`LocalStateQueryClient.java:93-114`); `NodeSession` exposes only `utxosAt`+`submit`. Node:
  reward state exists and is served on the snapshot path (see KEY FINDING) but **not** on
  snapshot-less magic-164 (`ChainNodeQueryState` serves only tip+UTxO).
- **Design.**
  - *Node-side (magic-164 enabler).* Give the snapshot-less query path access to the live
    `LedgerState`. Cleanest: extract the staking-query bodies (`delegationsAndRewardsCbor`,
    `stakePoolsCbor`, `stakeDelegDepositsCbor`, `poolParamsCbor`, `stakeDistributionCbor`) that
    `SnapshotNodeQueryState` and a LedgerState-backed `ChainNodeQueryState` both need into a shared
    helper keyed on a `Supplier<LedgerState>`; then in the `snapshotQueryState == null` branch of
    `N2cWiring.buildQueryDispatch` bind the `LedgerStateTracker::ledgerState` (pass the tracker down —
    it is already constructed in `FullNodeMain.main`, `:987`). Reuse `StakingQueryCodec`
    (`encodeDelegationsAndRewards`, `[delegations_map, rewards_map]` where rewards is
    `credential → coin`).
  - *Wallet-side.* Add a tag-10 query builder + a result parser (decode the second map to a
    `credential → lovelace` lookup) and a `rewards` (a.k.a. `stake-info`) verb taking a stake
    credential/`stake_test1…` address (derive the stake key hash via `Bech32.decode` /
    `HdWallet.stakingKeyHash`). Print reward balance + delegated pool.
- **Node vs wallet split.** BOTH. Node work is the magic-164 enabler (also unblocks gaps 3/4/5's
  deposit + pool queries); wallet work is the query/parse/verb.
- **Dependencies/ordering.** Node plumbing FIRST (unblocks 2, 3, 4, 5 on magic-164). Wallet verb
  after.
- **Effort.** Node plumbing **M** (~2-3 d incl. a loopback IT and a golden cross-check on a Conway
  net where a stock node is the oracle — reuse `StakingQueryLoopbackIT`/`StakingQueryGoldenCrossCheckIT`
  patterns). Wallet verb **S** (~1 d).
- **Risk.** *Medium.* The from-genesis Dijkstra reward accrual (`seedRewards` + boundary
  `computeRewardUpdate`) is byte-validated on **Conway Preview**, not on Dijkstra/Musashi — a
  reward-update residual would surface as a wrong balance with no oracle to catch it (stock cli
  can't query magic-164). Mitigate: cross-check the *mechanism* on a Conway net vs a stock node
  first (where an oracle exists), then trust the same code path on Dijkstra. Withdrawal/MIR/deposit
  folds are structurally exact regardless.

### Gap 2 — Reward-withdrawal tx (claim rewards)

- **Current state.** `TxCborEncoder` emits body keys 0 (inputs), 1 (outputs), 2 (fee), 3 (ttl), 4
  (certs) only (`TxCborEncoder.java:41-45`, `126-162`) — **no key 5 (`withdrawals`)**. Node side is
  ready: `LedgerState.applyTransaction` already processes withdrawals and requires emptying the
  **whole** balance (`LedgerState.java:630-644`).
- **Design.** Add a `withdrawals` field (body key 5, `{ reward_account(29B) => coin }`) to a new
  `encodeWithdrawalTxBody` (or generalize `encodeCertTxBody` to carry an optional withdrawals map;
  keep ascending-key canonical order). The withdrawn coin re-enters via a change output back to a
  payment address, so `inputs + withdrawal = outputs + fee`. Sign with the payment key **and** the
  stake key (the reward account's witness). Add a `withdraw` verb. Must withdraw the exact full
  balance from gap #1.
- **Node vs wallet split.** Wallet-only (given gap #1's balance query). Node already accepts it.
- **Dependencies/ordering.** Depends on gap #1 (needs the exact reward balance). After #1.
- **Effort.** **S-M** (~1-2 d): body-key-5 encoder + 2-key witnessing + verb + positive/negative
  tests (negative: partial withdrawal must be rejected shape-side or by the node).
- **Risk.** *Low.* Well-defined CDDL; node path proven.

### Gap 3 — Stake registration / delegation certs

- **Current state.** `CertificateBuilder` builds `stake_registration` (tag 0,
  `CertificateBuilder.java:50`) and `stake_delegation` (tag 2, `:67`) — the legacy Shelley shapes,
  still valid (deprecated) in Conway/Dijkstra. Missing: the Conway `reg_cert` (tag 7, explicit
  deposit) / `unreg_cert` (tag 8) and the Conway combined vote+stake deleg certs (tags 9-13). The
  cert-tx assembly harness already exists (`PoolRegMain.buildAndReport`).
- **Design.** Add a `stake register` and `stake delegate` verb (or one `stake` namespace). Reuse
  `CertificateBuilder` (tag 0 + tag 2) + `TxCborEncoder.encodeCertTxBody` + the `PoolRegMain`
  funding/change/sign/submit harness. Deposit sizing for registration comes from `keyDeposit`
  (protocol-parameters, tag 3 — served, see gap 5) and the "is it already registered?" check comes
  from `GetStakeDelegDeposits`/tag 10 (gap #1 node plumbing). Decide legacy tag-0 vs Conway tag-7:
  tag 0 balances `input = output + fee` with an *implicit* deposit and is the lowest-friction path
  bean's own ledger already handles; tag 7 is more future-proof. Recommend tag 0 first
  (matches the pool-reg precedent), tag 7 as a follow-up.
- **Node vs wallet split.** Wallet-side build; the "already registered?" pre-check needs gap #1 node
  plumbing to answer truthfully on magic-164 (otherwise a double-registration is only caught at
  submit).
- **Dependencies/ordering.** Cert build is self-contained; deposit/pre-check accuracy depends on gap
  #1 node work + gap #5 pparams. Can land the build path first, refine sizing after #1/#5.
- **Effort.** **M** (~2 d): two certs + verbs + funding wiring + tests. Building blocks exist.
- **Risk.** *Low-Medium.* Legacy-vs-Conway cert-tag choice is the main design decision; verify the
  node accepts the chosen tag on a Dijkstra tip (the reshape path).

### Gap 4 — Pool retire / deregister cert

- **Current state.** `PoolRegistration.cert` builds `pool_registration` (tag 3,
  `PoolRegistration.java:113`). Missing: `pool_retirement` (tag 4, `[4, pool_keyhash, epoch]`).
  `CertificateBuilder` has no stake `stake_deregistration` (tag 1) either.
- **Design.** Add a tiny `poolRetirementCert(poolKeyHash, epoch)` and reuse the `PoolRegMain`
  harness for a `pool retire` verb. Add `stake_deregistration` (tag 1) to `CertificateBuilder` for a
  `stake deregister` verb (refunds the deposit — net a negative-fee-equivalent, so the change
  balance must credit the refund). The retirement epoch must be within `[currentEpoch+1,
  currentEpoch+eMax]`; `currentEpoch` derivable from tip slot + era history (both served).
- **Node vs wallet split.** Wallet-only (build + harness reuse). Node's `LedgerState` already folds
  pool retirement and refunds the deposit to the reward account (`LedgerState.java:509-519`).
- **Dependencies/ordering.** Self-contained; pairs naturally with gap #3 (same `stake`/`pool`
  namespaces, same harness).
- **Effort.** **S** (~1 d): two small certs + verbs + tests.
- **Risk.** *Low.*

### Gap 5 — Auto-fee (size × protocol-param fee calc)

- **Current state.** The CLI `send`/`braid` path uses a **flat** `--fee` (default
  `DEFAULT_FEE=200_000`, `WalletCliMain.java:44`, `:145`, `:176`) via `PaymentTxBuilder`, which does
  *not* compute a size-based fee. **But the exact-fee machinery already exists** in
  `TransactionBuilder.build` — an iterate-to-fixpoint min-fee calc (`minFeeB + size*minFeeA`) over
  the byte-exact `minFeeSize` (3-element `[body, wits, is_valid]`) form, with dust-change and
  reselection handling (`TransactionBuilder.java:33-141`; `TxCborEncoder.minFeeSize`, `:200-208`).
  It is simply **not wired into the CLI** — the CLI's `PaymentTxBuilder` bypasses it.
- **Design.**
  - *Source `minFeeA`/`minFeeB` from the node.* Add a protocol-parameters query + parser to the
    wallet (`getCurrentPParamsQuery` builder already exists, `LocalStateQueryClient.java:97`; needs a
    parser to pull `minFeeA`/`minFeeB`, `keyDeposit`, `poolDeposit`, `coinsPerUtxoByte`). The node
    serves tag 3 on magic-164 — but on the snapshot-less path it returns `ConwayDefaults.pparams()`
    (`LocalStateQueryDispatcher.java:352-355`; `ChainNodeQueryState.protocolParametersCbor()==null`),
    i.e. **static Conway defaults, not live Dijkstra params.** For Musashi (pure-Praos, params ≈
    Conway) this is adequate; flag it. A better fix (optional node-side) is to serve the live pparams
    on the snapshot-less path.
  - *Wire the exact-fee builder into the CLI.* Route `send`/`braid` through `TransactionBuilder.build`
    (or lift its fee loop into `PaymentTxBuilder`) with the queried `minFeeA`/`minFeeB`. Keep `--fee`
    as an override for the load-gen `braid` shape. Fall back to `DEFAULT_MIN_FEE_A=44`/
    `DEFAULT_MIN_FEE_B=155381` (`TransactionBuilder.java:27-28`) if the query is unavailable.
- **Node vs wallet split.** Mostly wallet-side (query + wire the existing builder). Optional node-side
  refinement to serve live Dijkstra pparams instead of Conway defaults.
- **Dependencies/ordering.** Self-contained wallet work; the pparams parser it adds is also reused by
  gaps 3/4 (deposit sizing). Do the pparams parser once, early.
- **Effort.** **S-M** (~1-2 d): pparams parser + CLI wiring + regression tests (the fee-fixpoint
  logic is already tested — `Regression_tx_fee_covers_full_signed_size`).
- **Risk.** *Low-Medium.* Main caveat = the static-Conway-defaults pparams on magic-164; correct for
  Musashi today, would drift if Dijkstra changes fee params. Note it and prefer serving live pparams
  node-side as a follow-up.

---

## P2 — broader wallet parity

### Gap 6 — Native assets (multi-asset)

- **Current state.** `UtxoParser.readCoin` **discards** the multiasset map — it reads `[coin,
  multiasset]` and `skipValue()`s the assets (`UtxoParser.java:97-106`). So the wallet is
  lovelace-only end to end. **The node already serves full multi-asset value**: `UtxoCodec` writes
  the stored `txOut` **verbatim** (`UtxoCodec.java:46`), assets included. So this is wallet-side only.
- **Design.** Introduce a `Value` type (lovelace + `Map<policyId, Map<assetName, quantity>>`), carry
  it through `Utxo` → `CoinSelector` (asset-aware target/selection; ADA-only selection stays the
  common path) → `TxCborEncoder` (emit output value as `[coin, multiasset]` when assets present;
  add `mint` = body key 9 only if minting is in scope — recommend NOT for v1) →
  balance/`send`. Parse the multiasset map in `UtxoParser` instead of skipping.
- **Node vs wallet split.** Wallet-only (read + build). Node already serves + validates.
- **Dependencies/ordering.** Independent of P1. Parse (read/balance) is the smaller half and can land
  before asset *sending*.
- **Effort.** **L** (~3-5 d): `Value` threaded through selection + encode + tests; touches the most
  files of any P2 gap.
- **Risk.** *Medium.* Min-UTxO with assets (size-dependent, `coinsPerUtxoByte`) and canonical
  asset-map ordering are the correctness traps; asset-aware coin selection needs its own +/- tests.

### Gap 7 — Tx metadata attachment

- **Current state.** `TxCborEncoder.encodeFullTx` always writes `auxiliary_data = null`
  (`TxCborEncoder.java:181-189`); no `auxiliary_data_hash` (body key 7).
- **Design.** Accept a metadata JSON/CBOR (CIP-25/label map), encode the `auxiliary_data`, set body
  key 7 = `blake2b_256(auxiliary_data)`, and pass the real aux-data as the 4th element of the wire tx
  (not `null`). Add `--metadata` to `send`.
- **Node vs wallet split.** Wallet-only.
- **Dependencies/ordering.** Independent. Note the fee sizing already *excludes* the aux-data byte
  (`minFeeSize` uses the 3-element form) — revisit that assumption when aux-data is present (the fee
  must then size over the aux-data too).
- **Effort.** **S-M** (~1-2 d).
- **Risk.** *Low-Medium* (the fee-size interaction with `minFeeSize`).

### Gap 8 — Plutus / script support (witnesses, datums, redeemers, collateral)

- **Current state.** Pure pubkey-only. `TxCborEncoder` has no script_data_hash (11), collateral
  (13), collateral_return (16), total_collateral (17), reference_inputs (18); witness set is vkey-only
  (`encodeWitnessSet`, `:169-178`). bean *has* a UPLC/CEK evaluator in `plutus-uplc` (999/999
  conformance) but the wallet doesn't build script txs.
- **Design.** Large: add script witnesses (native + Plutus), datums, redeemers, collateral inputs,
  script_data_hash (the language-view + cost-model hash), execution-unit budgeting (needs the CEK
  evaluator + cost model). This is a mini transaction-builder-v2.
- **Node vs wallet split.** Wallet-side build; the node validates phase-1 always and phase-2 is
  monitor-mode (M5 §9.2). A wallet-built script tx would be *accepted* (phase-2 not enforced) but not
  independently budget-checked by the wallet.
- **Dependencies/ordering.** Depends conceptually on gap #6 (`Value`) for script outputs and on gap
  #5 (fee/exec-unit sizing). Last in the roadmap.
- **Effort.** **L (multi-week).** The single largest P2 item by far.
- **Risk.** *High.* script_data_hash byte-exactness (language views, cost-model encoding) is the
  classic footgun; exec-unit budgeting couples to the phase-2 stack.

### Gap 9 — Address utilities as CLI verbs

- **Current state.** `AddressBuilder` (base/enterprise/stake, `AddressBuilder.java:61/82/98`) and
  `Bech32` (encode `:45` / decode `:63`) exist but are **not exposed as CLI verbs**.
- **Design.** Add an `address` namespace: `address build` (from payment/stake vkeys or key-hashes +
  network), `address inspect` (decode a bech32 → header/type/network/credentials), `address key-hash`
  (vkey → blake2b-224). Pure wrappers over existing code.
- **Node vs wallet split.** Wallet-only, no node contact.
- **Dependencies/ordering.** Fully independent — a quick win.
- **Effort.** **S** (~0.5-1 d).
- **Risk.** *Low.*

### Gap 10 — HD wallet-level aggregate

- **Current state.** The CLI is per-address / skey-file based; `HdWallet` (mnemonic → payment/stake
  keys, `HdWallet.java:62/116/132`, `findPaymentAddressPath` `:160`) exists but the CLI doesn't do a
  cross-address wallet total.
- **Design.** A `wallet balance`/`wallet utxos` verb that derives a gap-limited window of addresses
  (e.g. account 0, roles 0/1, indices 0..gap) from a mnemonic (or account xpub), queries each via the
  existing `utxosAt`, and aggregates (lovelace + assets once gap #6 lands). Reuse P0's balance logic
  across the derived set.
- **Node vs wallet split.** Wallet-only.
- **Dependencies/ordering.** Depends on P0 (`balance`) landing; benefits from gap #6 for assets.
  Independent of P1.
- **Effort.** **M** (~2 d): derivation window + aggregation + gap-limit policy + tests.
- **Risk.** *Low-Medium* (gap-limit/address-discovery policy choices).

### Gap 11 — Tx inspection (decode / txid of an arbitrary tx)

- **Current state.** `RegSigner.txId` (`RegSigner.java:47`) and `Signer.txId` compute a txid from a
  body; there's no verb to decode/inspect a *signed* tx or take the txid of an arbitrary tx file.
- **Design.** A `tx view` verb: decode a CBOR/hex tx into a readable dump (inputs, outputs, fee, ttl,
  certs, withdrawals, metadata-hash) and print the txid (`blake2b_256` of the body). Reuse the `cbor`
  module's reader.
- **Node vs wallet split.** Wallet-only, offline.
- **Dependencies/ordering.** Independent quick win; more useful after gaps 2/6/7 add body fields to
  decode.
- **Effort.** **S** (~1 d).
- **Risk.** *Low.*

### Gap 12 — Read-query verbs (`query tip` / `protocol-parameters` / `stake-pools`)

- **Current state.** The node serves all three on magic-164 (`GetChainPoint`/era-history for tip;
  `GetCurrentPParams` tag 3; `GetStakePools` tag 16 — the last only truthfully once gap #1's node
  plumbing lands on the snapshot-less path). The wallet exposes none as verbs.
- **Design.** A `query` namespace mirroring cardano-cli: `query tip` (chain point + block-no + era +
  slot→epoch via era history), `query protocol-parameters` (the pparams parser from gap #5), `query
  stake-pools` (tag 16). Thin verbs over existing query builders + new parsers.
- **Node vs wallet split.** Wallet-side verbs; `stake-pools` truthfulness on magic-164 depends on gap
  #1 node plumbing.
- **Dependencies/ordering.** `query protocol-parameters` shares the parser with gap #5; `query
  stake-pools` shares the node enabler with gap #1. Do alongside those.
- **Effort.** **S-M** (~1.5 d for all three).
- **Risk.** *Low.* `tip` sync-progress/epoch mapping reuses the node's already-correct era-history
  encoding (`LocalStateQueryDispatcher.interpreter`).

---

## Staged roadmap (smallest-useful-first, P1 before P2)

| Stage | Gap | Effort | Node work? | Unblocks | Notes |
|------|-----|--------|-----------|----------|-------|
| **P1-a** | **1 (node plumbing)** — bind `LedgerStateTracker` LedgerState into the snapshot-less query path | M | **YES** | 1(wallet), 3(pre-check), 4, 5(deposits), 12(stake-pools) | The one true node change; reuses `bindLedgerState`. Cross-check on Conway first. |
| P1-b | 5 — pparams parser + wire existing exact-fee builder into CLI | S-M | opt. | 3, 4 (deposit sizing), 12 (pparams verb) | Fee machinery already exists (`TransactionBuilder.build`); just source `minFeeA/B` + wire it. |
| P1-c | 1 (wallet verb) — `rewards`/`stake-info` | S | no | 2 | Needs P1-a. |
| P1-d | 2 — reward-withdrawal tx (body key 5) | S-M | no | — | Needs the balance from P1-c (withdraw whole). |
| P1-e | 3 — stake register + delegate certs | M | no* | — | *pre-check accuracy needs P1-a. Reuses `PoolRegMain` harness. |
| P1-f | 4 — pool retire + stake dereg certs | S | no | — | Same harness; pairs with P1-e. |
| **P2-a** | 9 — address utility verbs | S | no | — | Self-contained quick win; no node contact. |
| P2-b | 11 — tx inspection / txid verb | S | no | — | Self-contained, offline. |
| P2-c | 12 — read-query verbs | S-M | no* | — | *`stake-pools` truthfulness needs P1-a; tip/pparams standalone. |
| P2-d | 7 — tx metadata | S-M | no | — | Watch the `minFeeSize`/aux-data fee interaction. |
| P2-e | 10 — HD wallet aggregate | M | no | — | Needs P0 (`balance`); assets need P2-f. |
| P2-f | 6 — native assets (multi-asset) | L | no | 8, 10(assets) | Wallet-only (node already serves value verbatim). Biggest self-contained lift. |
| P2-g | 8 — Plutus/script support | L (multi-week) | no | — | Largest item; do last; couples to phase-2 stack. |

### The single biggest lift
**Gap 8 (Plutus/script support)** — multi-week, high risk (script_data_hash byte-exactness + exec-unit
budgeting). Among the *required* P1 items, the biggest is **gap 1's node plumbing (P1-a)** — but it is
**M, not L**, because the reward/delegation state already exists in `LedgerState` and is already served
on the snapshot path; the work is refactoring the staking-query bodies to share a `Supplier<LedgerState>`
seam and binding the tracker on the snapshot-less branch. The honest residual is the *correctness*
of from-genesis Dijkstra reward accrual, which has no live oracle on magic-164 — validate the
mechanism on a Conway net first.

### The quickest wins
- **Gap 9 (address utility verbs)** — S, zero node contact, pure wrappers over existing
  `AddressBuilder`/`Bech32`.
- **Gap 11 (tx inspection)** — S, offline, over the existing `cbor` reader + `txId`.
- **Gap 5's fee win** — the exact-fee builder is *already written and tested*
  (`TransactionBuilder.build`); wiring it into the CLI is mostly plumbing.
- **Gap 12's `tip`/`protocol-parameters`** — thin verbs over query builders that already exist.

### Self-contained wallet-only wins vs node-dependent work
- **Wallet-only (no node change):** 2, 3 (build), 4, 5 (wallet half), 6, 7, 8, 9, 10, 11, 12
  (tip/pparams). Most of the roadmap is wallet-only because the node's N2C surface and `LedgerState`
  are already rich.
- **Needs node work (all one change, P1-a):** truthful reward balance (1), truthful `stake-pools`
  (12) and accurate deposit/registration pre-checks (3) on the snapshot-less **magic-164** path. That
  single enabler unblocks the honest-answer versions of several verbs.

## Testing posture (per CLAUDE.md rules 0/4/8/9)

- Every new verb/encoder gets **positive + negative** tests before implementation (malformed CBOR,
  wrong-key ownership à la `PaymentTxBuilder.requireKeyOwnsAddress`, partial-withdrawal rejection,
  dust change, asset over-spend).
- Prefer **synthetic ground truth** over an external oracle (CLAUDE.md): construct a stake/reward
  scenario whose balances are known by construction and drive it through the real
  `LedgerState`/query path; reserve a **Conway-net stock-node cross-check** (reuse
  `StakingQueryGoldenCrossCheckIT`) for the reward-accrual *mechanism* the synthetic case can't fully
  pin, since magic-164 has no cli oracle.
- Regression test per bug under `.../regression/Regression_<issue>_<slug>`.

## Related docs
- `lode/plan/bean-wallet.md`, `lode/plan/wallet-next.md` (paused GUI checkpoint), and the runbook
  `lode/runbooks/bean-wallet-cli.md`.
- Node N2C surface: M4.3/M4.5 in the root `CLAUDE.md` §Milestones; `LocalStateQueryDispatcher`,
  `SnapshotNodeQueryState`, `ChainNodeQueryState`, `N2cWiring` under
  `node-app/.../localclient` + `node-app/.../node`.
