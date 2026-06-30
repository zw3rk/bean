---
type: Plan
title: "DNS resolver isolation, tightening & instrumentation"
---

# DNS resolver isolation, tightening & instrumentation

**Status:** proposed (2026-06-30) · **Origin:** the #104 forge-leap RCA traced a (secondary,
already-bounded) contention source to ledger-peer DNS resolution pinning the shared virtual-thread
carrier pool. This plan removes that contention *structurally*, makes the timeout data-driven
("if we can't resolve quick enough it's not interesting"), and adds the latency observability we
currently lack.

## Problem

The ledger-peer governor re-resolves ~40 sampled on-chain relays **every 60 s** (`--ledger-peers`,
`MultiPeerFollower`/`GovernorPeerProvider`). Four defects compound:

1. **Shared carriers (the contention).** `LedgerPeerDiscovery.RESOLVE_POOL` is a
   `newVirtualThreadPerTaskExecutor()` (`LedgerPeerDiscovery.java:57`), so resolution runs as virtual
   threads on the **common ForkJoinPool carriers** — the same carriers bean's hundreds of network VTs
   (ChainSync/BlockFetch/KeepAlive/serve) share. A blocking **native** `InetAddress.getAllByName`
   **pins** its carrier (a native call can't unmount a VT), so concurrent dead-relay lookups starve
   everything — historically a 33–35 carrier explosion on an 8-core box.
2. **Doubled carrier cost.** `SystemDnsResolver.withTimeout` *itself* spawns a throwaway VT per
   lookup (`SystemDnsResolver.java:76`) — nested under the `RESOLVE_POOL` VT — so each relay lookup
   consumes **two** carriers and there are **two** timeout layers (5 s per-lookup `DNS_TIMEOUT_MILLIS`
   + 8 s per-round `DEFAULT_OVERALL_BUDGET_MILLIS`).
3. **Slow by default.** 5 s/8 s waits are tuned to "tolerate one dead relay's full OS-resolver
   timeout." For a node that just wants a few fresh peers from a large pool, a relay that doesn't
   answer in hundreds of ms is uninteresting — we should drop it and move on.
4. **No observability.** There is **no resolution-latency instrumentation** (verified: the only
   `nanoTime` in the path is the round deadline + peer-quality metrics). We cannot set a sensible
   timeout because we have **no p50/p99** for how fast healthy relays actually resolve.

`#129` already bounded the *explosion* (a `Semaphore(8)` + the 8 s round deadline), so this is **not
urgent** (lower priority than #33 relay diffusion) — but the design still leaks onto the carriers,
waits seconds, and flies blind.

## Goals / non-goals

- **G1** DNS resolution never touches the shared carrier pool (the forge thread + network VTs are
  immune to dead-relay blocking).
- **G2** The per-lookup timeout is **tight and data-driven** (≈ p99 of healthy resolutions + margin),
  not 5 s.
- **G3** Per-lookup latency + outcome (resolved/empty/timeout) + cache hit-rate are observable
  (p50/p99/p999, a `dns-metrics-<net>.csv`).
- **G4** A single coherent timeout/thread policy (collapse the nested VT + dual timeout).
- **Non-goals:** changing *which* relays the governor samples (a separate concern); the static
  `--peers` startup resolution (rare, one-shot — fine as-is).

## Current architecture (files to touch)

| Component | File | Role |
|---|---|---|
| `DnsResolver` | `…/peerselection/DnsResolver.java` | iface: `List<PeerAddress> resolve(RelayAccessPoint)` |
| `SystemDnsResolver` | `…/peerselection/SystemDnsResolver.java` | JDK `getAllByName` (A/AAAA) + JNDI (SRV); `withTimeout` throwaway-VT; 5 s; cap 16/name |
| `CachingDnsResolver` | `…/peerselection/CachingDnsResolver.java` | TTL cache (10 m pos / 2 m neg); low reuse (random sampling) |
| `LedgerPeerDiscovery` | `…/peerselection/LedgerPeerDiscovery.java` | round: `RESOLVE_POOL` (VT) + `Semaphore(8)` + 8 s deadline (`resolveAll`) |
| wiring | `node-app/.../FullNodeMain.java`, `…/p2p/GovernorPeerProvider.java` | constructs the resolver chain |

## Design principles

1. **Measure before tuning** — TP-1 (instrument the *current* resolver) ships first; its live
   p50/p99/timeout%/cache-hit% set TP-2's pool size and TP-3's timeout. No guessed constants.
2. **Isolate, don't just bound** — a dedicated platform-thread pool (not the shared carriers) is the
   structural fix; the `Semaphore(8)` becomes redundant (a fixed pool *is* the bound).
3. **A tight wait ≠ a cancel** — `getAllByName` is uninterruptible, so a tight *wait* drops the
   *result* fast but the lookup still runs to the OS timeout on its (now dedicated) thread. The
   dedicated pool *absorbs* that; only TP-4 (non-blocking client) truly cancels. TP-4 is **gated** on
   whether TP-2+TP-3 leave residual pinning that the data says matters.

---

## Task packages

### TP-1 — Resolver latency + outcome instrumentation  *(data first; do this first)*
**Goal:** know the real distribution so TP-2/3 are data-driven.
- [ ] `InstrumentedDnsResolver` (decorator over `DnsResolver`) records per-`resolve`: wall-nanos,
      outcome ∈ {resolved, empty, timeout}, and cache hit/miss (wrap *outside* `CachingDnsResolver`
      for hit-rate, *inside* for raw lookup latency — wrap at both layers or thread a hit flag).
- [ ] Percentile sink: reuse `LatencyStats` if it exposes percentiles; else a small fixed-bucket
      log-scale histogram (buckets 0,1,2,5,10,…,5000 ms) — pure, unit-testable, no per-sample alloc.
- [ ] Periodic emit (per reconcile or 60 s): a `dns-metrics-<network>.csv` row +
      a one-line log: `p50/p99/p999, n, timeout%, cache-hit%, round_ms`.
- [ ] **TDD:** synthetic latencies → asserted p50/p99; outcome classification (resolved/empty/
      timeout) from stubbed resolvers; histogram boundary cases (empty, single, all-in-one-bucket).
- [ ] **Acceptance:** deploy to preview+preprod; collect ≥1 h; **read p50/p99/timeout%/cache-hit%**.
- **Output that gates the rest:** the p99 of *successful* lookups → TP-3 timeout; the peak concurrent
  in-flight (incl. dead) → TP-2 pool size; the cache-hit% → whether the cache is even worth keeping.

### TP-2 — Dedicated resolver thread pool + collapse the nested VT/timeout  *(the isolation; G1,G4)*
**Goal:** DNS off the shared carriers; one thread + one timeout policy.
- [ ] `LedgerPeerDiscovery.RESOLVE_POOL`: `newVirtualThreadPerTaskExecutor()` → a **dedicated fixed
      platform-thread pool** `Executors.newFixedThreadPool(N, daemon factory "dns-resolver-%d")`,
      N from TP-1 (start 4–8).
- [ ] Remove the inner throwaway-VT in `SystemDnsResolver.withTimeout` **for the round path**: run
      `getAllByName`/JNDI **directly** on the dedicated thread; the timeout becomes the round-level
      `future.get(perLookupMs)` on the pooled task. One thread, one wait. (Keep a thin `withTimeout`
      for the rare static-peer path, or route it through the same pool.)
- [ ] Drop the now-redundant `Semaphore(8)` (the fixed pool bounds concurrency); keep the round
      deadline as the *overall* cap.
- [ ] **TDD:** resolution runs on `dns-resolver-*` threads (assert via injected factory), never the
      common pool; concurrency ≤ N; a stubbed "dead" relay (sleeps > timeout) pins only a pooled
      thread and the round still returns within the deadline; result set unchanged vs the old path.
- [ ] **Acceptance:** stress harness (≫N dead relays) → common-pool carrier count **flat** (jcmd
      thread snapshot before/after); a co-running forge loop shows **no** added wake jitter.

### TP-3 — Data-driven tight timeout  *(the speed; G2)*
**Goal:** drop the slow/dead tail fast.
- [ ] Set per-lookup wait = TP-1 p99(success) + margin (expect ~300–800 ms; **not** 5 s), a named
      constant + optional `--dns-timeout-ms` override. Round deadline ≈ per-lookup (the pool
      parallelizes) — reconcile so there is ONE intended bound, not 5 s nested in 8 s.
- [ ] Optionally lower the OS/JDK resolver timeout where controllable (JNDI `timeout.initial` already
      set; for `getAllByName` evaluate `sun.net` props — limited; real cancellation is TP-4).
- [ ] **TDD:** slow relay (> timeout) dropped at the tight bound; fast relay resolved; with TP-1's
      histogram, the long tail no longer appears in `round_ms`.
- [ ] **Acceptance:** live `round_ms` p99 ≈ the tight timeout (not 8 s); **peer pool still fills**
      (oversample compensates for the dropped tail — verify established-peer count holds).

> TP-2 + TP-3 ship together (one deploy, one flag) — isolation without tightening still wastes
> seconds; tightening without isolation still pins carriers.

### TP-4 — Non-blocking DNS client (true cancellation)  *(GATED on TP-1/2/3 residual; G1 hard mode)*
**Goal:** a tight timeout that actually STOPS the work — zero lingering threads even at 100% dead.
- [ ] Decision: **dnsjava** (Apache-2.0, vetted — precedent: commons-compress/zstd-jni for the
      Mithril codec, ADR-0014) vs a hand-rolled UDP client (A/AAAA + TCP-fallback + EDNS + CNAME — DNS
      is fiddly; higher bug surface). Recommend dnsjava unless dep-minimalism vetoes it → then a
      narrowly-scoped UDP-only client with system-resolver fallback.
- [ ] Real socket timeout → cancel by closing the socket; no native pin, no ~5 s residual.
- [ ] **TDD:** a slow lookup cancels with **no** surviving thread (assert pool idle right after the
      timeout); **differential** vs `getAllByName` for a corpus of live relays (same address set);
      SRV parity.
- [ ] **Acceptance:** 100%-dead-relay round → dedicated-pool thread count returns to idle
      immediately (vs ~OS-timeout with TP-2 alone).
- **Gate:** only build TP-4 if TP-1 data + TP-2/3 soak show the *absorbed* dead-relay backlog still
  causes pool clogging or measurable jitter. If the dedicated pool comfortably soaks it, TP-4 is
  deferred.

### TP-5 — Flag, roll-out, soak
- [ ] Flags: `--dns-resolver-threads N`, `--dns-timeout-ms` (defaults = the new pool + tight timeout).
- [ ] Roll out behind the flag → preprod first (forge-free), then preview; keep `dns-metrics` on.
- [ ] **Acceptance (multi-hour):** common-pool carrier count flat; established-peer count healthy;
      `round_ms` tight; **zero** DNS-attributable forge wake jitter; `dns-metrics` p50/p99 stable.

---

## Rollout order & gates

```
TP-1 (instrument) ──ship──► collect ≥1h ──► READ p50/p99/timeout%/cache-hit%/peak-inflight
        │
        ├─► TP-2 (dedicated pool, N = peak-inflight)  ┐
        │                                             ├─ ship together ─► TP-5 soak
        └─► TP-3 (timeout = p99 + margin)             ┘        │
                                                               └─ if residual pinning matters ─► TP-4 (non-blocking)
```

## Risks & decisions

- **Timeout too tight → too few peers.** Mitigate: the governor already *oversamples*; verify the
  established-peer count holds in TP-3 acceptance; the tight timeout only drops relays slower than
  p99, which are unlikely to be good upstreams anyway.
- **Pool undersized → clogging.** N is data-driven (TP-1 peak concurrent incl. dead). If dead-relay
  rate is high, either raise N or escalate to TP-4 (the proper fix).
- **dnsjava dependency.** Adds a runtime dep to `network-protocols`. Weigh vs hand-rolled UDP. Decide
  in TP-4 with data in hand; an ADR if we take dnsjava.
- **Cache may be near-useless** (random sampling → low reuse). TP-1's cache-hit% decides whether to
  keep `CachingDnsResolver` or drop it (simpler).

## Why this is correct-by-construction

The forge thread is a platform thread; the network mini-protocols are VTs on the common carrier
pool. Today DNS shares that pool and pins it (native, uninterruptible). Moving DNS to its **own**
platform-thread pool makes the blocking *physically unable* to touch the carriers — the property we
want holds structurally, not by tuning a bound. The tight timeout + instrumentation make the
remaining behaviour fast and observable; TP-4 only matters if the absorbed dead-relay residue is
itself a problem, which the data will tell us.
