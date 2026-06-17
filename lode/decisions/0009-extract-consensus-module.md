---
type: ADR
title: "ADR-0009: Extract a `consensus` module from `ledger-conway`"
---

# ADR-0009: Extract a `consensus` module from `ledger-conway`

- **Status:** Accepted (implemented — see Update)
- **Date:** 2026-06-10
- **Related:** [ADR-0008](0008-confine-native-access.md) (synergistic native
  confinement), [../research/consensus/header-and-forge.md](../research/consensus/header-and-forge.md),
  [../research/crypto/praos-nonce.md](../research/crypto/praos-nonce.md),
  execution plan [../plan/module-boundaries-refactor.md](../plan/module-boundaries-refactor.md)

> **Update (implemented).** The `consensus` module exists (`HeaderValidator`,
> `LeaderElection`, `BlockForge`, `FixedPoint`, `NonIntegral`, `ForgeLoop`, `SlotClock`,
> `ChainOrder`), depends downward on `ledger-conway`, and — the predicted payoff —
> `ledger-conway` no longer depends on `crypto-ffi-sodium`. The
> dependency-direction check is now **done**: `make verify-rules` runs
> `dep-direction-check` (`scripts/check-dependency-direction.sh`) — a per-module rank
> gate that fails on any upward runtime edge, plus an explicit guard that
> `ledger-conway` never depends on `crypto-ffi-sodium` (the native-free invariant).

## Context

Ledger and consensus are distinct layers:

- **Ledger** answers *"is this block body / transaction valid given the UTxO and
  the protocol rules?"* — UTXO/UTXOW, value conservation, fees, the
  epoch-boundary rules (rewards, pots, stake distribution, pool reaping), the
  LedgerDb.
- **Consensus (Praos)** answers *"who is allowed to forge this slot? is this
  header's VRF/KES/operational-cert valid? which chain wins?"* — leader election,
  header validation, nonce evolution, chain selection, block forging.

The original module design separated them precisely so `consensus` could depend
*downward* on `ledger-conway` (for stake distribution σ, pool params, pparams,
the nonce) without `ledger-conway` ever depending on consensus or on the VRF.

That separation eroded: `consensus` was folded into `ledger-conway` (now the
largest module at ~67 files). `HeaderValidator`, `LeaderElection`, `BlockForge`,
and their fixed-point math (`FixedPoint`, `NonIntegral`) live in the ledger
module; `ForgeLoop` lives in `node-app`. The result mixes two concerns, makes
`ledger-conway` carry VRF/KES it otherwise wouldn't, and weakens independent
reasoning and testing of each layer. (This mirrors cardano-node, where the
ledger-DB/forge live in the consensus layer, not in `cardano-ledger` — rule 3.)

Verified feasibility (read-only — see the plan's *Verified findings*):

- **Exactly one back-edge** blocks the split: `Mempool` references
  `BlockForge.RawTx` (a raw-bytes record). No other kept-ledger file
  (`LedgerValidator`, `LedgerDb`, `SnapshotLoader`, `Witnessing`, `Rewards*`,
  `Pots`, `StakeSnapshot`, `PoolDistribution`, …) references the moving classes.
- `FixedPoint` / `NonIntegral` are used **only** by `LeaderElection` (not by the
  reward calculator) → they move *with* consensus.
- The reward/pot/stake/pool/snapshot files are **ledger** (epoch-boundary ledger
  rules) and stay in `ledger-conway`. `PoolDistribution` is a ledger product that
  consensus reads downward.

## Decision

We will **extract a `consensus` module** that depends downward on
`ledger-conway`, `crypto`, `crypto-ffi-sodium` (ADR-0008), `storage`, and
`network-protocols`.

- **Break the back-edge first:** extract `BlockForge.RawTx` into a standalone
  `RawTx` value type in `ledger-conway`; repoint `Mempool` and `BlockForge` at
  it. `Mempool` then no longer references `BlockForge`.
- **Move into `consensus`** (package `com.zw3rk.bean.consensus`):
  `LeaderElection`, `HeaderValidator`, `BlockForge`, `FixedPoint`, `NonIntegral`
  (with their unit/property tests), and `node-app`'s `ForgeLoop` (+ `SlotClock`).
- **`ledger-conway` keeps** pure ledger: txs, UTXO/UTXOW, rewards/pots/stake/
  pools, pparams, `LedgerDb`, `LedgerValidator`, `Mempool`, `RawTx`.

**Straddler decision — `SnapshotLoader` + `Nonce`/`PraosNonces`.** The snapshot
file holds both ledger state and Praos nonces, so its decoder straddles the two
layers. We adopt **Option A** for the first pass: keep `SnapshotLoader` and the
`Nonce`/`PraosNonces` value-and-evolution types in `ledger-conway`; `consensus`
reads them downward. This keeps `SnapshotLoader` whole, minimises the diff, and
**does not touch audit-sensitive code**. **Option B** (split the loader so the
headerState/nonce decode and the nonce types move to `consensus`, matching
cardano-node's layering) is recorded as a documented follow-up if full purity is
wanted later.

**Ordering.** Do ADR-0008 (native confinement) **first** — it is a one-file
extraction that de-risks and establishes the native-access-scope gate. This ADR
then *removes* `ledger-conway`'s transitional native dependency as a visible win.

A **dependency-direction check** (parse the `build.gradle.kts` graph, assert only
allowed edges; forbid `ledger-conway → consensus`) is added to `make
verify-rules` so the boundary is mechanically enforced.

## Consequences

**Positive**
- Clean ledger/consensus separation; each module smaller and more coherent.
- `ledger-conway` drops its native dependency (synergy with ADR-0008): pure
  ledger no longer compiles against the VRF.
- Dependency direction is enforced at the build graph, not by convention.

**Negative / cost**
- The largest diff of the refactor: `git mv` + repo-wide import rewrites.
- Option A leaves nonce *evolution* in the ledger module (a known, documented
  impurity, resolvable by Option B later).
- The live behaviour must be re-proven — see verification.

## Alternatives considered

- **Package reorg inside `ledger-conway`** (a `consensus` sub-package, no new
  module). Rejected: not compile-enforced; the dependency direction stays a
  convention a future edit can silently break.
- **Option B now** (split `SnapshotLoader`, move the nonce types). Rejected for
  the first pass: it edits `SnapshotLoader` and front-loads more risk for
  marginal extra purity. Kept as a follow-up.
- **Leave as-is.** Rejected: the concern stands — ledger and consensus are
  different layers and the fused module is the codebase's largest.
