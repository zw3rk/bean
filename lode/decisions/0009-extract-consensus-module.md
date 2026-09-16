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
> `ledger-conway` no longer depends on `crypto-ffi-sodium`
> (`ledger-conway/build.gradle.kts:10-21` declares `cbor`, `crypto` and `plutus-uplc`, and
> nothing native).

> **Update (2026-09-16) — the build-graph claim is WITHDRAWN.** The paragraph above used to
> continue: *"The dependency-direction check is now **done**: `make verify-rules` runs
> `dep-direction-check` (`scripts/check-dependency-direction.sh`) — a per-module rank gate that
> fails on any upward runtime edge, plus an explicit guard that `ledger-conway` never depends on
> `crypto-ffi-sodium` (the native-free invariant)."* **No part of that machinery exists in this
> repository.** It is recorded here rather than deleted, because a reader who trusted it was
> trusting nothing.
>
> - **What was removed, and when.** Split commit `ee45c36b1` (2026-08-02, *refactor(split):
>   retain only zw3rk node source*) deleted `scripts/check-dependency-direction.sh` (1173 lines),
>   its test `scripts/test/check-dependency-direction-test.sh` (999 lines), their fixtures under
>   `scripts/test/fixtures/dependency-direction/`, and the layer table the checker read,
>   `config/architecture/module-layers.tsv` (41 rows, columns
>   `project·layer·target_owner·role·disposition·…`). The same commit rewrote the `Makefile` and
>   dropped the aggregate that ran them: `verify-rules` was
>   `ee45c36b1^:Makefile:765` and `dep-direction-check` was `ee45c36b1^:Makefile:746-747`.
> - **What the retained tree actually has.** No `verify-rules` target and no
>   `dep-direction-check` target (the whole `.PHONY` set is `Makefile:21-25`;
>   `scripts/tech-debt-check.sh:6-7` states the absence in prose). The module direction is
>   therefore **not** enforced at the build graph today. `policy-check` (`Makefile:91-116`) and
>   `boundary-check` (`Makefile:65-85`) enforce the distribution/diagnostics/native-access
>   boundaries — not the inter-module rank order.
> - **What *is* enforced, and by what.** Two source-text rules in the ordinary `:node-app:test`
>   suite, not a policy gate: `ArchitectureTest.consensusDoesNotLeakIntoLedgerConway`
>   (`node-app/src/test/java/com/zw3rk/bean/node/ArchitectureTest.java:96-111`) fails if any
>   file under `ledger-conway/src/main/java` names `com.zw3rk.bean.consensus.`, and
>   `networkDoesNotLeakIntoLedgerConway` (`:113-134`, the AR4-14c rule of
>   [ADR-0037](0037-ar4-review-dispositions.md)) does the same for
>   `com.zw3rk.bean.network.`. Both scan text (`references`, `:86-94`) and both assert their
>   input is non-empty first, so they cannot pass vacuously. They guard **one** module in **one**
>   direction: they say nothing about the other 17 projects in `settings.gradle.kts`, and nothing
>   about Gradle edges that no source file names.
> - **The native-free invariant is a fact, not a check.** `ledger-conway` declares no
>   `crypto-ffi-sodium` dependency (`ledger-conway/build.gradle.kts:10-21`); the five modules that
>   do are `consensus`, `node-app`, `node-diagnostics`, `plutus-uplc`, `storage`. Nothing asserts
>   that at the build graph. The nearest live assertion is the sodium-consumer manifest
>   (`ArchitectureTest.java:137-193` against `config/architecture/crypto-sodium-consumers.txt`),
>   which keys on the `com.zw3rk.bean.crypto.sodium.` package prefix — see
>   [ADR-0008](0008-confine-native-access.md) for what that prefix does and does not cover.
> - **RESTORED the same day — the build-graph claim is true again.**
>   `scripts/check-dependency-direction.sh` (300 lines, replacing the deleted 1173) and
>   `config/architecture/module-layers.tsv` now run inside `boundary-check`, which is a
>   `policy-check` prerequisite and therefore CI-enforced. It reads its project set from
>   `settings.gradle.kts`, its publication split from
>   `config/architecture/zw3rk-artifact-family.tsv`, and its layers from the table — naming no
>   project itself, so adding a module means editing data, not the gate. It proves nine rules
>   (R1-R9): universe agreement both ways, publication agreement both ways, target existence,
>   strictly-descending production edges, no published module production-depending on a
>   local-only one, platform projects declaring no edges, ADR-named forbidden targets rejected in
>   every scope, an acyclic combined production+test graph, and bare `project(":x")` references
>   being declared dependencies. Current tree: 18 projects, 70 edges (53 production, 12 test).
>   Paired fixtures `scripts/test/check-dependency-direction-test.sh` (26 cases) prove it
>   REJECTS each violation shape, including injections into a mirror of the real graph.
> - **Two scope notes on the restoration.** (a) The native-free prohibition is applied to
>   `ledger-byron` and `ledger-dijkstra` as well as the `ledger-conway` this ADR names — all
>   three hold today, and a native-free ledger layer is the invariant being defended; the letter
>   of the ADR is narrower than the enforcement, deliberately. (b) Recreating
>   `config/architecture/module-layers.tsv` re-armed a dormant check:
>   `scripts/check-local-artifact-publication.sh:118-129` reads that exact path behind an
>   `[[ -f ]]` guard and had silently no-op'd since the split deleted it. The table therefore
>   keeps `target_owner` in field 3, and the D-10 zw3rk-ownership check is live again as a side
>   effect. A first draft that reordered those columns broke it
>   (`✗ publication project is not zw3rk-owned in D-10: network-mux`) — do not reorder them.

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
verify-rules` so the boundary is mechanically enforced. **(Historical: that check and the
`make verify-rules` target it hung from were deleted in `ee45c36b1`; neither exists in this
repository. See the second Update for what replaced them and what is still pending.)**

## Consequences

**Positive**
- Clean ledger/consensus separation; each module smaller and more coherent.
- `ledger-conway` drops its native dependency (synergy with ADR-0008): pure
  ledger no longer compiles against the VRF.
- Dependency direction is enforced at the build graph, not by convention. **(Withdrawn
  2026-09-16 — the gate was deleted in `ee45c36b1`; see the second Update. Today the direction is
  convention plus two `ArchitectureTest` source rules.)**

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
