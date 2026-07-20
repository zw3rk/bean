---
type: Plan
title: "TURBO catch-up over the settled residue of a Mithril-snapshot boot"
---

# TURBO catch-up over the settled residue of a snapshot boot

> **Motivation (2026-07-19).** cardano-bean became the live ZW3RK **mainnet** block
> producer. The Mithril mainnet aggregator's newest certified snapshot was ~17.6 h behind
> tip, and the snapshot-boot path handed the whole settled residue to the **live follower** —
> strictly in-order, per-block libsodium verify, **one** validation thread (~8–33 slots/s
> observed; one core busy, 11 idle). That cost ~2 h of catch-up and the pool's two leadership
> blocks that day. bean's **from-genesis TURBO** path already does ~73 MB/s on mainnet
> (parallel BlockFetch + reorder buffer + sharded fold + ed25519-dalek **batch** verify) — but
> it was wired **only** to the from-genesis boot. This closes that gap: run TURBO over the
> settled span `[S, T−k]` after a snapshot boot, then hand the volatile tail to the follower.
> It also de-risks a **producer restart near a leadership window** (a restart re-bases to the
> snapshot point and re-validates the whole residue serially).

Grounded in [turbo-p2p-sync.md](turbo-p2p-sync.md) (the five turbo levers + the
settled-history soundness argument) and the from-genesis pipeline
([sync-from-genesis.md](sync-from-genesis.md),
[../research/genesis-sync/sync-and-fold-paths.md](../research/genesis-sync/sync-and-fold-paths.md)).

## What is settled vs volatile — and why only the settled part

Boot from a Mithril snapshot at point **S**; the network is at tip **T**. The gap `(S, T]`
splits at the security parameter **k** (blocks; mainnet/preprod 2160, preview 432):

- **Settled `[S, T−k]`** — cannot reorg, so ranges are **independent**: safe to fetch out of
  order across peers, and the **cofactored ed25519-dalek batch** verify accepts exactly what
  strict per-verify does on torsion-free settled history (crypto policy, CLAUDE.md — batch
  verify is sanctioned for **settled-history replay only**). TURBO's domain.
- **Volatile `(T−k, T]`** — the last k blocks can still reorg. Stays on the **serial live
  follower**: per-header VRF/KES + libsodium per-verify, reorg handling. TURBO **never**
  bulk-fetches the tail.

## How the span is computed (block-exact, conservative, monotone)

`SettledResidueSpan` (pure, unit-tested):

- **Quorum tip T.** The tip a **strict majority** of the responding peers confirm — sort the
  concrete `blockNo`s descending and take index `n/2` (for 3 peers, the **median**). A single
  **lagging** relay cannot drag the settled span down (a low outlier is ignored), yet no single
  peer can inflate it either (a high outlier needs a majority to move the boundary). Safe: the
  boundary `T − k` is ≥ k deep on a majority, so a reorg (bounded by k) cannot un-settle it. This
  **replaced** the earlier min-across-peers choice — the #200 2nd-pass Defect-2 fix (below). Origin/
  empty tips ignored.
- **Boundary = `T.blockNo − k`** (never below 0). k is in **blocks**; `Tip.blockNo` gives
  absolute height, so the boundary is exact — no slot-vs-block guessing.
- **Snapshot height `S.blockNo`.** Not carried by the snapshot point (slot+hash only), so it is
  discovered from a peer: intersect at S, read the first following header — its `block_no − 1`
  is S's height (`TurboResidueCatchUp.discoverSnapshotHeight`). The bulk run is then bounded to
  `boundary − S.blockNo` blocks via `FromGenesisSync.run(maxBlocks)`, whose header stream stops
  after that many points — **so the volatile tail is never even enumerated**.
- **Monotone non-regression.** The boundary is `max(previous, candidate)` across re-probes, so a
  laggier peer answering later, or a shallow rollback within k, never un-settles fetched blocks.
- **Skip degenerate.** A settled residue below one BlockFetch **range unit** (or a boundary at or
  below S — the whole gap is within k of the tip) is skipped; the follower does the trivial tail.

