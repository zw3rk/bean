---
type: Report
title: "Handoff - Relay serves an empty chain: swarm shared-window wipe (RCA + fix)"
---

# Handoff — Relay serves an empty chain: swarm shared‑window wipe (RCA + fix)

**Date:** 2026‑06‑30 · **For:** the relay engineer · **Severity:** high (the relay fleet serves an
empty chain, so producers' forged blocks do not propagate — the long‑standing "#33 relay diffusion"
blocker). **Owner layer:** the **relay app** (`node-app/.../relay/`), NOT the producer, NOT fly.

---

## TL;DR

Every relay machine shares **one** `WindowedChainReader` between the producer feed, the inter‑machine
**swarm**, and the public fan‑out. The swarm follower **wipes that shared window**
(`window.rollbackTo(Point.ORIGIN)`) whenever a sibling machine replies `IntersectNotFound`, and rolls
it on any sibling `RollBackward`. In the full mesh this **cascades**: one momentarily‑empty or
tip‑drifted machine makes everyone following it throw away the real (producer‑filled) chain, and they
in turn serve `IntersectNotFound(tip=ORIGIN)` to *their* followers — the whole fleet empties within a
single ~5 s reconcile. `relayProbe` then reads the empty tip back as `relayTipSlot=-1`.

**The fix is relay‑app‑side and bounded: make swarm follow additive‑only.** The producer‑side #33
backfill (already deployed) is correct but fixes the wrong layer; the swarm‑side wipe was never fixed
(this is the "swarm thin‑window deferred" item in memory `relay-empty-window-nonarchival`).

---

## Symptom

- `relayProbe <relay> <public-port> <magic>` → `carriesOurChain=false relayTipSlot=-1`.
- Producer's forged blocks are not pulled: on the producer's `forge-diffusion-<net>.csv`,
  `n_pulls=0` and `ready_consumers=0` for most forges.
- Relay log, repeatedly:
  ```
  mux[in /[fdaa:…]:…] terminated PEER after ~386 ms (2 SDUs, 302 bytes):
    MuxException: bearer reached end of stream (peer closed) after 0/8 bytes
    [hs.r r1/s1@386ms  cs.r r1/s1@193ms  …]
  ```
  i.e. handshake completes, chain‑sync exchanges **one** message, then the stream ends.
- Fly proxy (a red herring — see Exonerations): `could not proxy TCP data … tcp-backhaul: unexpected
  end of file`.
- A steady drip of `[violation] HANDSHAKE_REFUSED detail=no common version with network magic 2`
  (a **separate, benign** issue — see Exonerations).

---

## Root cause (verified against source + live logs)

### The aliasing — one window, three writers
`RelayService` constructs a single `WindowedChainReader` and hands the **same object** to every path:

| Path | File:line |
|---|---|
| the one window | `RelayService.java:148` (`new WindowedChainReader(...)`) |
| **swarm** (`RelaySwarm`) gets it | `RelayService.java:152‑153` |
| producer‑feed listener (`RelayUpstreamListener`) gets it | `RelayService.java:193‑200` |
| public fan‑out (`RelayServer`) serves from it | `RelayService.java:159‑167` |
| `start()` runs swarm **and** the producer listener concurrently against it | `RelayService.java:208‑212` |

Every machine runs the swarm in **full mesh** and follows **all** siblings
(`RelaySwarm.manage()` loops `peers.peers()`, `RelaySwarm.java:84‑138`); the fly entrypoint forces
`swarm` into every network spec (`cloud/relay-fly/entrypoint.sh:67`).

### The destructive writes — swarm follow clears/rolls the shared window
`RelayFollower.syncHeadersInto` (the swarm header‑follow, `:286‑365`) mutates the shared window
destructively on a sibling's say‑so:

```java
// :292
ChainSyncMessage intersect = chainSync.findIntersect(checkpoints);
// :293‑300  — IntersectNotFound  ⇒ WIPE the whole shared window, then re‑anchor at the sibling's tip
if (intersect instanceof IntersectNotFound notFound) {
    window.rollbackTo(Point.ORIGIN);                       // <-- :294  DESTROYS the producer-filled chain
    Point peerTip = notFound.tip().point();
    if (peerTip.isOrigin()) return 0;
    intersect = chainSync.findIntersect(List.of(peerTip)); // re-anchor at the sibling
}
…
// :343‑357  — a sibling RollBackward ⇒ roll the shared window to the sibling's point
case RollBackward rollBackward -> {
    if (cursorPositioned) { window.rollbackTo(rollBackward.point()); … }  // <-- :345
    else                  { window.rollbackTo(rollBackward.point()); … }  // <-- :353
}
```
`WindowedChainReader.rollbackTo(ORIGIN)` clears the whole deque + indices
(`WindowedChainReader.java:204‑213`). A sibling replies `IntersectNotFound` whenever its window does
not overlap mine — i.e. it just started, was just wiped, or its tip‑forward window drifted past mine.
Because the window is the **same object** the producer feed filled, my swarm follow of a
non‑overlapping sibling throws away the real chain.

