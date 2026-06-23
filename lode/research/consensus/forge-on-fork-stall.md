---
type: Research
title: "Forge-on-fork orphans + deep reorgs — the fetch-under-selectionMonitor stall (#125)"
---

# Forge-on-fork orphans + deep reorgs — the fetch-under-lock stall (#125)

**Status:** root-caused + proven (2026-06-22). Fix staged (#127, bound the reorg fetch budget).
Supersedes the "mayForge gate / low stake" framing in memory `forge-on-fork-root-cause` and is the
same root cause as the #124 forge-loop leaps.

## Symptom

On the live Preview producer, forged blocks **intermittently orphan** — classified `height_battle`
(a different block wins bean's height). Same epoch, back to back: BEAN8 4408398 **orphan**, JAVA2
4408424 **orphan**, JAVA2 4408617 **land**, BEAN8 4408684 **land**. Alongside the orphans, the node
log shows **deep chain reorgs** — depths of 18, 28, 35, **79** slots — where a healthy node reorgs
1–2 blocks. And the #124 forge-loop leap detector fires constantly (740→1060+ WARNs, 1–81 slots).

## Proof — the reorg depth *equals the stall duration*, capped at the mux timeout

The decisive evidence: every `[reorg]` depth equals its slot span, and **every one is ≤ the 60 s
outbound mux read timeout** (`OUTBOUND_READ_TIMEOUT_MILLIS = 60_000`, `MultiPeerFollower.java`):

```
[reorg] rollback depth=18 (tip slot 115490168 → ancestor slot 115490150), +1 new block(s)   # 18s
[reorg] rollback depth=28 (tip slot 115485941 → ancestor slot 115485913), +1 new block(s)   # 28s
[reorg] rollback depth=35 (tip slot 115483133 → ancestor slot 115483098), +1 new block(s)   # 35s
[reorg] rollback depth=79 (tip slot 115484845 → ancestor slot 115484766), +1 new block(s)   # 79s
```

`depth == tip_slot − ancestor_slot` in every line, and all ≤ ~77 s. A reorg that is *exactly as
deep as the chain was frozen* is the signature of an adopted tip that stopped advancing for that
long, then snapped forward. The orphan that triggered this (BEAN8 4408398 @ slot **115490168**) has
a `depth=18` reorg **at its own tip slot** and `forge-diffusion`: `announce_ms` empty, **n_pulls=0**
— the block was never announced/served because it was born on a losing fork that was rolled back
immediately (the 0 pulls are a *consequence*, not a separate propagation bug).

A `jstack` of the live producer (pid 7789) showed **0 BLOCKED platform threads** and all 20
`block-producer` threads `TIMED_WAITING (sleeping)`. That is **not** a refutation: the selection
ticker is a *virtual* thread, and a virtual thread blocked on I/O **unmounts** from its carrier, so
it is invisible to a default `jstack`. The absence of a blocked platform thread is exactly what a
virtual-thread fetch stall looks like.

## Mechanism

`MultiPeerFollower.selectAndMaybeSwitch()` is the single cross-peer chain-switch decision and is
`synchronized (selectionMonitor)` so only one switch happens at a time. **The blocking network fetch
runs inside that lock:**

```
void selectAndMaybeSwitch() {
  synchronized (selectionMonitor) {
    … pick winner + fragment + session …
    ChainDbReorgExecutor executor = new ChainDbReorgExecutor(chainDb, coordinator, branchBuilderFor(session));
    ChainSelection.Outcome outcome = executor.execute(fragment.anchorHash(), fragment.headers());  // ← fetch in here
  }
}
```

`executor.execute` → `branchBuilder.build(suffix)` (`ChainDbReorgExecutor.java:99`) →
`session.fetchRange(...)` (`MultiPeerFollower.branchBuilderFor`, MPF:940) — a **blocking BlockFetch
read** bounded only by the **60 s mux read timeout**. So when the chosen peer is slow or dead, the
fetch hangs up to 60 s **while holding `selectionMonitor`**. For that whole window:

- No other `selectAndMaybeSwitch` pass can run (the 200 ms selection ticker #106 and every peer
  flush block on the monitor), so bean's **adopted tip freezes**.
- The network keeps advancing. Bean is now on a stale/fork tip.
- If a leader slot falls in the window, the producer forges on that stale tip → a **born-orphan**
  on the losing fork (height_battle, 0 pulls).
- The forge loop's per-slot `mayForge`/tick also stalls against the frozen chain state → the #124
  **leaps**.
- When the fetch finally returns (or times out at 60 s), the ticker adopts the now-much-newer chain
  in one step → a **reorg exactly as deep as the stall lasted**.

This is why it is **intermittent**: it only bites when (a) a peer fetch hangs *and* (b) a leader
slot lands in the freeze. Most forges land; the unlucky ones orphan.

### Relation to #101 / #104

#101 added an adopt-before-forge that masked the orphan but stalled the forge thread (missed slots,
the JAVA8 case). #104 moved adoption to the continuous selection ticker (#106) off the forge path —
correct — but the ticker itself **inherits the same fetch-under-lock stall**, so the orphans (and
now leaps) persist. The real defect was never the `mayForge` gate; it is the blocking fetch holding
the selection lock.

## Fix

The lock exists to serialize the *chain mutation* (`coordinator.reorg`), **not** the network fetch.
Two levels:

1. **Bound the reorg fetch (this cycle, #127).** Run `session.fetchRange` with a hard time budget
   (`REORG_FETCH_BUDGET_MILLIS`, ~4 s ≪ 60 s); on timeout return empty → `CANNOT_FETCH` → no switch
   this tick, retry next. `selectionMonitor` is then held ≤ the budget, so the freeze window — and
   thus reorg depth and the orphan probability — shrinks ~15×. Low risk (no lock-structure change;
   a healthy fetch completes in < 1 s). The abandoned read finishes on its own virtual thread and is
   discarded.
2. **Lift the fetch entirely out of the lock (follow-up).** Plan under the lock, fetch the bodies
   *outside* it, then re-validate + apply under the lock. Eliminates the freeze completely but needs
   careful re-validation (the chain may change during the fetch) — a heavier, concurrency-sensitive
   change deferred to its own cycle.

## Update — the dominant stall is the CandidateRegistry/CandidateFragment lock cascade (#124)

Deploying the bounded-fetch fix above did **not** stop the forge-loop leaps (still 48–188 slots),
which revealed a **second, dominant** stall — caught by jstack on the live producer:

```
"block-producer" … BLOCKED (on object monitor)
    at CandidateRegistry.candidateTips(CandidateRegistry.java:95)
    - waiting to lock <0x…> (a CandidateRegistry)
    at MultiPeerFollower.bestCandidateBlockNo(:1051)   ← mayForge, every slot, ×20 pools
```

`candidateTips()` is `synchronized` on the registry **and** calls `frag.tip()` per fragment; and
`CandidateFragment.tip()` was itself `synchronized` on the fragment, which `extend()` holds across
`verifier.verify` (header VRF/KES). A peer in a catch-up burst rapid-firing `extend()` starves the
`tip()` reader → `candidateTips()` keeps the **registry** monitor for the whole burst → all 20 forge
threads **and selection** freeze on it (proven 48–188 s leaps; GC/CPU/mem ruled out — FGC=0, load
1.9, 82 % free). Because it also stalls selection, it dominates **both** the leaps and the orphans —
the bounded reorg fetch (#125/#127) was a real but secondary fix.

**Fix (#124):** `CandidateFragment.tip()` now reads a **volatile** tip the writers (`extend`,
`rollback`) publish, so it is lock-free — `candidateTips()` never blocks on a fragment monitor, and
the producer's per-slot `mayForge` + selection never freeze on the registry. Regression:
`Regression_124_candidate_tip_lock_free` (a slow `extend` holding the monitor must not block a
concurrent `tip()`).

## Update 2 — a THIRD stall source: re-intersect/reconnect under selectionMonitor (#129)

Deploying b3221138 (both #124 lock-free tip + #125 bounded reorg fetch) **reduced but did not
eliminate** the leaps. A 59-min live run of the deployed producer (2026-06-23) shows **5 unique
leaps: 7, 12, 20, 50, 60 slots** (down from the pre-fix ~160 WARN-lines / 48–188 slots, worst case
188→60) plus a **depth-83 reorg** — which *exceeds* the 60 s mux read-timeout, so it is **not** the
#125 reorg fetch (that path is now capped at `REORG_FETCH_BUDGET_MILLIS`).

**Evidence — the residual leaps coincide with peer connection churn.** 4 of the 5 leaps are
immediately preceded (within 3 log lines) by a peer **adoption error / `terminated LOCAL` /
reconnect**:

```
[multipeer] peer 195.90.214.121:3001 adoption error (reconnecting): … handshake refused …
mux[out 195.90.214.121:3001] terminated LOCAL after 21 ms …
⚠ forge loop leaped 115519392→115519453 — 60 slot(s) … never evaluated (#104)
```

**Mechanism (hypothesis, same class as #125, different call site).** `selectAndMaybeSwitch` holds
`selectionMonitor`; #125 bounded only the reorg-executor's `session.fetchRange`. The **peer
re-intersect / re-establish** path taken after an adoption error (find-intersect + re-handshake +
candidate flush) also does **blocking network I/O**, bounded only by the 60 s mux read timeout, and
can run while the selection path needs the monitor — so a slow/dead peer reconnect freezes the
selection tick (and thus the forge loop) up to ~60 s → the residual leap. The depth-83 reorg
suggests at least one freeze ran *longer* than 60 s (multiple stacked reconnects, or the find-
intersect retry loop), which a single 60 s mux cap doesn't bound.

**Aggravator (#130): wrong-network peer churn — full provenance.** `195.90.214.121:3001` advertises
`networkMagic = 1` (**preprod**) but is dialed by this **preview** (`magic = 2`) node, so every
attempt is refused (`version data mismatch`) — **16×** in the run. Traced end-to-end (not inferred):

- **How it entered:** `--ledger-peers` churn, not a static seed or peer-sharing (which is disabled).
  Log: `[multipeer] churn: +4 -5 → following 13 peer(s); start=[195.90.214.121:3001, …]`. The static
  `--peers` list is only `preview-node.play.dev.cardano.org:3001`.
- **Why it's in the Preview ledger peers:** a **third-party Preview-registered pool**
  (`pool1580a362kwnqt7v2lgun5t02u0r7dyl70x9nsy37zj46xkq8mp22`) registered a **DNS relay
  `s2.lost-in.tech:3001`** (Koios `pool_relays`), and `dig s2.lost-in.tech` → **195.90.214.121**.
  `--ledger-peers` reads every registered Preview pool relay, resolves the DNS, and dials it.
- **Why it refuses:** that host actually runs a **preprod** node on :3001 (PTR `v99528.1blu.de`), so
  it answers `magic=1`. This is the **pool operator's** cross-network/stale relay registration — not
  our config and not a bean bug.

bean's only defect is that it does not *remember* the refusal: ledger-churn keeps re-selecting the
same dead peer, manufacturing the adoption-error/reconnect churn that triggers the #129 freeze.
First-refusal network-magic blacklisting (don't re-add a peer that refused on `networkMagic`/version
data) removes this driver and is low-risk (#130).

**Status:** root-caused to the call-site class; the fix is the **deferred level-2 of #125** ("lift
the blocking I/O out of `selectionMonitor`") generalized to the reconnect/re-intersect path — a
heavier, concurrency-sensitive change. Tracked as #129 (the stall) + #130 (the wrong-network churn
driver). The earlier "leaps 160→0, max 188→7" claim was a transient post-deploy reading and is
**corrected** by this longer run: 188→60 worst case, frequency way down, **not** zero.

## Cross-refs
- memory `forge-on-fork-root-cause` (now: the fetch-under-lock stall is the real cause)
- [forge-missed-slots.md](forge-missed-slots.md) (#104/#124 leaps — same root)
- Key code: `MultiPeerFollower.selectAndMaybeSwitch` / `branchBuilderFor` / `OUTBOUND_READ_TIMEOUT_MILLIS`,
  `ChainDbReorgExecutor.execute`, `ForgeService.slotsLeaped`.
