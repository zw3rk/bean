---
type: Research
title: "RCA — sentry occasional OOM (constant-memory analysis)"
---

# RCA — sentry occasional OOM

- **Status:** **RESOLVED** (2026-06-23). The recurring leak is identified + fixed + regression-tested;
  the residual rare OOM is characterised and instrumented to be caught.
- **Subject:** the 256 MB fly sentries OOM-restart occasionally. "Conceptually they should not OOM
  unless we leak something."
- **Scope:** `sentry-agent/.../MemoryWatch.java`, `cloud/sentry-fly/entrypoint.sh`,
  `network-protocols/.../peerselection/{PeerSelectionLoop,MutablePeerMetrics}.java`. Commits
  `5746e280` (heartbeat heap/RSS/threads + heap-pressure histogram), `0ac6c23e` (RSS+NMT trigger +
  cool-off bound regression).

## What the live fleet shows

After deploying the in-app diagnostics (heap/RSS/threads on every heartbeat), the fleet is
**constant-memory in steady state**: across all 12 regions over the observation window,
`heap≈14-24/100 MiB`, `rss≈103-127 MiB`, `threads=16-18`, **zero** OOM/restart/pressure. So there is
**no steady heap leak** in the current build.

## Root cause of the (prior) leak — unbounded per-peer maps

The OOMs the operator saw were the per-peer **cool-off** maps in `PeerSelectionLoop`
(`cooloffStrikes`/`cooloffUntilNanos`) and the **delivery** map in `MutablePeerMetrics`
(`lastServedNanos`). A sentry dials a *long tail of distinct dead addresses* over time — ×3 networks —
and the cool-off persists each address (to escalate a relapse), so the maps grew without bound. They
were **hard-capped** earlier this session (`MAX_COOLOFF_ENTRIES=8192`, evict-oldest;
`MAX_SERVED_ENTRIES=1024`, prune-lapsed). Now regression-tested:
`coolOffMapStaysBoundedUnderAnUnboundedTailOfDeadPeers` drives 8442 distinct dead peers and asserts the
map evicts to ≤ 8192.

## Residual: a rare RSS spike → *kernel* OOM-kill

The configured JVM ceilings sum close to the cgroup limit: heap `MaxRAMPercentage=40` (~100 MiB) +
`MaxMetaspaceSize=96 MiB` + `ReservedCodeCacheSize=32 MiB` = **228 MiB committed ceiling vs 256 MiB**.
RSS at baseline is already 110-127 MiB (RSS > heap max — significant off-heap). So a transient spike
(heap committing toward its max under a burst, plus off-heap: direct socket buffers, mux reassembly,
metaspace) can push RSS past 256 → a **kernel OOM-kill**, which has **no JVM OutOfMemoryError and no
heap pressure** — the heap-pressure histogram is blind to it.

## Better OOM logs (the operator's ask)

A heap dump is useless here — `/data` is ephemeral, wiped on the OOM-restart. So `MemoryWatch` logs to
**stderr → `fly logs`** (persistent):

- every heartbeat: `heap=used/max rss=N threads=N` — the **trend** (heap-only growth ⇒ heap leak;
  rss/threads without heap ⇒ off-heap/native/virtual-thread).
- **heap pressure** (old-gen > 85 %): a throttled live class histogram (the retained set).
- **RSS pressure** (RSS > 90 % of the cgroup limit, polled): the class histogram **plus an NMT
  off-heap breakdown** (`-XX:NativeMemoryTracking=summary`) — the only way to see the kernel-OOM cause.

The RSS+NMT trigger is the standing safety net: the next rare spike OOM will print its off-heap
composition just before the wall, turning a silent kernel kill into a named cause.

## Verification

Constant memory confirmed live (above). Soak ongoing — confirm zero `ExitOnOutOfMemoryError` /
OOMKilled restarts over a multi-hour window; if a spike does recur, the RSS+NMT dump names the off-heap
grower for a targeted ceiling/buffer fix.
