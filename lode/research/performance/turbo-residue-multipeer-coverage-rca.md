---
type: Research
title: "RCA — TURBO snapshot-residue: multi-peer coverage cap + the chain-link gap that wasn't (#200 2nd pass)"
---

# RCA — TURBO snapshot-residue 2nd pass (#13/#200)

- **Status:** **RESOLVED on `turbo-rca-2`** (2026-07-20). Both live-shadow defects root-caused
  (cited to code) with a reproducing multi-peer network test; fixes landed + `:node-app:check` green.
- **Subject:** a 2nd LIVE shadow on ZW3RK mainnet node-1 (hardened jars, `BEAN_TURBO_RESIDUE=1`,
  follow-only from a ~40 h-stale snapshot) still showed `chainLinkViol=20 witnessViol=0` and a
  handoff **~45k slots short** of the live tip, after the 1st hardening pass. This note records what
  the first fix missed and the empirical evidence.
- **Plan (full narrative):** [../../plan/turbo-snapshot-residue.md](../../plan/turbo-snapshot-residue.md)
  §"Second hardening pass".

## Evidence line (live, 2026-07-20)

```
settled catch-up done: snapshot block 13695668 → handoff block 13698921,
        chainLinkViol=20 witnessViol=0
handoff slot 192912707   live tip ~192957887   (~45k slots short)
```

## Defect 2 (coverage) — ROOT CAUSE: the 1st pass fixed the wrong knob

The settled boundary is `tip − k`, and `tip` was **`min` across peers**
(`SettledResidueSpan.conservativeTip`, now removed). One lagging relay in the producer's **own**
swarm is a hard ceiling: `min = laggard`, so `boundary = laggard − k` **no matter how aggressively
`shouldReExtend` re-extends**. The 1st pass made `shouldReExtend` fire on any forward advance — but
re-extend can only chase the boundary the *tip computation* yields, and that stayed pinned at the
laggard. A second sub-cause: the **single** header stream can itself connect to the laggard and stop
at *its* tip (`collectUnit` sees `AwaitReply` → the header loop `break`s), capping a pass at
`laggard` even if the boundary were higher.

**Fix (two parts):**

1. `SettledResidueSpan.quorumTip` — the **majority-confirmed** tip (median of 3): sort the concrete
   `blockNo`s descending, take index `n/2`. A single laggard (low outlier) is ignored; a lone high
   peer cannot inflate the span (a high outlier needs a majority). Safe — `boundary = quorumTip − k`
   is ≥ k deep on a *majority*, so a reorg (bounded by k) cannot un-settle it.
2. `TurboResidueCatchUp.freshPeersFor(target)` + `probeTipsByPeer` — probe tips **keyed by peer**,
   and run each pass over **only** the peers whose tip ≥ the target boundary. The laggard is dropped
   from the pass, so the header + fetch reach the quorum `T−k` from the fresh relays.

## Defect 1 (chain-link gaps) — EMPIRICALLY REFUTED as a fetch-path gap

The live 3-relay fetch/reorder/header path does **not** deposit chain-link gaps on a settled chain.
A faithful multi-peer regression drives the real `TurboResidueCatchUp` against **three in-process
N2N relays** — one **resetting its ChainSync connection mid-stream** (forcing the header to reconnect
and re-intersect at its last produced point) while fetches interleave, plus a laggard — and reaches
`chainLinkViol=0`:

```
[PROBE] ran=true handoff=52 stored=52 chainLinkViol=0 witnessViol=0
        | freshBoundary=52 lagBoundary=22 chainDbTip=52 reconnectsForced=2
```

(Pre-fix the same probe handed off at `lagBoundary=22`, the laggard's `T−k` — Defect 2. `chainLinkViol`
was 0 both before and after.)

Why the path is gap-free, by construction (cited):

- **Header re-intersect is exactly continuous.** On a drop/upgrade the header re-intersects at
  `lastPoint` (`FromGenesisSync` header loop); `ChainSyncResponder.handleIntersect`/`handleNext`
  answer the first `RequestNext` with `RollBackward(lastPoint)` (consumed in `openHeaderOn`), then
  roll forward from `lastPoint + 1`. No off-by-one, no overlap — verified in the state machine and by
  the 2 forced reconnects in the probe.
- **Short fetches are retried, never deposited.** `FromGenesisSync.fetchedAllBlocks` rejects a
  partial/`NoBlocks` range and re-queues the unit for another peer.
- **The reorder buffer drains only contiguous seqs in chain order** — so a batch handed to the store
  is always a contiguous run of full units. On a *linking* chain (even a fork-switch: a fork block
  still carries a valid `prev_hash`) the store never sees a broken link.

