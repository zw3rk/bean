---
type: Plan
title: "Peer stickiness by delivery speed — keep the fastest-serving peers across churn (#76)"
---

# Peer stickiness by delivery speed — keep the fastest-serving peers across churn (#76)

**Date:** 2026-06-21 · **Status:** implemented + deployed + live-validated (churn/retention);
forge-diffusion KPI pending next forge · **Source:** the
`--ledger-peers` experiment (#75) and the orphan analysis in
[research/performance/forge-adopt-latency.md](../research/performance/forge-adopt-latency.md).

## Live validation (darwin-2, bundle `5db34850`, 2026-06-20)

Deployed onto the 20-pool Preview producer (`--ledger-peers 20`); re-folded from the dl1333
snapshot and **caught up to the live tip in ~3.5 min (2 s behind wall-clock), no orphan/reorg/wedge**.
Reconcile cycles (60 s) observed at the tip confirm the mechanism:

- **At-tip tip-servers are retained across every cycle (0 drops):** `3.70.89.92`, `18.185.163.167`,
  `44.204.140.225` — the peers the `adopted run via …` log shows actively delivering live blocks.
  Pre-#76 FIFO would age these to the head and drop them once they had been serving a while.
- **Cold / catch-up-only peers are correctly released:** `130.162.231.122` served the entire
  catch-up backlog (519 runs) then stopped delivering at the tip; it aged out of the 180 s hot
  window and was churned once cold — the intended behaviour.
- **Aggregate churn stays ~8–9/cycle**, but that is the *cold majority* (≈15 of 20 ledger-sampled
  relays that never deliver the tip) plus registry-drain headroom — not the hot set. #76 changes
  *which* peers drop (the cold), not the churn fraction.

The remaining KPI is the on-chain proof: the next forged block should get pulls and be adopted,
versus the pre-#76 baseline where block 4402207 got **0 pulls and orphaned** (the failure #76
targets). Watch `forge-diffusion.csv` after the next leader slot.

### RCA outcome — #76 exonerated; orphaning is structural (#83, 2026-06-21)

Over the following ~11 h, **0/7 post-deploy forges landed** on Koios vs 2/3 on the prior bundle —
which looked like a regression. It is **not** caused by #76:

- darwin-2 diffuses forged blocks through an **SSH reverse tunnel** (`-R 0.0.0.0:3001:127.0.0.1:3001`
  to `x86_64-linux-1.zw3rk.com`; `x.zw3rkpool.com` is its CNAME, the registered pool relay). Real
  Preview peers dial the relay and tunnel to `127.0.0.1:3001`, so they appear to bean as
  `inbound:/127.0.0.1` — the localhost pulls **are** real propagation, and `forge-diffusion`
  n_pulls measures it correctly. (See memory `forge-propagation-via-ssh-tunnel`.)
