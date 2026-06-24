---
type: Research
title: "Why bean keeps losing blocks — the forge/peer fragility RCA"
---

# Why bean keeps losing blocks (forge + peer fragility)

**Status:** RCA, 2026-06-23. Evidence: live Preview producer, ~0/N forges landing across bundles
cbf95f97 / d650e668 / c865f193. This is the *system-level* root behind the long patch chain
(#67/#68/#69/#100/#101/#104/#124/#125/#136) — each patch hardened one symptom; none added the missing
floor.

## The fatal act (verified)

Bean forges its leader-slot block on a **stale tip**. Decisive trace (block 4410509):

```
adopted run → tip block 4410508 at slot 115555859     ← bean's follow stops here
📊 tip 115555859 (behind wall-clock 18s, network 0)
📊 tip 115555859 (behind wall-clock 48s, network 0)
📊 tip 115555859 (behind wall-clock 78s, network 0)   ← FROZEN ~78s; "network 0" = peers at our tip
⚒️ forged block 4410509 at slot 115555946             ← parent is 87 slots (~78s) stale
[reorg] rollback depth=87 → orphaned ; forge-diffusion: 0 pulls
```

The block's parent (4410508 @ 115555859) was 87 slots behind wall-clock. The real network produced
blocks in that gap, so 4410509 was **born on a losing fork** → no peer pulls it (0 pulls) → depth-87
reorg → orphan. Same shape across the orphans (depth-23/34/70/87). The two visible "modes" — *5 pulls
but orphaned* (4410305) and *0 pulls* (4410509/4410529) — are the **same** root: a block on a stale
fork; whether a couple of peers pull it before it loses is noise.

## Why the forge gate allows it — every gate is peer-derived (verified)

`ProducerWiring.mayForge` has three checks, and **all three read from bean's peers**, so they pass
*together* when bean's whole follow is frozen at a stale tip:

1. `ForgeSyncGate.caughtUp` — `netTip = min(announced peer tip, wallclock)`. Peers frozen at 115555859
   ⇒ `netTip − beanTip = 0 ≤ 50` ✓ passes.
2. **wall-clock backstop** — the one peer-independent signal, but it is **gated behind `!netFresh`**
   *and* a **90-slot** threshold. Peers were still announcing (their candidate at 115555859), so
   `netFresh = true` ⇒ the backstop is **skipped entirely**; and 87 < 90 anyway. ✓ passes.
3. `ForgeSyncGate.onBestValidatedChain` — `ourBlockNo ≥ bestCandidateBlockNo`. The best *validated*
   peer candidate was 4410508 = **bean's own tip** (no peer was higher), so `ours ≥ best` ✓ passes.

When **no peer is on the real tip, bean is blind**, and a blind producer with only peer-derived gates
forges on the stale consensus. The gates are individually reasonable; they share a single point of
failure — they all assume ≥1 peer sees the real chain.

## Why bean's local view lagged — RESOLVED: cause (a), a bean-side silent-connection follow stall

There is **no oracle for "the real tip"** — all peers are equal; bean's tip is only ever *the best
valid chain its peers have shown it*. So the failure is **bean's best local view lagged wall-clock**.
A live multi-signal capture (2026-06-23, c865f193) distinguishes the two candidate causes decisively:

- **Peer-tip probe** (`PeerTipProbeTest` — `findIntersect([origin])` to each of bean's 16 followed
  peers): with bean **frozen at 115558394**, **12 of 16 peers reported tip 115558429 (block 4410576),
  Δ=+35 slots ahead** (the other 4 were junk, millions of slots behind). bean's *own* peers HAD the
  newer blocks and served them on a fresh connection in &lt;1 s. ⇒ **NOT (b) under-connection.**
- **freeze-capture** (jstat+vm_stat @2 s through the freeze): `YGC/GCT/FGC` flat, `compressor` flat,
  `swapout=0`. ⇒ **NOT (c) a GC pause / memory pressure** (and only 2 JVMs, no stale orphan — the
  [forge-leap-rca-darwin2-memory] mode was *not* active).
- **vthread dump during a 42 s freeze**: of 15 `peer-` threads, **10 blocked in
  `MuxChannel.receive` (requestNext)**; **35 mux-ingress threads blocked in `StreamBearer.readFully`**
  (socket read, no bytes); carriers idle (10 parked, **no vthread pinning**); **nothing in
  `selectAndMaybeSwitch`/BlockFetch/reorg** (no lock contention). ⇒ **(a): bean's existing
  connections are SILENT inbound** — no ChainSync bytes arriving — while the *same peers* answer a
  fresh probe instantly.

**Mechanism:** a followed connection goes silent inbound; bean's mux ingress parks in
`StreamBearer.readFully` up to the socket read-timeout **`OUTBOUND_READ_TIMEOUT_MILLIS = 60 000`**
(60 s); its ChainSync `requestNext` therefore never returns; that peer's candidate freezes; if bean's
*best* deliverers are the silent ones, the **adopted tip freezes** ("network 0" at the stale tip,
because no RollForward past it ever arrives) — a **sawtooth** (~10 s↔42 s behind wall-clock observed)
broken only when a reconnect or a slower peer finally delivers a burst. A leader slot landing in a
frozen trough ⇒ forge-on-stale-tip ⇒ orphan; one landing in a fresh crest ⇒ lands (both seen live:
4410579/4410594 landed, the rest orphaned).

**Why the existing guards don't catch it:** the #88 health-evict is "behind the **field**"
(`lagBlocks=3`) — useless on a *uniform* stall (nothing is behind the field when the whole field is);
its silent fallback is **`silentMillis=30 000`** and the read-timeout **60 000** — both
*block-intervals too slow* for a producer needing a fresh tip every ~20 s; and the #69/#136 watchdog
is **150 s**. None is anchored to **wall-clock**, the one signal independent of the (silent) peers.

(Open one level down — *why* an established connection goes silent while a fresh one works: peer-side
drop/rate-limit of bean's long-lived ChainSync vs. a bean cursor/pipelining issue. Fix #2 below makes
it non-fatal regardless.)

## The meta-fragility

The producer's safety rests entirely on the follow being healthy, **the follow is not robust** (it
freezes), and the forge gate has **no ground truth independent of the follow**. So every follow
hiccup becomes a lost block. The patch chain added peer-derived check after peer-derived check (all
correlated; they fail together) but never a hard, peer-independent floor.