**So what were the live "20"?** Resume/restart-seam artifacts from a jar predating the full
`lastHash`-from-ChainDb-tip resume seeding (commit `71feab6e3`) — a per-pass/restart first-block
mis-flag, **not** fetch gaps. With current master the count is structurally bounded (the store
**halts** on a link break, so a single `run()` can record at most `maxPasses`) and empirically 0. The
#200 chain-link **halt stays** as the belt-and-braces (a gap that ever *did* slip through cannot
corrupt η); it is not the accept path — a clean settled catch-up never trips it.

## Code + test anchors

- `node-app/.../sync/SettledResidueSpan.java` — `quorumTip` (was `conservativeTip`).
- `node-app/.../sync/TurboResidueCatchUp.java` — `probeTipsByPeer`, `freshPeersFor`, per-pass filter.
- `node-app/.../sync/Regression_200_turbo_residue_multipeer_coverage.java` — the 3-relay reproduction
  (reconnects + laggard → `chainLinkViol=0`, handoff at the fresh `T−k`).
- `node-app/.../sync/SettledResidueSpanTest.java` — `quorumTip*` pure cases.

## 3rd pass (#19) — the single header stream still capped coverage. RESOLVED.

- **Status:** **RESOLVED on `turbo-header-coverage`** (2026-07-20). Root-caused to the header
  enumeration (cited), reproduced RED with a multi-peer network test, fixed + `:node-app:check` green
  (ParitySoak 2/2).
- **Subject:** a 3rd LIVE shadow (master + the 2nd-pass quorum-tip fix, `BEAN_TURBO_RESIDUE=1`,
  follow-only from a stale snapshot) still handed off ~45k slots short with `chainLinkViol=0`.

### Evidence line (live, 2026-07-20)

```
settled catch-up done: snapshot 192842902 → handoff 192933035 (chainLinkViol=0 witnessViol=0)
live tip ~192977976   (~45k slots short)
```

### Root cause — the header enumeration, not the tip probe

The 2nd-pass fix (`quorumTip` + `freshPeersFor`) moved the boundary and the pass's *peer set*, but a
pass still runs the reused `FromGenesisSync` pipeline with **one** ChainSync header connection. In
`FromGenesisSync.run`'s header thread, `collectUnit(hc, ask)` returns fewer points than asked the
moment the connected peer answers `MsgAwaitReply` — that peer's served tip. The old loop treated a
short/empty unit as the **chain** tip (`if (pts.isEmpty()) break` / `if (pts.size() < unitSize)
break`), ending the pass regardless of `maxBlocks`. A residue pass bounds the header to `maxBlocks =
quorumTip − k − stored`; a header that lands on a **lagging / anycast-stale / partial** peer whose
served header tip is below `quorumTip − k` capped the pass there, and `catchUpLoop` handed off short
(`reached < boundary`). `freshPeersFor` filters the pool by the **probe** tip, but a fly-anycast
endpoint (or a peer that regressed after the probe) can serve a **header stream** from a machine
below the probed tip — so the single stream still stalled below the target.

### Fix — migrate the header stream and continue

On a tap-out below `maxBlocks` (`FromGenesisSync.headerReachedPeerTipBelowTarget` = `got < asked &&
collected < maxBlocks`) the header thread migrates to another pool peer and continues from its last
point (`openHeader(List.of(lastPoint))` re-intersects there, rolling forward from `lastPoint + 1`,
zero-gap, re-serving nothing — the existing drop/upgrade mechanism), instead of breaking. The true
network tip is concluded — and the stream stops — only after `MAX_HEADER_TIP_CONFIRMATIONS` (8)
consecutive empty rounds prove no reachable peer serves past `lastPoint`. The loop tracks actual
points collected (a tapped-out peer yields a partial unit), not `seq*unitSize`. Also hardens
from-genesis: a laggard header peer that used to truncate the whole sync now migrates past it.

### Code + test anchors

- `node-app/.../sync/FromGenesisSync.java` — the header thread migrate-on-tap-out loop;
  `headerReachedPeerTipBelowTarget`; `MAX_HEADER_TIP_CONFIRMATIONS`.
- `node-app/.../sync/Regression_19_turbo_residue_header_stream_coverage.java` — 3 relays advertising
  the full tip but serving a bounded run of header forwards per connection (RED at ~25, GREEN at the
  52-block frontier via migration; `chainLinkViol=0`).
- `node-app/.../sync/FromGenesisSyncTest.java` — the pure `headerReachedPeerTipBelowTarget` cases.

## Interaction with the fast-restart work

The owner directive is that turbo become reliable enough to **be** the restart mechanism (handle all
of `[S, tip−k]` with `chainLinkViol=0`, hand off at the current `tip−k`). These fixes make coverage
reach the freshest `tip−k`; a fast-restart agent wiring turbo into the resume path should re-probe
per boot and rely on `freshPeersFor` + the header migration to avoid a laggard cap. The
resume/ledger-tracker files were **not** touched here (owned in parallel).