## The iterate / re-extend loop

T advances while TURBO runs, so `TurboResidueCatchUp.catchUpLoop` (pure, scripted-seam tests):
plan the span → run a bulk pass to the boundary → **re-probe**; while the tip **keeps advancing**
(the fresh conservative boundary is above what the last pass reached — **any** newly-settled blocks,
not only a full unit — `SettledResidueSpan.shouldReExtend`), run again; once the tip is **static**
(the boundary caught up) or a pass fell short (peers did not serve the span), **hand off** the
boundary to the follower. So the handoff tracks the **current** `T−k` — within k of the latest live
tip — instead of a stale early `T−k` (**Defect 2**, below). Bounded by `maxPasses` so a fast-racing
tip cannot loop forever; never runs a backward pass (the boundary is monotone).

## The handoff — three live components at T−k

The snapshot node advances **three independent, idempotent, point-keyed** durable components per
block; the follower couples them only by per-block sequencing (no single combined apply):

| component | primitive | how TURBO advances it |
|---|---|---|
| **block store** | `ChainDb.addBlock` (links on tip, settles to `ImmutableDb`) | append each settled block, network `block_no` + header hash |
| **UTxO** | `SnapshotUtxoLsm.applyBlock` (full Conway TxOut, idempotent per point) | linear forward fold — settled history has **no reorg**, so none of the multi-fork/rollback machinery |
| **Praos nonce** | single-peer `HeaderMonitor.check` / multi-peer per-peer validators | fold every settled header (load-bearing — see below) |

`ResidueLedgerStore` (a `SyncStore`) drives all three from the reused `FromGenesisSync` pipeline:
per in-order settled batch it **dalek-batch-verifies witnesses** (the CPU win) and **halts before
touching live state** if any fail (the follower then re-validates), then advances store + UTxO +
nonce in chain order.

### The Praos nonce is the load-bearing handoff

Leader election needs the epoch nonce folded through **every** header S→T−k; advancing store+UTxO
without it would freeze the nonce at the snapshot epoch and false-reject (or mis-forge on) the live
chain. The header fold is **cheap** (~1 VRF per block vs ~100 witness verifies) and depends only on
VRF outputs + the epoch schedule (not σ), so it is folded serially, correctly across epoch
boundaries, as TURBO stores each block — via an injected `HeaderNonceFold` seam.

- **Single-peer follow (`--target`)** — the nonce lives in one `HeaderMonitor`; TURBO folds the
  residue headers through `HeaderMonitor.check` (monitor-mode, never throws), so at handoff the
  monitor's nonce sits at T−k where the follower continues. **Wired** (`TurboResidueBoot.maybeRunSinglePeer`).
- **Multi-peer follow (`--peers`/`--ledger-peers`, the ZW3RK mainnet topology)** — the nonce lives
  in **per-peer `PeerHeaderValidator`s** seeded on boot from a `PraosNonceCheckpoint`. TURBO writes
  that checkpoint at T−k so the next `--peers` boot seeds every validator + `LiveEpochNonce` there.
  **Wired** (`TurboResidueBoot.maybeRunMultiPeer` → `TurboResidueNonceCheckpoint.writeAtHandoff`).

### The multi-peer nonce-checkpoint contract (risk 2 — CLOSED)

The follow path bean's live mainnet producer runs (`--peers relay-1/2/3`) keeps its η in per-peer
`PeerHeaderValidator`s, seeded on boot from the **#78 `PraosNonceCheckpoint`** — `FullNodeMain`
reads `PraosNonceCheckpoint.readFrom(<dbDir>/praos-nonce)`, filters it through `resumableCheckpoint`
(on-chain, not ahead of the tip), and seeds `seedNonces`/`seedEpoch`/`seedOcert`/`seedPoint` from
it. So the turbo handoff writes **exactly that sidecar** — no bespoke parallel format:

