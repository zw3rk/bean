---
type: Research
title: "Catch-up OOM + fastForward walk-storm — RCA, fix, recovery (#174)"
---

# Catch-up OOM + fastForward walk-storm — RCA, fix, recovery (#174)

A far-behind bean producer (Preview, ~3.5 days behind after a stale-peer stall) **could not
restart-recover**: every restart OOM'd during the bulk catch-up. Fixing the OOM then exposed a
second issue — a CPU **walk-storm** — that also blocked the catch-up. Both trace to the same method.
Recovery was via a re-snapshot to the current tip; the general fix (the tip-nonce cache) remains a
documented future hardening.

## Symptom

- Producer wedged ~3.5 days behind (originally a stale-peer / no-fresh-peers stall — the exact thing
  adoption-latency Part B addresses). On restart it resumes from the lagging UTxO overlay and must
  bulk-catch-up the backlog.
- Default 4 GB heap OOMs; even **10 GB fills without the tip advancing**; both the production bundle
  and the adoption-latency bundle OOM identically → not the pipelining.

## RCA method — our own HPROF tooling (MAT/visualvm unavailable headless)

`jmap -histo:live` during the catch-up vs steady state isolated the **accumulator class**: **4.48M
`chainsync.BlockHeader` + 30.4M backing `byte[]` (5.44 GB)** during catch-up, ≈0 at steady state —
~2× the entire chain's block count.

The **retainer** was named with an in-repo two-pass HPROF referrer-analyzer we built —
[`scripts/hprof/HprofReferrers.java`](../../../scripts/hprof/HprofReferrers.java) (no MAT needed;
compiles + runs on the dist bundle's JDK). Two hops:

```
BlockHeader  →  [Ljava/lang/Object;  (8 arrays)  →  7 × java.util.ArrayList
```

i.e. ~7 `ArrayList<BlockHeader>`, each holding ~325k headers. Code-reading confirmed:
`MultiPeerFollower.fastForwardToAnchor` — called **on every peer connect**, to evolve a fresh
`PeerHeaderValidator`'s nonce/opcert state to the candidate-fragment anchor — walked the entire
settled chain into a `List<BlockHeader>`, decoding every header. With ~20 ledger-peers connecting
during a far-behind catch-up, N concurrent connects each materialised the full chain → heap
exhaustion. (Ruled out by reading the code: block bodies — BlockFetch batched at 64; candidate
fragments — `CandidateFragment` is a bounded sliding window ~k=2160 and freed on churn.)

## Fix (OOM) — `f451b8a36`

`fastForwardThrough` already takes an `Iterable<BlockHeader>` and folds-then-discards each header, so
the fix is a lazy stream: `trustedHeaderStream(next, anchorHash)` decodes one header per `next()` and
never materialises the chain → **O(1) memory** regardless of chain length, identical headers/order,
stops after the anchor. Tests: `Regression_174_catchup_header_materialization_oom` (3) — yields in
order + stops at anchor (+), and **lazy**: consuming 3 of a 1000-block chain touches O(3) blocks, not
all N (− / the regression). Deployed → **0 OOMs**, heap 1.5–2.6 GB.

## Second issue the fix exposed — CPU walk-storm

`fastForwardToAnchor` still *walks* the settled chain (snapshot→anchor, ~319k blocks) per peer
connect in **O(chain) time**. Thread dump under load: 5 peer threads in
`fastForwardToAnchor → fastForwardThrough → ChainDb.next` → **574 % CPU, tip stuck**. 24 peers =
walk-storm (CPU-stuck); 4 peers = back to the stale-peer stall (idle-stuck).

## Recovery — re-snapshot to current (sidesteps the walk-storm)

`fastForwardToAnchor` is a **no-op when the anchor == the chain's start** (the snapshot point). So a
producer freshly snapshotted near the live tip has peers intersecting at its start → no walk → no
storm, even at 20 peers. Recovery: downloaded a current (epoch-1340) Mithril snapshot **directly on
the production host** via the bundle's `SnapshotMain` (`BEAN_MAIN=com.zw3rk.bean.node.SnapshotMain
… --network preview --db <dir>` — no transfer), wiped only the stale preview overlay, restarted the
fixed bundle at the new slot. Result: at the live tip, 20 peers, 0 OOM, CPU ~1 core, forging.

## Future hardening (not blocking)

1. **Tip-nonce cache** — the `fastForwardToAnchor` Javadoc flagged it as the deferred optimisation:
   evolve the shared anchor's validator state **once** and reuse across peers (they all intersect at
   our tip), so a *far-behind* producer can catch up without the walk-storm. HIGH-RISK (caches
   consensus validator nonce/opcert state — a wrong restore mis-validates headers → fork); needs a
   careful design + a cache-vs-walk state-equivalence regression test.
2. **Turbo from-genesis bootstrap** — the principled, Mithril-independent path (CLAUDE.md's default:
   sync from genesis; Mithril a fallback). With ed25519-batch verify + the off-heap LSM UTxO, worth
   validating as the long-term bootstrap.