## Fixes (in leverage order)

1. **Hard wall-clock forge veto — the missing floor (highest leverage, lowest risk).** Make the
   tip-vs-wall-clock distance an **unconditional** gate (not behind `!netFresh`), with a tight
   threshold ~1–2 block intervals (Preview f=0.05, 1 s slots ⇒ mean gap 20 s; ~50–60 slots covers
   healthy operation, vetoes ≥3-interval staleness). A block's slot *is* its wall-clock position; on
   an active chain a tip >K slots behind wall-clock is provably not the real tip, so the forge is a
   guaranteed orphan. This alone vetoes 4410509 (87) and every stale-tip orphan. **Cost:** skips a
   *legitimate* gap-ending forge in a genuine quiet stretch — P(gap>60 s) ≈ e^-3 ≈ 5 % of leader
   slots. A skip loses nothing on-chain; an orphan wastes the slot, reorgs, and litters forks. For a
   producer that is the right trade. (TDD a pure `behindWallClock(beanTipSlot, wallClock, K)`.)
2. **Sub-block-interval follow-freeze detection.** 150 s is far too slow. Detect a per-connection
   ChainSync freeze (no RollForward for ~1–2 intervals while wall-clock advances) and
   re-intersect/replace within seconds, so bean's tip doesn't freeze 78 s in the first place. Reduces
   both the orphans *and* the #136 stalls.
3. **Root: why the read stalls uniformly.** Its own RCA — instrument the follow path
   (`requestNext` blocked-time per peer; lock-hold times on `selectionMonitor`/`ReorgCoordinator`)
   under live 20-pool forge load. This is the durable robustness fix (#1 only converts orphans to
   skips; landing needs a *fresh* tip at the leader slot).
4. **Connectivity, not a privileged node.** There is no authoritative peer; the decentralized fix is
   *enough diverse, equal, well-connected peers* that bean's best local view tracks the network
   majority within ~1 block interval (low convergence lag), plus a follow that pulls from all of them
   without a shared bottleneck. If cause (b) dominates, this *is* the fix; if (a), it's #2/#3
   (#135/#76/#88 curate for liveness, treating all peers equally — no anchor).

#1 + #2 together: stop orphaning *now* (the floor) and keep the tip fresh so bean forges *landable*
blocks (the follow fix). #1 is the immediate, surgical change; #3 is the real depth.

## Cross-refs
- `node-app/.../ProducerWiring.java` (`mayForge`), `node-app/.../ForgeSyncGate.java`.
- `node-app/.../MultiPeerFollower.java` (follow loop, `selectAndMaybeSwitch`, #136 watchdog).
- [chainsync-stall-rca.md](chainsync-stall-rca.md) (#136 — the stall this exploits),
  [forge-on-fork-stall.md](forge-on-fork-stall.md) (#124/#125), memory `forge-on-fork-root-cause`.