- **What is written.** `PraosNonceCheckpoint(slot, hash, epoch, PraosNonces, opcertCounters)` at the
  handoff tip T−k — the full nonce tuple (epoch / evolving / candidate / lab / lastEpochBlock), the
  epoch, and the CONS-5 op-cert counters. Same record, same binary sidecar (`"BNP1"` magic,
  big-endian, sorted counters), same **atomic temp + `ATOMIC_MOVE`** write as the #78 background
  checkpointer.
- **Where.** `PraosNonceCheckpoint.defaultPath(dbDir)` = `<dbDir>/praos-nonce` — honouring
  `--db-dir` (FX4), the exact path `followMultiPeer` reads.
- **How the η is computed.** `TurboResidueNonceCheckpoint.writeAtHandoff` folds the on-disk settled
  chain `S → T−k` through the **same `PeerHeaderValidator.fastForwardThrough` engine** the follow
  validators (and the #78 `SettledNonceCheckpointer`) use, seeded from the snapshot's
  η/epoch/op-cert. So the persisted η is **byte-identical to a serial follow to T−k** by
  construction — a `--peers` boot after a turbo catch-up seeds every validator + `LiveEpochNonce`
  exactly as if it had followed serially. (`LiveEpochNonce` is seeded transitively: the follow
  publishes the winning validator's η on the first adoption; the validators carry the checkpoint η.)
- **Crash-robust.** The fold re-reads the whole chain from the ChainDb each boot (not a fold coupled
  to the store apply), so a turbo run interrupted mid-span and resumed re-folds the reconstructed
  contiguous `[S, tip]` regardless of where the crash fell.
- **Refuse rather than mis-seed.** If the fold cannot reach the exact handoff tip (a seed gap — a
  stale db under a swapped-in snapshot — or a corrupt/torn chain link), it writes **nothing** and
  returns empty: a checkpoint is only ever persisted at the handoff point with the correct η. The
  resume then falls back to the snapshot seed (safe re-derivation over the now-contiguous chain) or
  a prior checkpoint — never a silently-wrong η. The write is **durability self-verified** (read
  back after `ATOMIC_MOVE`; a torn write is a hard error, not a silent stale-η reseed).
- **Cannot reintroduce #198.** The fold is forward-only over settled, never-rolled-back history —
  no `rollbackTo`, no reorg — so the candidate-window double-fold / dropped-block class in the
  2026-07-18 η-divergence RCA cannot occur here.

A prerequisite fix landed alongside: `ResidueLedgerStore` now stores the **ns8 era-tagged** header
(`[telescopeIndex, #6.24(header)]`, converting the block arm via `Era.forBlockArm`) rather than the
bare `eraBlock[0]` header, so every ChainDb reader — the ChainSync re-serve, `chainDbTipView`, and
both nonce folds — can `BlockHeader.decode` a turbo-stored block uniformly (regression
`Regression_turbo_residue_stored_header_ns8_decodable`).

## Reuse vs new

**Reused** (no duplication of the proven pipeline): `FromGenesisSync` (parallel fetch, reorder
buffer, header pipelining, hedge, `PeerScoreboard`/`AdaptivePeerSelector`/`AdaptivePeerPool`,
2-conns/peer cap, self-healing reconnect) via the new `SyncStore` seam; `MultiEraReplay` +
`DalekBatchVerifier` for the witness batch; `SnapshotUtxoLsm.applyBlock`; `ChainDb.addBlock`;
`HeaderMonitor.check`.

**New:** `SettledResidueSpan` (span/boundary/iterate decisions, pure); `SyncStore` (the store seam
extracted from `FromGenesisSync`, non-breaking — `ChainStore` implements it); `TurboResidueCatchUp`
(orchestrator: tip probe, snapshot-height discovery, the iterate loop, few-peer degradation);
`ResidueLedgerStore` (the live-state `SyncStore`: batch-verify + advance ChainDb/LSM/nonce, halt on
a bad batch); `TurboResidueNonceCheckpoint` (the multi-peer nonce handoff — folds `S→T−k` through a
`PeerHeaderValidator` and writes the #78 `PraosNonceCheckpoint` at the handoff tip); `TurboResidueBoot`
(opt-in default-OFF boot glue: `maybeRunSinglePeer` + `maybeRunMultiPeer`, one call each per follow
path in `FullNodeMain`).

## Few-peer degradation

The producer topology can be as few as **3 relays** (or one `--target`). TURBO reuses
`FromGenesisSync`'s **2 connections/peer** cap (the turbo A/B optimum) and hedge/reconnect
machinery, so 3 relays run ~6 parallel fetches — still a large win over serial via **batch verify +
pipelined ranges** — and a peer that dies or does not serve the span is retried, a short pass hands
off what it fetched rather than spinning.

## Measured expectations

The bottleneck the serial follower hits is **per-block libsodium witness verify on one core**
(~8–33 slots/s; 11 cores idle). TURBO removes it by (a) **network parallelism** (the ~17.6 h gap's
bodies fetched across connections instead of one serial stream) and (b) **dalek batch verify across
all cores** (~2–3× per verify, and saturating vs one core). The from-genesis A/B measured **~73
MB/s** store on mainnet with these levers vs ~30 MB/s serial-ish — so the settled residue of a
17.6 h-stale snapshot (order ~10³–10⁴ settled blocks after the k volatile window) should catch up in
**minutes, not the observed ~2 h**. The volatile k tail then remains the follower's serial job (it
must, for correctness) — but that is a bounded, fixed cost independent of snapshot staleness.

## Enabling it (opt-in, default-OFF)

`BEAN_TURBO_RESIDUE=1`. With the flag unset the boot is byte-for-byte unchanged (`TurboResidueBoot`
returns immediately). **Experimental + owner-gated**: it advances live state in bulk before the
follower, so before enabling on a producer it must clear a soak proving **handoff parity** — the
post-TURBO ChainDb tip / LSM `query utxo` / nonce match a conventional serial catch-up to the same
T−k. Synthesize this offline first (CLAUDE.md §Synthesize soaks): replay a settled span through
`ResidueLedgerStore` and assert byte-equality vs the serial follower's state at T−k.

## Live-shadow hardening (2026-07-20, #200) — two defects fixed

A **LIVE shadow run** on the ZW3RK mainnet node (flag on, follower still authoritative) exposed two
defects the synthetic soak missed. Both are fixed, TDD, on the `turbo-residue-harden` line
(`Regression_200_turbo_residue_short_fetch_gap`, plus `TurboResidueCatchUpTest` /
`SettledResidueSpanTest` updates).

- **Defect 1 (correctness) — a chain-link gap folded into η.** The shadow's summary line read
  `[turbo-residue] settled catch-up done: … chainLinkViol=80 witnessViol=20` over 2721 blocks.
  `ResidueLedgerStore.applyAndStore` **counted** a chain-link break but still folded the non-linking
  block into the live Praos **nonce** / UTxO / ChainDb (an asymmetry — the *witness* path already
  halted before touching live state). Turbo folds these settled headers into the epoch η a
  **producer forges with**, so a gap folded into η = a wrong handoff nonce = an **orphaned epoch**.
  **Fix:** a chain-link break is now a **hard halt** (throw *before* folding the nonce), symmetric
  with the witness halt; the follower re-validates from the last linking tip. `lastHash` is seeded
  from the ChainDb tip on a **resume** so the first fetched block (which links onto the tip, not S)
  is not mis-flagged. The shared `FromGenesisSync.fetchedAllBlocks` guard already retries a
  short/partial/`NoBlocks` fetch on another peer (never deposits it) — **empirically re-confirmed for
  the residue path** by an end-to-end regression that drives the catch-up against an in-process peer
  serving partial + empty ranges: the retry reaches `T−k` with **chainLinkViol=0 / witnessViol=0**
  and a contiguous ChainDb tip. So a gap normally never reaches the store; the halt is the watertight
  belt-and-braces (a gap that ever *did* slip through can no longer corrupt η).
- **Defect 2 (coverage) — handoff ~44k slots short of the live tip.** Turbo handed off at a stale
  early `T−k` because the re-extend gate only ran another pass when the tip advanced by **≥ a full
  unit**; a slower advance (the mainnet norm — a multi-minute pass sees the tip move < a unit) left
  the settled tail to the serial follower, up to `unit+k` behind the tip that kept advancing.
  **Fix:** `shouldReExtend` re-extends on **any** forward advance of the (conservative, monotone)
  settled boundary, so the handoff lands at the **current** `T−k` — within k of the latest live tip;
  a static tip (or a regressed probe) hands off. The min-across-peers + monotone non-regression
  invariants and the `maxPasses` bound were unchanged *by the first pass* (min was replaced in the
  2nd pass, below).

**What a re-shadow should now show:** `chainLinkViol=0` and `witnessViol=0` at the summary line, and
a handoff block within **k** of the network tip at completion (not `~k+unit` / `~44k slots` short).
Still owner-gated + default-OFF until that live re-run + sign-off.

## Second hardening pass (2026-07-20, #200 2nd pass) — the first fix did not eliminate either defect

A **second LIVE shadow** on ZW3RK mainnet node-1 (hardened jars, `BEAN_TURBO_RESIDUE=1`, follow-only
from a ~40 h-stale snapshot) still reported the summary
`settled catch-up done: snapshot block 13695668 → handoff block 13698921, chainLinkViol=20
witnessViol=0`, and a handoff at slot 192912707 while the live tip was ~192957887 — **~45k slots
short** of the settled frontier. `witnessViol` was fixed (20→0), but `chainLinkViol` only fell 80→20
and coverage was still short. RCA of each, cited to code, with a reproducing multi-peer test:

- **Defect 2 (coverage) — the first pass fixed the wrong knob. ROOT CAUSE + FIXED.** The boundary is
  `tip − k` where `tip` was the **min across peers** (`SettledResidueSpan.conservativeTip`). One
  lagging relay in the producer's own swarm (the shadow's ~45k-slot laggard) is a **hard ceiling**:
  `min = laggard`, so `boundary = laggard − k` **no matter how aggressively `shouldReExtend`
  re-extends** — re-extend can only push toward the boundary the tip computation yields, and that was
  capped at the laggard. So the 1st pass's `shouldReExtend` change was on a knob that could not lift
  the ceiling. A **second** sub-cause: even with the boundary raised, the *single* header stream can
  connect to the laggard and stop at **its** tip (`collectUnit` hits `AwaitReply` → the header loop
  `break`s), capping a pass at `laggard`. **Two-part fix:** (a) `SettledResidueSpan.quorumTip` —
  the **majority-confirmed** (median-of-3) tip, so a single laggard is ignored while a lone high peer
  cannot inflate the span (safe: `boundary = quorumTip − k` is ≥ k deep on a majority); (b)
  `TurboResidueCatchUp.freshPeersFor(target)` — each pass runs over **only** the peers whose probed
  tip ≥ the target boundary (`probeTipsByPeer` keys the probe by peer), so the laggard is excluded
  from the pass and the header + fetch reach the quorum `T−k` from the fresh relays. Reproduced RED
  end-to-end: `Regression_200_turbo_residue_multipeer_coverage` (3 relays, one lagging ~half the
  residue) handed off at the **laggard's** `T−k` (block 22) before the fix and the **fresh** `T−k`
  (block 52) after — plus the pure `SettledResidueSpanTest.quorumTip*` cases.

- **Defect 1 (chain-link gaps) — NOT a fetch-path gap; empirically REFUTED. chainLinkViol=0.** The
  live 3-relay fetch/reorder/header path does **not** deposit chain-link gaps on a settled chain, and
  the residual "20" were **not** produced by it. A faithful multi-peer regression — one relay
  **resetting its ChainSync connection mid-stream** (forcing the header to reconnect and re-intersect
  at its last produced point) while fetches interleave across relays, plus a laggard — reaches
  `chainLinkViol=0` (`Regression_200_turbo_residue_multipeer_coverage`). Why the path is gap-free, by
  construction: the header re-intersect emits a `RollBackward` to `lastPoint` then rolls forward from
  `lastPoint+1` (`ChainSyncResponder.handleIntersect`/`handleNext` — verified continuous, no
  off-by-one, no overlap); `FromGenesisSync.fetchedAllBlocks` retries any short/partial/`NoBlocks`
  range on another peer (never deposits it); and the reorder buffer drains only **contiguous** seqs
  in order — so no gap ever reaches the store on a *linking* chain (even a fork-switch links: a fork
  block still carries a valid `prev_hash`). The "20" on the operator's jar were **resume-seam
  artifacts** predating the full `lastHash`-from-ChainDb-tip resume seeding (a per-pass/restart
  first-block mis-flag), not fetch gaps; with current master they are structurally bounded (the store
  **halts** on a link break, so a run can record at most `maxPasses`) and empirically 0. The #200
  chain-link **halt stays** as the belt-and-braces (a gap that ever *did* slip through cannot corrupt
  η), but it is not the accept path — a clean settled catch-up simply never trips it.

**What the 2nd-pass re-shadow should now show:** `chainLinkViol=0`, `witnessViol=0`, and a handoff
block within **k** of the **freshest** relay's tip (not dragged to a laggard's `tip − k`). Still
owner-gated + default-OFF until that live re-run + sign-off.

