---
type: Research
title: "RCA — sentry occasional OOM (constant-memory analysis)"
---

# RCA — sentry occasional OOM

- **Status:** **RESOLVED** — the residual rare OOM (below) was root-caused + fixed 2026-06-24; see
  **§Update 2026-06-24** at the end, which is the definitive account and **corrects** the "Residual"
  section's assumptions (the JVM was NOT sizing the heap at `MaxRAMPercentage`, and the RSS watcher was
  not arming). The 2026-06-23 cool-off-map fix below still stands.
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

---

## Update 2026-06-24 — the residual kernel-OOM, root-caused with a live NMT (definitive)

The residual RSS-spike OOM **did** recur (e.g. `iad`/`ord` `exit_code=137, oom_killed=true`). Pulling
a **live NMT summary + full-GC class histogram** off a warmed sensor via `jattach` (the image is
`temurin:25-jre`, no `jcmd` — see [mainnet-peer-discovery.md](mainnet-peer-discovery.md) §tooling for
the `sftp jattach` trick) settled it. Four corrections/findings:

1. **It is a Firecracker microVM with no in-guest cgroup limit, and only ~207 MiB usable.** A "256mb"
   fly machine exposes `/proc/meminfo` **MemTotal ≈ 207 MiB** (kernel + Firecracker eat ~49). There is
   **no cgroup memory limit** inside the guest (`/sys/fs/cgroup/memory.max = max`), so:
   - the JVM's `-XX:+UseContainerSupport` can't detect a limit, and
   - `MemoryWatch`'s RSS-pressure watcher (gated on `cgroupMemoryLimitBytes() > 0`) **never armed** —
     which is why no NMT/histogram dump preceded the kills. Fixed: `effectiveMemoryLimitBytes()` falls
     back to `/proc/meminfo` MemTotal.
2. **`-XX:MaxRAMPercentage` was SILENTLY IGNORED** (so the "Residual" section's "~100 MiB heap" was
   right by accident, wrong by mechanism). On a VM this small the JVM applies **`MinRAMPercentage`
   (default 50 %)**, not `MaxRAMPercentage` → `MaxHeapSize ≈ 104 MiB` (verified on the VM with
   `-XX:+PrintFlagsFinal`, identical with/without a `-XX:MaxRAM` pin). So #83's "40→30 %" never took
   effect. **Use an explicit `-Xmx`.**
3. **The kernel kills at java anon-rss ≈ 150, not ~207** (page cache + the fly init + the 3 raw-TCP
   inbound proxies take the rest). So the 90 %-of-MemTotal trip (186) sat *above* the real ceiling →
   dropped to **65 %**, with a 10 s poll.
4. **There is NO object leak (the operator's original hypothesis is disproved for this build).** The
   full-GC **live set is ~10 MiB** of mundane JDK objects (`byte[]`, `String`, `Class`, `java.net.http`
   hpack); no `MuxChannel`/peer/connection pile-up; virtual-thread stacks negligible (257 `StackChunk`,
   0.4 MiB). The "grows over time" is **committed-but-empty heap**: SerialGC ratchets the heap toward
   `-Xmx` on transient block/tx byte-array churn and **never returns it** (default
   `MaxHeapFreeRatio=70` never shrinks) → **77 MiB committed for 10 MiB live**, the bulk of the climb
   from ~110 (cold) to ~150 (OOM). NMT total ≈ 133 ≈ RSS (MALLOC_ARENA_MAX=1 already killed glibc
   waste); the native side is modest + stable: code 17 + metaspace 13 + CDS 13 + symbol/other/thread
   ~13 ≈ 56 MiB.

**Fix (config only, no app code — `cloud/sentry-fly/entrypoint.sh` + `MemoryWatch`):**
`-Xmx64m` (6.4× the 10 MiB live set; > the garbage-inflated ~54 MiB peak-used) caps java-rss at
~64 + 56 = **~120, a 30 MiB margin under the ~150 ceiling**; `-XX:MinHeapFreeRatio=5
-XX:MaxHeapFreeRatio=20` make SerialGC give empty heap back so committed tracks live; plus the
`MemoryWatch` MemTotal fallback + 65 % trip so the early-warning NMT dump actually arms.

**Verified live across all 12:** RSS **150 → ~100–129**, heap cap `/61`, no OOM, capture unaffected
(`spool-dropped=0`). The structural win: heap can no longer ratchet toward 150 (hard-capped at 64), so
the runaway is eliminated, not merely nudged.
