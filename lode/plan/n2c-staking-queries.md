---
type: Plan
title: "N2C LocalStateQuery staking surface — expose the staking/pool/reward ledger state"
status: Proposed (design)
target-branch: master (the staking ledger lives there; this doc authored on leios-m8, cherry-pick to master)
---

# Expose the staking / pool / delegation / reward ledger state over N2C LSQ

## TL;DR — this is an *exposure* gap, not a *build* gap

`LedgerState` (ledger-conway) **already tracks the full staking ledger** and is
cross-checked byte-exact vs a stock node's `nesPd`/`nesRu`
([staking-ledger-from-genesis.md], `LedgerStateCrossCheckIT`). The reason
`cardano-cli query stake-pools` / `pool-state` / `stake-distribution` /
`stake-address-info` don't work against bean is that **none of that state is wired
to the N2C LocalStateQuery dispatcher** — and an unhandled query currently makes
the cli **hang**. Closing the gap is: (0) fix the hang, (1) add ~6 LSQ query
handlers reading the existing `LedgerState` APIs with byte-exact reply CBOR.

A *second, separate* gap applies only to a **pure from-genesis follower** (the
magic-164 node): it folds **UTxO-only** today, so the staking state isn't
populated there — that's the in-progress `staking-ledger-from-genesis` track
(increments #39–#47), out of scope here. On a **snapshot-seeded** node
(Preview/Preprod) or a **producer**, the state is already populated, so the LSQ
surface alone makes the queries work.

## What already exists (verified, on master)

`ledger-conway/.../LedgerState.java` holds (all live-folded, era-agnostic, with a
per-block rollback journal):

| State | Field / read API |
|---|---|
| Pool params (full: pledge, cost, margin, rewardAccount, owners, relays) | `poolParams: Map<String,PoolParameters>` · `poolParametersOf(hex)` |
| Pool VRF keys / registered pools | `registeredPools` · `registeredPoolIds()` |
| Delegations (cred → poolId) | `delegations: Map<Credential,byte[]>` · `delegatedPool(cred)` |
| Registered stake creds | `registeredStake: Set<Credential>` · `isRegistered(cred)` |
| UTxO stake (σ UTxO half) | `IncrementalStake` · `utxoStakeOf(cred)` |
| Reward balances (σ reward half) | `rewardBalances: Map<Credential,Long>` · `rewardBalanceOf(cred)` |
| Snapshots mark/set/go | `StakeSnapshots` · `poolDistributionForEpoch(epoch)` |
| Pool distribution (= nesPd) | `PoolDistribution` (per-pool relative stake + vrf) |
| Reward update (= nesRu) | `RewardsCalculator.compute()` |
| Pots (treasury/reserves/fees) | `Pots` · `pots()` |
| Pending retirements | `pendingRetirements: Map<String,Long>` |
| Stake deposits | (keyDeposit per registered cred — derive from pparams + registeredStake) |

The producer already reads this for leader-election σ (`poolDistributionForEpoch`
→ `PeerHeaderValidator.checkPoolLeadership`). So the read paths are proven.

## The LSQ wire envelope (every staking query)

Request reaches the Shelley `BlockQuery` as:
```
[2, 0, [2, ERA, [len, tag, args…]]]          ; QueryIfCurrent → encodeNS(ERA, shelleyQuery)
```
`ERA` = 0-based CardanoEras index: **Conway=6, Dijkstra=7**. Reply (success) is
wrapped `[1, <result>]` (era-mismatch would be `[2,…]`, never emitted — we serve
the current era).

> **bean's dispatcher today hard-codes era idx 6 (Conway).** For the magic-164
> Dijkstra node it must also accept **idx 7**. Make `queryIfCurrent` era-aware
> (accept the followed-chain era) — small change, needed for Leios/Dijkstra.

`GetCBOR` wrapping: `pool-state` (19) and `stake-snapshot` (20) are wrapped in
`GetCBOR` (outer tag 9) → the reply is `mkSerialised` = `Serialised` =
**`#6.24(bstr .cbor inner)`** — a CBOR **tag 24** over the byte string holding the
inner result's CBOR (both goldens lead with `d818`). Do not return the bare struct,
and do not return a bare (untagged) byte string.

## Empirical wire form (verified byte-for-byte vs cardano-node 11.0.1, #98 I6)

A real golden capture + offline cross-check (`StakingQueryGoldenCrossCheckIT`, the
`/Volumes/Cardano/staking-goldens` corpus) corrected several earlier assumptions:

- **Sets are `258(definite-array(N))` — always.** Current cardano-ledger `encodeSet`
  (`Cardano.Ledger.Binary.Encoding.Encoder`) prefixes every set with the `258` tag
  (`setTag`, `0xd9 0x0102`) then a **definite-length** array, regardless of size — the
  703-pool `GetStakePools` reply is `258(array(703))`, a definite header. (The earlier
  "Ledger serialisation v2: no 258 set tag, indefinite > 23" note matched an *older*
  `encodeSet`; the deployed node tags every set and never uses an indefinite array for
  one.) Applies to the `GetStakePools` pool set and the `StakePoolParams` `owners` set.
  **Maps** and **Seqs** keep the variable-length convention (definite ≤ 23 / indefinite
  otherwise, no tag).
- **GetCBOR results are tag-24-wrapped** (`#6.24(bstr)`), per `mkSerialised` above.
- **GetStakePoolParams / GetPoolState read the CURRENT `psStakePoolParams`** (cardano-ledger
  `getPoolParameters`/`queryPoolState`), **not** a snapshot — so bean serves them from
  `PState.psStakePools` (current owners/pledge/cost/margin/rewardAccount + verbatim
  relays/metadata), NOT the ~2-epoch-stale go-snapshot reward-state rows (which dropped a
  recently-added owner on pool `00e562b4…`).
- **GetStakeDistribution2 = `poolsByTotalStakeFraction`** (ouroboros-consensus
  `Query.hs` → cardano-ledger Shelley `API/Wallet.hs`), computed from the **live**
  ledger (`currentSnapshot = incrementalStakeDistr utxosStakeDistr dstate pstate`), **not**
  a frozen snapshot. Each pool's relative stake is `poolActiveStake / circulation` where
  `circulation = maxLovelaceSupply − reserves`, reduced to lowest terms (a Haskell
  `Rational`). `IndividualPoolStake` is the **3-field** form
  `[ #6.30([num,den]), individualTotalPoolStake(coin), vrf(b32) ]` and `PoolDistr` carries a
  trailing `pdTotalActiveStake` = Σ pool active stake. (The earlier `poolDistributionForEpoch`
  set-snapshot source gave the wrong denominator and a wrong per-pool numerator for pools
  whose live stake drifted from the frozen snapshot.)
- **GetFilteredVoteDelegatees (28): an EMPTY query set returns the FULL map** (ouroboros-
  consensus `getFilteredVoteDelegatees`: `| Set.null creds = Map.mapMaybe dRepDelegation
  accountsMap`), unlike tag 10 (empty set → empty map, `Map.restrictKeys`). bean seeds the
  staker→DRep map from the snapshot `DState` accounts and folds followed certs.

## The queries — byte-exact reply CDDL (from ouroboros-consensus `Query.hs` @5c4e35539)

Priority order = what the named cli commands actually need.

1. **GetStakePools (tag 16)** — `query stake-pools`. Req `[1,16]`. Reply: `set<bytes .size 28>` (pool key hashes). Source: `registeredPoolIds()`.

2. **GetFilteredDelegationsAndRewardAccounts (tag 10)** + **GetStakeDelegDeposits (tag 22)** — `query stake-address-info`, **and the M4.5 `transaction build` blocker**. *(tag 10 is currently STUBBED to return empty — un-stub it.)*
   - 10 req `[2,10,set<credential>]`; reply `[ map<credential,bytes28>, map<credential,coin> ]` (delegations, rewards). Source: `delegatedPool` + `rewardBalanceOf`.
   - 22 req `[2,22,set<credential>]`; reply `map<credential,coin>` (deposits = keyDeposit per registered cred).
   - `credential` = `[0,bytes28]` (key) / `[1,bytes28]` (script).
   - Full Conway `stake-address-info` also issues **GetFilteredVoteDelegatees (28)** → `map<credential,drep>` and **GetProposals (31)** → `seq<govActionState>` (heavier; gov-deposit column). Add in I5.

3. **GetStakePoolParams (tag 17)** + **GetPoolState (tag 19, GetCBOR)** — `query pool-params` / `pool-state`.
   - 17 req `[2,17,set<poolId>]`; reply `map<poolId, StakePoolParams>`.
   - **`StakePoolParams` is a 9-element ARRAY** (CBORGroup, `encodeListLen 9`), NOT a map:
     `[ poolId(b28), vrf(b32), pledge(uint), cost(uint), margin(#6.30([num,den])), rewardAccount(b29), owners(set<b28>), relays([*relay]), metadata(null / [url,hash]) ]`.
     `relay` sum: `[0,port/null,ipv4/null,ipv6/null]` · `[1,port/null,dns]` · `[2,dns]`. rewardAccount = 29 bytes (header `0xE0|net|scriptbit` + 28-byte hash).
   - 19 (GetCBOR) req `[2,9,[2,19,Maybe(set<poolId>)]]`; reply `bytes .cbor QueryPoolStateResult` where `QueryPoolStateResult = [ map<poolId,StakePoolParams>, map<poolId,StakePoolParams>(future), map<poolId,epoch>(retiring), map<poolId,coin>(deposits) ]` (4-elem; Conway/Dijkstra current).

4. **GetStakeSnapshots (tag 20, GetCBOR)** — `query stake-snapshot`. Req `[2,9,[2,20,Maybe(set<poolId>)]]`; reply `bytes .cbor StakeSnapshots` where `StakeSnapshots = [ map<poolId,[markCoin,setCoin,goCoin]>, markTotal(uint), setTotal(uint), goTotal(uint) ]`. Source: `StakeSnapshots` mark/set/go.

5. **GetStakeDistribution2 (tag 37)** — `query stake-distribution`. **Use 37, NOT the deprecated tag 5** (modern cli, NtC ≥ v13). Req `[1,37]`; reply `PoolDistr = [ map<poolId,IndividualPoolStake>, pdTotalActiveStake(uint) ]`, `IndividualPoolStake = [ ratio(#6.30([num,den])), individualTotalPoolStake(uint), vrf(b32) ]` (3-field). Source: **`poolsByTotalStakeFraction`** — the LIVE total-stake-fraction distribution (`LedgerState.totalStakeFractionDistribution()` over the incremental stake + rewards + delegations), ratio = `activeStake / circulation` (`circulation = maxLovelaceSupply − reserves`) reduced by GCD; **not** `poolDistributionForEpoch` (the set/mark snapshot, which VRF leader election uses). (GetPoolDistr2 tag 36 = filtered variant, lower priority.)

6. **GetRewardInfoPools (18) / GetRewardProvenance (14)** — only for `leadership-schedule`/debug. Lowest priority.

## The seam (from the LSQ-surface map)

- `network-protocols/.../n2c/StakingLsqQueries.java` — the public, byte-exact client query builders
  for all nine envelopes and their canonical credential/pool-set arguments. Operational consumers
  run them through the existing `NodeToClientSession`; there is no staking-specific socket, mux,
  handshake, or LSQ lifecycle client.
- `node-app/.../localclient/LocalStateQueryDispatcher.java::queryIfCurrent` — add `case 16/10/22/17/19/20/37/(28/31)` to the inner-tag switch; add per-query encoder helpers (mirror `utxoOrEmpty`/`delegationsAndRewardsOrEmpty`).
- `NodeQueryState` (interface) — add `stakePoolsCbor()`, `delegationsRewardsDepositsCbor(set)`, `poolParamsCbor(set)`, `poolStateCbor(maybeSet)`, `stakeSnapshotsCbor(maybeSet)`, `stakeDistributionCbor()` (default → null = "empty/unsynced").
- `SnapshotNodeQueryState` — implement them by reading a `LedgerState` handle (NEW: pass `LedgerStateTracker.ledgerState()` in, alongside the existing `SnapshotUtxoView`). Each method encodes the existing `LedgerState` data per the CDDL above.
- New `StakingQueryCodec` (node-app or a small codec class) — the CBOR encoders for StakePoolParams (9-array + relays + metadata + rewardAccount), Credential, PoolDistr, StakeSnapshots, the GetCBOR tag-24 wrap, and set/map headers (**all sets are `258(definite-array)` — verified on the wire**, #98 I6).

## Increment plan (TDD, each a commit; on master)

- **I0 — kill the hang (independent win).** `LocalStateQueryServer`: on an unsupported/failed query, send **`MsgFailure`** (LSQ has a Failure message) instead of silently `return`ing → the cli fails fast with a clear error instead of blocking forever. +/- test (unsupported tag → Failure, not a hang).
- **I1 — GetStakePools (16).** Set-of-poolId encoder; wire to `registeredPoolIds()`. Unsynced → empty set. Test + live cross-check vs cardano-cli on a snapshot-seeded node.
- **I2 — Delegations+Rewards (10, un-stub) + StakeDelegDeposits (22).** Wire to `delegatedPool`/`rewardBalanceOf` + keyDeposit. **Unblocks `transaction build` (the M4.5 gap).** +/- tests; cross-check `query stake-address-info` core columns.
- **I3 — StakePoolParams (17) + PoolState (19, GetCBOR).** The 9-element CBORGroup encoder (relays sum, metadata null/[url,hash], 29-byte rewardAccount) + future/retiring/deposits from PState. Cross-check `pool-params`/`pool-state`.
- **I4 — StakeSnapshots (20, GetCBOR) + StakeDistribution2 (37).** mark/set/go + PoolDistr encoders. Cross-check `stake-snapshot`/`stake-distribution`.
- **I5 — Conway extras + era-awareness.** GetFilteredVoteDelegatees (28) + GetProposals (31) for complete `stake-address-info`; make `queryIfCurrent` accept **Dijkstra era idx 7** (so the magic-164 node serves these too once its staking state is populated).
- **I6 — live byte-exact gate.** Snapshot-seed a Preview/Preprod bean; diff every query (`stake-pools`/`pool-params`/`pool-state`/`stake-snapshot`/`stake-distribution`/`stake-address-info`) byte-for-byte vs a stock `cardano-node` on the same db (the M4.3 LSQ cross-check + `LedgerStateCrossCheckIT` pattern).

## Verification (chain-as-oracle, the established discipline)

Snapshot-seed bean from a Mithril snapshot; a stock `cardano-node` on the **same**
db is the oracle. Diff each LSQ reply byte-for-byte (same as M4.3 proved
`tip`/`pparams`/`utxo`). The ledger state is already nesPd/nesRu-exact
(`LedgerStateCrossCheckIT`), so any diff is a *codec* bug, isolated to the encoder.

## Scope boundaries / notes

- **Snapshot-seeded / producer node ⇒ I0–I6 fully enable the queries.** This is the
  immediate win (Preview/Preprod; and a snapshot-bootstrapped Dijkstra node after I5).
- **Pure from-genesis follower (magic-164) ⇒ also needs the staking-ledger-from-genesis
  driver** (#39–#47) to *populate* `LedgerState` (it folds UTxO-only today). Until
  then, those queries return empty/unsynced on a from-genesis-only node — not wrong,
  just unpopulated. Off-heap staking maps (ADR-0006 ladder) are a mainnet-scale concern,
  not Preview/Preprod.
- **Mempool/Acquire semantics:** LSQ `Acquire` pins a point; bean answers against the
  current ledger view (as it does for UTxO today). Acceptable for cli; note if a
  point-exact historical query is ever needed (it isn't for these cli commands).

## References
- `lode/plan/staking-ledger-from-genesis.md` (the from-genesis population track).
- ouroboros-consensus `Ouroboros/Consensus/Shelley/Ledger/Query.hs` (@5c4e35539) — the authoritative query tags + result serialisers.
- cardano-ledger `cardano-ledger-api/.../State/Query.hs`, `core/.../State/StakePool.hs`, `PoolDistr.hs`, `Credential.hs`, `Address.hs` — the reply types.
- `network-protocols/.../n2c/{NodeToClientSession,StakingLsqQueries}.java` — the public client seam.
- `node-app/.../localclient/{LocalStateQueryDispatcher,NodeQueryState,SnapshotNodeQueryState}.java` — the retained server seam.
- `ledger-conway/.../LedgerState.java` — the data source.