## Third hardening pass (2026-07-20, #19) — the single header stream still paced coverage

A **third LIVE shadow** on ZW3RK mainnet node-1 (master + the #200 2nd-pass quorum-tip fix,
`BEAN_TURBO_RESIDUE=1`, follow-only from a stale snapshot) still handed off short:
`settled catch-up done: snapshot 192842902 → handoff 192933035 (chainLinkViol=0 witnessViol=0)`
while the live tip was ~192977976 — **~45k slots short**. `chainLinkViol` was fixed (0), so this was
a pure **coverage** residue: the quorum-tip / fresh-peer fix moved the boundary and the pass's *peer
set*, but the actual live limiter is the **HEADER ENUMERATION**, not the tip probe.

- **Root cause — the single header stream stops at ONE peer's served tip.** A pass runs the reused
  `FromGenesisSync` pipeline, whose **one** ChainSync header connection streams the settled points
  the fetch workers then pull. In `FromGenesisSync.run`'s header thread, `collectUnit(hc, ask)`
  returns fewer points than asked the moment the connected peer answers with `MsgAwaitReply` — i.e.
  reaches **that peer's** served tip. The old loop treated a short/empty unit as "the chain tip":
  `if (pts.isEmpty()) break` / `if (pts.size() < unitSize) break`, ending the pass **regardless of
  `maxBlocks`**. Because a residue pass bounds the header to `maxBlocks = quorumTip − k − stored`, a
  header that lands on a **lagging / anycast-stale / partial** peer whose served header tip sits
  below `quorumTip − k` capped the pass at that peer's tip; `TurboResidueCatchUp.catchUpLoop` then
  saw `reached < boundary` and handed off short (the "a pass fell short → hand off what we have"
  path). `freshPeersFor` filters the pass *pool* by the **probe** tip, but a fly-anycast endpoint (or
  a peer that regressed after the probe) can serve a **header stream** from a machine below the
  probed tip — so the single stream still stalls below the target. The `discoverSnapshotHeight` and
  `probeTipsByPeer` connections are separate and unaffected; the limiter is purely the header
  enumeration's termination.

