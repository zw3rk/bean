---
type: Plan
title: "Relay/sentry/node follow-path dedup — tech-debt backlog (#58)"
---

# Relay/sentry/node follow-path dedup — tech-debt backlog (#58)

A grounded reuse audit (during the light-relay build, #58) of the three+ "follow an upstream over
N2N" code paths. **The serve side is genuinely well-shared; the follow side is where duplication
concentrated.** This doc records the findings + ranked extraction candidates so nothing is lost —
none of these block the relay, and the highest-payoff one touches consensus-critical code, so they
are deliberate follow-ups, not drive-by edits.

## What is already well-shared (do NOT re-do)

- **`RelayServer`** (`network-protocols/.../relay/RelayServer.java`) — the hardened inbound accept
  loop (conn caps, per-IP cap, slow-loris timeouts, violation logging) is used by **both** the relay
  (`RelayService.java`) and the sentry (`SentryInbound.java`). It was consciously lifted into
  `network-protocols` and parameterized (`perPeerReader`, `onPeerConnected/Disconnected`, injected
  `TxConsumer`, `servePeerSharing`) to be shared. Its own comment says so.
- Every per-protocol client/server (`Handshake`/`ChainSync`/`BlockFetch`/`KeepAlive`/`TxSubmission2`/
  `PeerSharing`), `Mux`, and the `ChainReader` / `TxConsumer` / `TxProvider` seams — single-sourced.
- `LoggingChainReader` (decorator, reused across inbound + outbound serve), the `peerselection`
  framework (`PeerSelectionLoop`/`ConnectionManager`/`MutablePeerMetrics`), `KeepAliveRtt`, and the
  `ChainDb.Block` value type — all reused, not forked.

## Deferred extraction candidates (ranked by payoff)

### 1. Shared `N2nFollowClient` — connect + handshake + keepalive + pipelined ChainSync + batched BlockFetch + reconnect  *(highest; OWNER-GATED)*

The pipelined ChainSync follow loop is **forked**, not shared, between the full node and the relay,
including the correctness-critical AwaitReply accounting:

- `NodeFollower.follow` loop `NodeFollower.java:297-377`; `flushBatch` `:424-512`; constants `:656-675`.
- `RelayFollower.syncInto` `RelayFollower.java:199-268`; `flushBatch` `:277-320`; constants `:59-65`.

They share the identical window-fill formula (`int target = (int) Math.max(1, Math.min(PIPELINE_DEPTH,
tip - received))`) and the identical "do **not** count `AwaitReply` as a reply" invariant
(`RelayFollower` even labels it *"the load-bearing accounting"*). The connect→handshake→spawn-keepalive
prologue is reimplemented at **6 sites** with no shared helper: `NodeFollower.java:195-205`,
`RelayFollower.java:113-123`, `SentryFollower.java:242-260`, `MultiPeerFollower.java:171-241`,
`CaptureConnectionManager.java:162-177`, `FromGenesisSync.java:989-998`.

**Extraction:** an `N2nFollowClient` in `network-protocols` taking a per-block **sink callback** — the
only variable part (NodeFollower validates+applies to the ledger + persists; RelayFollower does
`window.addBlock`; FromGenesisSync collects points then bulk-fetches; the sentry captures). The
dial/handshake/keepalive/pipeline/flush/reconnect skeleton is identical. `FromGenesisSync` already
factored the reusable `collectUnit(source, n, pipeline, toPoint)` static (`FromGenesisSync.java:942-976`)
— proof the pipeline math factors cleanly.

**Why deferred:** it rewrites the battle-tested `NodeFollower` (a consensus-critical path), so it must
land behind the replay/soak gate (the synthetic-soak discipline), not as a casual refactor. The real
risk it removes is the AwaitReply invariant living in two hand-maintained copies. **Greenlight
separately.** Folds in candidates #3 and #5.

### 2. The sentry's TWO capture loops are near-verbatim  *(sentry-scoped)*

`SentryFollower.followChain` (`SentryFollower.java:408-440`) and `CapturePeerConnection.followChain`
(`CapturePeerConnection.java:231-266`) are the same loop (so are `peerTip`/`emitHeaderSeen`/
`emitRollback`/`fetchAndEmitBody`/`periodicKeepAlive`); `CapturePeerConnection` labels itself *"lifted
from SentryFollower"*. Since `PeerSelectionOutbound` is the replacement for the hand-rolled
`PeerPool`+`SentryFollower` path, `SentryFollower` is dead-code-in-waiting. **Cheap win:** retire
`SentryFollower` once the framework path is proven, or factor a `CaptureFollow` helper. Sentry-only.

### 3. Shared await-change `VersionGate`  *(low risk, folds with #1)*

The monotone-version + `wait`/`notifyAll` "await change" idiom is hand-written 4×: `ChainDb.awaitTipChange`,
`WindowedChainReader.awaitTipChange`, `RelayTxForwarder.awaitChange`, `Mempool.awaitChange`. A tiny
`VersionGate` utility absorbs all four. Touches `storage` + `ledger-conway`, so a small cross-module
change — bundle with #1 or do standalone.

### 4. `TxProvider.entriesFrom` snapshot-paging  *(trivial)*

`RelayTxForwarder.entriesFrom` (`RelayTxForwarder.java:102-110`) duplicates `MempoolTxProvider.entriesFrom`
(`MempoolTxProvider.java:42-52`) — same snapshot→iterate-from-index→cap loop (RelayTxForwarder cites the
shared caveat). A shared default method on `TxProvider` would absorb both.

### 5. `periodicKeepAlive` copy-pasted 5×  *(free once #1 lands)*

Identical sleep→rotate-cookie→probe→swallow-on-drop in `NodeFollower`, `RelayFollower`, `SentryFollower`,
`CapturePeerConnection`, `FromGenesisSync` (+ inline in `MultiPeerFollower`). Folds into #1's helper.

### 6. `WindowedChainReader` vs `ChainDb`'s volatile fragment  *(documented; mostly wontfix)*

`WindowedChainReader` re-implements `ChainDb`'s recent fragment (deque + by-hash + by-number,
link-checked append, FIFO eviction, `tipVersion`/`notifyAll`, `recentCheckpoints`). The relay's stated
"relaxes ingest" difference is largely illusory (`ChainDb.addBlock` also only link-checks; validation
is in `NodeFollower` before the call). **But** the relay's header/body **split** genuinely differs:
the relay keeps *all* headers in RAM (k+margin) and bodies in a separate `BodyStore` (RAM **or** disk
— ADR-aligned off-heap), whereas `ChainDb.recent` holds headers **and** bodies in RAM for the volatile
k. So a full `ChainDb` reuse would *not* give the relay's off-heap-bodies / disk-free profile. The
defensible shared move is to factor the volatile-ring (deque + two indices + eviction + `tipVersion` +
`recentCheckpoints`) into `storage` and have both sit on it; the body store stays relay-specific.
Lower priority than #1.

## Body-store follow-ups (from the #58 cleanup)

- **Literal mmap.** `DiskBodyStore` uses positional `FileChannel` reads + the OS page cache (the proven
  `ImmutableDb` shape) — off-heap with the hot tip page-cached. A literal `MemorySegment` mmap of the
  sealed segments (as the LSM does, ADR-0022) is a possible read-path optimization (avoids the syscall
  + copy); not yet warranted.
- **Upstream-refetch alternative.** The `WindowedChainReader.BodyFetcher` hook is the *no-disk* way to
  bound body RAM (small cache + re-fetch cold bodies from the upstream). It needs a thread-safe upstream
  fetch (a dedicated BlockFetch connection, or serialized access to the follow channel) — deferred; the
  disk store covers the same goal without loading the upstream.
- **2-tier body cache.** A small RAM LRU in front of `DiskBodyStore` would save repeated page-cache
  reads of the hot tip under heavy fan-out. Optimization, not needed for correctness.