### The cascade
Once a machine's window is empty, `WindowedChainReader.findIntersect` refuses an origin offer
(`:285`, `holdsGenesis()` is false for a tip‑forward window) and returns `IntersectNotFound(tip=ORIGIN)`;
the follower cleanly returns 0 after the single `findIntersect` (`RelayFollower.java:186‑190`,
`:296‑298`). That single exchange‑then‑close **is** the relay log's `cs.r r1/s1 … 2 SDUs`. Every
machine following that now‑empty machine wipes itself the same way (`:294`) → **mesh‑wide wipe inside
one ~5 s reconcile cycle.** `relayProbe` does exactly one `findIntersect` (`RelayProbeMain.java:51‑53`)
and reads the empty tip → `relayTipSlot=-1`.

The only **safe** write in this method is `window.addHeader(...)` (`:334‑341`), which is link‑checked
(`WindowedChainReader.java:178‑183` returns false for a non‑linking header). That is the property the
fix leans on.

---

## Evidence (live, 2026‑06‑30)

- **Steady state works** — before a cascade, sibling→ingress follows ran **29–61 min** carrying real
  data: `iad/sin/nrt/syd → fra` moved 238 KB / 238 KB / 638 KB / 623 KB over ~1,733,000 ms; one
  `nrt → fra` ran **3,660,586 ms (~61 min), 1.77 MB, `cs.i r804/s641`**. So the relay propagates fine
  **until** the wipe fires.
- **Synchronized wipe at 11:35:48Z** — every `fra↔sibling` 6PN link terminated in the **same second**,
  then every one re‑synced **empty** (`cs.r r1/s1` / `cs.i r1/s1`). A synchronized, fleet‑wide empty
  is the cascade's signature.
- `fra` = machine `185743da94d308` (6PN `…1c2:e67d:3c45:2`) is the producer‑fed ingress the other four
  follow.

---

## What is NOT the cause (exonerations)