- **Fix — migrate the header stream and continue, don't end the pass at one peer's tip.** On a
  tap-out below `maxBlocks` (`headerReachedPeerTipBelowTarget(got, asked, collected, maxBlocks)` —
  `got < asked && collected < maxBlocks`) the header thread now **migrates to another pool peer and
  continues from its last point** — `openHeader(List.of(lastPoint))` re-intersects there (rolls
  forward from `lastPoint + 1`, **zero-gap**, re-serving nothing — exactly the existing
  drop/upgrade mechanism), rather than breaking. The **true network tip** is concluded — and the
  stream stops — only after `MAX_HEADER_TIP_CONFIRMATIONS` (8) **consecutive empty rounds** prove no
  reachable peer serves anything past `lastPoint`. The loop now tracks **actual points collected**
  (a tapped-out peer can yield a partial unit) rather than `seq*unitSize`, so the room/target maths
  stay exact across migrations. So a pass enumerates the **full** settled span to `quorumTip − k`
  from whichever peers/anycast-machines hold it, instead of the first stalling peer's tip.

  This also hardens **from-genesis** (`maxBlocks = Long.MAX_VALUE`): a laggard header peer that used
  to **truncate the whole sync** at its mid-chain tip now migrates past it; the empty-round bound IS
  the tip (a handful of extra probes once at the very end, before the follower takes over).