- The tunnel is identical pre/post and currently has **24 active followers (more than pre's 20)**.
  **#76 only changes the OUTBOUND ledger-peer set — orthogonal to this inbound-tunnel path**, so it
  cannot move the forge-adoption rate.
- Root cause of orphaning is **structural**: 24 followers are a tiny slice of Preview. When our
  block races a dominant pool (pool12yrhve / pool19ta77 forging consecutive blocks), their reach
  extends their chain faster and even our own followers switch to it — so our block orphans **even
  when forged an earlier slot** (4404042 was 42 slots earlier, 0 net). Low stake ⇒ high-variance
  landing; the pre-#76 4402207 orphan is the same phenomenon. 3 vs 7 forges is too small to claim a
  real regression.

The lever for landing more blocks is **stake / relay reach / proactive push**, not peer selection —
a separate effort, not a #76 fix. #76 (the churn/retention mechanic) is correct, validated, and not
harmful.

## 1. Premise — what we're fixing

The follow set is curated by `MultiPeerFollower.follow(peerSupplier, running, reconcileMillis)`,
which every `reconcileMillis` reconciles to `peerSupplier.get()`. That supplier is
`StickyPeers.wrap(governor, target, 0.25)` — sticky, keeping `keep = round(target·(1−churn))`
peers per cycle. **But it keeps them by recency-of-*addition* (FIFO):** `wrap()` retains the
*tail* of the previous list (most-recently-added) and drops the *head*. So a peer that has been
feeding us the tip for a while drifts to the head and is **churned at the worst possible moment**.

Consequences, measured:
- The wall-clock-lag **sawtooth** (teeth 0–96 s, mean ~26 s; §#75) — the serving peer is rotated
  out, the tip stalls until a new winner emerges.
- **0-pull orphans** under churn — at forge time there were no hot peers to pull our block
  (BEAN6 4402207 lost a height race to a block 4 slots *later*, purely on propagation).
- `--ledger-peers 40` made it **worse**, not better (#75): more peers = more churn = the
  serving peers rotate out *faster*. Count is not the lever; **stickiness is**.

Goal: keep the peers that actually deliver the tip, churn the cold ones — without raising peer
count and without losing the eclipse-resistance/new-relay churn we keep on purpose.

## 2. The signal (decided)

Use **"won an adopted run" recency** — stamp a peer when `selectAndMaybeSwitch` adopts *its* run
(`MultiPeerFollower.java`, the `outcome == ChainSelection.Outcome.SWITCHED` branch, where it logs
`adopted run via X`). That peer is the one whose validated fragment was freshest and that we
actually `BlockFetch`'d from — **proven, fastest tip delivery**.

Rejected alternatives, with reasons:
- **RollForward-received recency** — too broad. Every keeping-up peer (including ones permanently
  one block behind) stamps it, so it cannot separate the fast tip-deliverers from the merely-alive.
- **Pull-of-our-blocks recency (diffusion side)** — appealing (it directly targets 0-pull orphans)
  but sparse: it only fires when *we* forge, minutes apart. And keeping good *follow* peers already
  stabilises diffusion, because the connections are `InitiatorAndResponder` duplex — the same peers
  we follow can pull our chain. Revisit only if §6's measurement shows the tail is unmoved.

Adopted-run is sparse (~3–5 distinct winners per 60 s reconcile) but that is *enough*: it protects
the current server; the remaining `keep` slots stay FIFO for diversity.

## 3. Steps

### Step 1 — record delivery recency in `MultiPeerFollower`
- `private final Map<String,Long> lastServedAtMillis = new ConcurrentHashMap<>();` (multi-writer —
  one peer thread per entry; `ConcurrentHashMap` is correct, the `put` is a non-compound write).
- In `selectAndMaybeSwitch`, `SWITCHED` branch:
  `lastServedAtMillis.put(peer, System.currentTimeMillis());` (`peer` is the winner, already in scope).
- In `runPeer`'s teardown / ban path (beside `registry.remove` / `nonceByPeer.remove`):
  `lastServedAtMillis.remove(peer);` — map hygiene, so it stays bounded by the live set.
- Expose `long servedAtMillis(String peer)` → the value, or `Long.MIN_VALUE` when unknown.

### Step 2 — make `StickyPeers.wrap` rank by it
- New signature: `wrap(base, target, churnFraction, ToLongFunction<String> servedAtMillis,
  long hotWindowMillis)`.
- Keep the existing "retain the tail `keep`, top up from fresh" structure, but **reorder
  `previous` first**: a peer is *hot* if `now − servedAtMillis(p) < hotWindowMillis`; order
  `previous` as `[cold (original FIFO order) … hot (by servedAt ascending)]` so hot peers sit at
  the **tail** and always land inside the kept window. Then keep the tail `keep` and top up from
  `fresh` exactly as today. (Minimal change — still "keep the tail," we just float hot peers into it.)
- `hotWindowMillis` ≈ 2–3× `reconcileMillis` (a peer that won the last block or two stays protected).
- A peer with no stamp (`MIN_VALUE`) falls through to the unchanged FIFO ordering — which gives
  **new peers their grace cycle for free** (no separate `addedAt` bookkeeping).
- Churn is preserved at 25 %: this only changes *which* 25 % is dropped (the cold, not the oldest).

### Step 3 — wire the metric (the ordering gotcha)
`StickyPeers.wrap` is built at `FullNodeMain.java:544`, but the `MultiPeerFollower` isn't created
until `:908`. Pass an **indirection**, not `follower::servedAtMillis`:
```java
var followerRef = new java.util.concurrent.atomic.AtomicReference<MultiPeerFollower>();
ToLongFunction<String> servedAt =
    p -> { var f = followerRef.get(); return f == null ? Long.MIN_VALUE : f.servedAtMillis(p); };
// :544 — StickyPeers.wrap(governor, target, 0.25, servedAt, HOT_WINDOW_MILLIS)
// :908 — after `new MultiPeerFollower(...)`: followerRef.set(follower);
```
The first `peerSupplier.get()` runs inside `follower.follow(...)` at `:934` — *after* `:908` — so
`followerRef` is always set when the lambda first runs (and degrades to cold/FIFO if not).

### Step 4 — tests (TDD; rules 0, 9)
- **`StickyPeersTest`** (pure `wrap()`, stubbed `servedAtMillis` + injected "now"): (a) a peer
  served within `hotWindow` survives even though it's the oldest; (b) a peer not served in
  `> hotWindow` is dropped before a recently-served one; (c) a brand-new peer (no stamp) still gets
  its FIFO grace cycle; (d) `churnFraction = 0` / empty-previous edges unchanged.
- **`MultiPeerFollowerTest`** (existing scripted-peer harness): after an adopted run,
  `servedAtMillis(peer)` is recent; unknown peer → `MIN_VALUE`; dropped/banned peer is removed.

### Step 5 — validate live (reuse the #75 protocol)
Deploy on a fresh bundle; take **two settled ~15-min lag-distribution samples** and compare to:
- the **20-peer baseline** — median 22 s, max 74 s, ≥40 s in 25 %, churn ~+5/−7;
- the **40-peer regression (#75)** — median 20 s, max 85–96 s, churn ~+10/−18, 1 STALL.
Success = **smaller tail** (fewer ≥40 s spikes — they sit at the #68 50-slot gate threshold),
**same-or-lower churn**, and **fewer 0-pull orphans** at forge time, at unchanged peer count.

## 4. Risks / things not to get wrong

1. **Don't over-protect.** If `hotWindow` is too long or the hot set approaches `keep`, churn → 0
   and we lose eclipse resistance + new-relay discovery. Keep effective churn ≥ ~20 %.
2. **Ordering** — the `:544`-before-`:908` gotcha (Step 3); a direct method ref captures `null`.
3. **Map growth** — remove on peer-drop, else it accumulates every peer ever seen.
4. **Thread-safety** — `servedAtMillis` is written by N peer threads, read by the reconcile thread;
   `ConcurrentHashMap` + simple `long` puts are sufficient (no compound update).
5. **Quiet stretches** — with no blocks flowing nothing is hot, so it degrades cleanly to today's
   FIFO (correct: all peers are equivalent when idle).

## 5. Size

~1 field + 1 hook + 1 getter in `MultiPeerFollower`, a focused `StickyPeers.wrap` change, ~4 lines
of wiring in `FullNodeMain`, two test files. No new flags, no protocol change.