- **Not the producer.** The producer's chain advances monotonically (`[multipeer] adopted run … tip
  block 4881965 → 4881984`, no rollback/reorg/re‑fold), and its `--relay` feeds are stable (no
  termination line across thousands of log lines). The producer #33 backfill is present and working
  (`FullNodeMain.java:191`, `ChainDbChainReader.java:98,112‑118`).
- **Not the fly proxy.** The inter‑machine **swarm runs over fly 6PN, which bypasses the anycast proxy
  entirely**, yet shows the identical wipe pattern. The proxy `unexpected end of file` is just the
  proxy observing the app close its end.
- **Not OOM / restart.** `fra` JVM `VmHWM 120 MB` (under the ~150 MB kill line on the 256 MB VM),
  `/proc/uptime ≈ 110 min`, no fly machine event since launch.
- **Not the 471 ms producer→relay drop.** That is a **boot transient**: the producer's first dial,
  before its `ChainDb` finished loading, answered `IntersectNotFound(tip=ORIGIN)`; the relay's
  `syncInto` returned 0 and closed (`RelayFollower.java:186‑190`). It **self‑healed** on the next
  reconnect (stable thereafter; `RelayUpstreamClient.serve` then parks on `mux.isClosed()`,
  `:88‑94`).
- **The `magic 2` refusals are a separate, benign issue.** Seen only on **iad**, from `172.16.14.234`
  (a fly **edge‑proxy** address, 172.16/12 — not a 6PN swarm peer, not the producer): a **preview
  (magic 2)** client reached iad's **preprod (magic 1)** listener via the shared anycast IP. It is
  refused at handshake with zero chain impact. (Likely a preview scanner hitting the preprod fan‑out
  port on the one anycast IP.) Fixing it does **not** fix the empty chain.

---

## The fix (relay‑app side)

**Principle: the swarm follow must be additive‑only. A swarm sibling is never an authority over the
shared, producer‑filled window — only the single trusted producer feed (`syncInto`) may roll/clear
it.** `addHeader` is already link‑checked, so "extend‑only" is inherently safe.

In `RelayFollower.syncHeadersInto`:

1. **`IntersectNotFound` (`:293‑300`):** remove the `window.rollbackTo(Point.ORIGIN)` and the
   re‑anchor‑at‑`peerTip` step. On `IntersectNotFound`, **drop the peer this cycle** (`return 0`)
   without mutating the window. A sibling that can't intersect our window simply can't help right
   now; the producer feed keeps the chain, and the sibling is retried next reconcile once one of us
   has advanced.
2. **`RollBackward` from a sibling (`:343‑357`):** do **not** `rollbackTo` the shared window. The
   cursor‑positioning `RollBackward` to the intersect needs no roll — let the subsequent
   `RollForward`s extend from our tip (`addHeader` rejects anything that doesn't link, so headers
   at/below our tip are harmless no‑ops and headers above extend). A `RollBackward` to a point below
   our tip means the sibling diverged → **drop the peer** (`return added`), don't roll.
3. **Keep all `rollbackTo`/clear authority in `syncInto` only** (the producer feed — the single source
   of rollback truth). Do not share that authority with swarm followers.

> Bookkeeping note: the request‑loop's `received`/cursor accounting (`:305`, `:312`, `:333`, `:356`)
> is yours to keep consistent once the rolls are removed — the intent is "never let `received` go
> backwards from a sibling." Validate against `WindowedChainReader`'s linking semantics
> (`:178‑183`, `:204‑213`, `:270‑289`).

**Cleaner long‑term structure (optional, your call):** give swarm followers an **additive‑only view**
(a thin `WindowedChainReader` wrapper whose `rollbackTo` is a no‑op/guard) that is *distinct* from the
upstream‑owned window, or stage swarm headers and merge only linking extensions. The minimal change
above stops the cascade; the wrapper makes the invariant unbreakable by construction.

---

## Test plan (please add before/with the fix — TDD)

- **Regression (the core invariant):** a stub swarm sibling that replies `IntersectNotFound` (or
  `RollBackward` to a point below tip) must **NOT** empty a producer‑filled window. Build a
  `WindowedChainReader`, fill it with a producer chain (e.g. blocks 1..100), run `syncHeadersInto`
  against a fake `ChainSyncClient` that returns `IntersectNotFound(tip=ORIGIN)`, and assert the window
  still holds 1..100 (today it holds nothing). Place under `…/relay/regression/`.
- **Positive:** a sibling that is **ahead** (has our tip + more) extends the window forward
  (`addHeader` count > 0, no loss).
- **Negative:** a sibling on a **fork** (non‑linking headers) is rejected with **no** window mutation.
- **Cascade (integration, optional but valuable):** two in‑memory `RelayService` windows in a mesh
  where one starts empty — assert the non‑empty one is never wiped by following the empty one.

---

## Deploy + verify

1. Rebuild the relay bundle: `make dist-relay` (installDist → `cloud/relay-fly/node-app`; pure JDK,
   `--relay-mode` loads no native crypto).
2. `make relay-fly-deploy` (fly builds the image remotely + rolls the fleet).
3. Verify: `make relay-fly-status` (all machines `started`), then from a producer host
   `gradle :node-app:relayProbe -PprobeArgs="149.248.207.219 3001 2"` (preview) and
   `… "149.248.207.219 3002 1"` (preprod) → expect `relayTipSlot ≈ the producer tip`, NOT `-1`.
4. Confirm propagation on the producer: `forge-diffusion-<net>.csv` `n_pulls` should climb off 0 on
   the next forges.

---

## Open questions (not blocking the fix)

- **The exact first domino** at 11:35:48Z (which machine drifted/emptied first to start the cascade)
  isn't resolvable from `fly logs` tail alone. A one‑line log at every `syncHeadersInto` `rollbackTo`
  (pre‑fix) or a per‑machine `relayProbe` loop against each 6PN address would catch a wipe in the act
  and confirm the order. Not needed to land the fix.
- **Which preprod listener** (3002 fan‑out vs 4002 upstream) the `magic 2` client hits — the
  `[violation]` line doesn't tag the local port. Add the listener port to that log line to pin it
  (cosmetic; separate from the empty‑chain bug).

---

## Key references

- `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayFollower.java` — `syncHeadersInto`
  `:286‑365` (the bug: `:294`, `:345`, `:353`; the safe write: `:334‑341`); `syncInto` (producer
  feed, keeps rollback authority).
- `…/relay/RelayService.java` — shared window `:148`, wiring `:152‑153`, `:159‑167`, `:193‑200`,
  `:208‑212`.
- `…/network/protocols/.../WindowedChainReader.java` — `rollbackTo` `:204‑213`, `addHeader`
  link‑check `:178‑183`, `findIntersect` origin‑refusal `:270‑289` (`:285`).
- `…/relay/RelaySwarm.java` `:84‑138` (mesh follow); `…/relay/RelayProbeMain.java:51‑53`;
  `…/relay/RelayUpstreamClient.java:88‑94`.
- `cloud/relay-fly/entrypoint.sh:67` (swarm forced into every net); `cloud/relay-fly/fly.toml`
  (4 raw‑TCP services — correctly configured, **not** implicated).
- Memory: `relay-empty-window-nonarchival` (producer‑side #33 fix landed; "swarm thin‑window
  deferred" = THIS defect).
</content>