- **Preserved.** `chainLinkViol=0` (the re-intersect is contiguous, re-serving nothing; the store
  halt stays as belt-and-braces); the quorum-tip safety (`boundary = quorumTip − k`, ≥ k deep on a
  majority); η correctness (the nonce checkpoint folds the on-disk contiguous chain). Feature stays
  opt-in default-OFF.

- **Tests (TDD).** `Regression_19_turbo_residue_header_stream_coverage` (a sibling of the #200
  multi-peer regression) drives the real `TurboResidueCatchUp` against three in-process relays that
  advertise the full tip but serve a **bounded run of header forwards per connection** before
  `MsgAwaitReply` — so no single header connection covers `[S, T−k]`; RED, the header broke at the
  first capped connection (~25 of the 52-block frontier); GREEN, the stream migrates across the
  relays and the handoff reaches the frontier (52), `chainLinkViol=0`, nonce folded once per header.
  Plus the pure `FromGenesisSync.headerReachedPeerTipBelowTarget` cases in `FromGenesisSyncTest`.

**What the 3rd-pass re-shadow should now show:** the handoff block within **k** of the **freshest**
relay's tip (the header enumerates the whole settled span to `quorumTip − k`, migrating past any
stalling peer), `chainLinkViol=0`, `witnessViol=0`. Turbo's use case is the **non-local** residue
(from-genesis / stale snapshot); a producer *restart* uses local-disk replay (#18/#20), not turbo,
so this coverage fix matters for the bootstrap case. Still owner-gated + default-OFF until that live
re-run + sign-off.

## Open items / risks (owner-gated)

1. **Multi-peer nonce checkpoint — CLOSED.** The `PraosNonceCheckpoint` write at T−k is wired for
   the `--peers`/`--ledger-peers` producer (the ZW3RK topology) — see the checkpoint contract above.
   The σ/pool-distribution seed is **not** needed in the checkpoint: `followMultiPeer` already keys
   the static-stake leadership gate to the snapshot epoch and wires the live per-epoch distribution
   (`setLiveDistribution`, G1b) independently of the resume seed; the checkpoint carries only the
   η/epoch/op-cert state the #78 resume reads.
2. **Handoff parity soak — DONE (synthetic).** `TurboResidueHandoffParitySoakTest` asserts the
   post-turbo ChainDb tip / LSM point / η are byte-equal to a serial catch-up over the same span,
   incl. a mid-span crash + restart. The **live** run over a real stale mainnet snapshot (the
   non-synthesizable network residue) is still owed before enabling on a producer.
3. **Conservation.** `ResidueLedgerStore` checks witnesses (the CPU-dominant, security-relevant
   check) + chain-linking; value conservation over the residue is left to the follower's monitor
   posture (the node runs `BEAN_ENFORCE_VALIDATION=0`). Add a batch conservation pass if a fully
   validating catch-up is wanted.
4. **Follower re-processing.** After TURBO advances the ChainDb+LSM+nonce to T−k, confirm the
   follower resumes cleanly (`OverlayResumePolicy` RESUME at the matched tip) and does **not**
   re-verify the settled prefix (it should follow from T−k forward). Covered by the synthetic soak's
   checkpoint-at-tip assertion; the live re-resume is part of the owed live run.
