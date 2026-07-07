---
type: Plan
title: "Relay swarm — bidirectional network-window rework (RCA + design + sequenced plan, task #93)"
date: 2026-07-06
---

# Relay swarm — bidirectional network-window rework (task #93 umbrella)

> **Decision of record:** [ADR-0038](../decisions/0038-relay-swarm-bidirectional-network-window.md)
> ratifies *what* the swarm is (a bidirectional network window, not a one-way fan-out) and the two
> non-negotiable constraints. **This doc is the *how*** — the RCA of the three live gaps and the
> sequenced implementation plan. Read the ADR first for the invariants; read this for the work.

## Bottom line up front

The `bean-relays` fly swarm was built as a **one-way megaphone**: each machine follows exactly one
upstream (bean or a sibling) into a single `WindowedChainReader` (`RelayService.java:327` — the one
window every path shares), validates nothing, and fans that window out to public consumers. The
producer reads the network **directly** (`--peers`/`--ledger-peers`), not through the swarm. Three gaps
follow, and one is **failing live right now** (2026-07-06):

1. **GAP 1 — one-way, not bidirectional.** The swarm never *reads* external pools/relays into its
   chain. It cannot give the producer the network's freshest tip, and it cannot back a firewalled pool.
2. **GAP 2 — single-feed backhaul SPOF + frozen-stale (LIVE BUG).** The producer's anycast dial feeds
   **one** machine; non-fed machines follow a sibling. When a feed freezes, the laggards show `Δ=0`
   (current *relative to their frozen upstream*) so no re-anchor fires — they strand ~1100+ blocks
   behind with no absolute-staleness signal. Captured live below.
3. **GAP 3 — pull-based first hop.** producer→relay is ChainSync/BlockFetch **pull** (header-announce +
   body-pull round trips, ~70 ms on a ~36 ms link). The authenticated channel already pushes the
   *reverse* direction (txs up), so a forge-time bean→relay **push** is feasible and cuts the first hop
   to ~one-way.

The rework: make the swarm the producer's **bidirectional window into the public network**, honouring
two hard constraints — (1) the producer knows **one opaque anycast endpoint** and must never learn the
fleet exists (no per-machine addressing, no WireGuard-per-machine — rejected twice); (2) the swarm
validates nothing, so **external reads are UNVALIDATED candidate data the producer validates** — the
swarm must **never** serve an unvalidated external chain as bean's canonical (the [#52](../postmortem/2026-06-29-preview-follows-cross-network-chain.md)
cross-network adoption incident).

---

## 1. Live evidence — the frozen swarm, captured 2026-07-06 07:04-07:05Z

Captured from `fly logs --app bean-relays --no-tail` **before** touching the machines (they are the
evidence — not restarted). The heartbeat (`RelayHeartbeat.Sample.logLine`) is the readout:

| region | net | tip block | Δ | ext | int | state |
|---|---|---|---|---|---|---|
| **fra** (anycast-fed) | preview | **4444743** | 95 | 11 | 5 | advancing (healthy) |
| **fra** (anycast-fed) | preprod | **4904219** | 0 | 23 | 5 | ⚠ PARKED (leading tip; slow-block false-positive) |
| sjc | preview | 4443722 | 0 | 1 | 5 | ⚠ PARKED — **~1021 behind fra** |
| sjc | preprod | 4903054 | 0 | 3 | 5 | ⚠ PARKED — **~1165 behind fra** |
| iad | preview | 4443722 | 0 | 4 | 5 | ⚠ PARKED — ~1021 behind |
| iad | preprod | 4903054 | 0 | 11 | 5 | ⚠ PARKED — ~1165 behind |
| nrt | preview | 4443722 | 0 | 1 | 5 | ⚠ PARKED — ~1021 behind |
| nrt | preprod | 4903054 | 0 | 3 | 5 | ⚠ PARKED — ~1165 behind |
| nrt | leios | 135345 | 0 | 1 | 5 | ⚠ PARKED |

Two distinct pathologies visible in one snapshot:

- **Frozen-stale (the GAP 2 bug).** `sjc/iad/nrt` are pinned ~1165 blocks (preprod) / ~1021 blocks
  (preview) behind the fed `fra` machine, all reporting `Δ=0`. `fra` alone carries the live tip
  (`ext=23` real peers pulling from it). The non-fed machines each hold `int=5` internal swarm peers,
  yet none has re-anchored to `fra`'s higher tip. They are **not recovering**.
- **PARKED is a coarse, ambiguous signal.** `fra` preprod is at the **leading** tip `4904219`
  (`ext=23`, freshest in the fleet) yet is **also flagged `⚠ PARKED`** — because preprod blocks arrive
  slower than one heartbeat interval, so `slot - prevTipSlot <= 0` fires a false positive. The heartbeat
  cannot tell "frozen-stale ~1165 behind" from "healthy but quiet." This is the observability half of
  GAP 2.

Corroborating lines: `fly-proxy-p2p/tls/tcp-backhaul: unexpected end of file` (the deploy-half-open
class), inbound peers `disconnected (was syncing our chain)`, and a steady drip of IOG-bootstrap dial
failures (`🌐 relay bootstrap … dial failed`) — the outbound dials that today only do PeerSharing, not
chain-read (GAP 1).

---

## 2. RCA of the three gaps (against source)

### GAP 1 — one-way, not bidirectional (the core architectural drift)

**What the code does.** Every follow path is a *reader into the one shared window*
(`RelayService.java:327`):

| Path | Policy | Reads from | File |
|---|---|---|---|
| producer feed (topology-i dial-in) | `FollowPolicy.egress()` | the producer, over `:400x` | `RelayUpstreamListener` → `RelayFollower.syncIntoEgress` |
| producer feed (dial-out mode) | `FollowPolicy.ingress()` | the producer | `RelayFollower.follow` |
| swarm | `FollowPolicy.swarm()` | fly-6PN siblings' `:300x` | `RelaySwarm.startFollower` |

All three feed the **one** `WindowedChainReader`, whose own Javadoc states the one-way contract: *"the
window mirrors exactly one upstream … Downstream peers are pure consumers."* `RelayFollower`: *"one
pinned upstream, no candidate-chain comparison … #52-safe by construction."*

**What is missing.** There is **no path that reads an external pool/relay's chain into the swarm.**
The one outbound dial that exists — `RelayBootstrapDialer` (`bootstrap=` in the fly `--net` spec, #89)
— dials IOG/public relays only to **PeerSharing-advertise** bean's reachable address so real pools
discover and dial *us*. It is explicitly **serve-only**: `serveOnce` runs `N2nResponders.start(...)`,
the responder half only (`RelayBootstrapDialer.java:346-348`, *"Serve-only … NEVER writes window …
we run no follow/initiator ChainSync here"*). So:

- the producer cannot read the network's freshest tip *through* the swarm — it must read the network
  itself (`--peers`/`--ledger-peers`), the exact fork-choice surface that produced #52;
- a firewalled pool has no bidirectional proxy: the swarm can carry its blocks out (write) but cannot
  fetch the network's blocks in (read) on its behalf.

The owner's target model — with the missing arrow drawn in:

```
   external pools/relays  <───(WRITE: bean's canonical chain fans out)──▶  our relay swarm  ──▶  public peers
   external pools/relays  ──(READ: network tips/blocks, UNVALIDATED)──▶   our relay swarm
                                                                              │
                                    (PULL-BACK: freshest network candidate)   ▼
   our pool  ◀──────────────────────────────────────────────────────────  producer validates,
   our pool  ──(authenticated PUSH: forged blocks)──────────────────────▶  adopts if better,
                                                                            re-feeds as canonical
```

### GAP 2 — single-feed backhaul SPOF + frozen-stale (the live bug)

**Mechanism, layer by layer.**

1. **Anycast feeds one machine (by design).** The producer dials **one** opaque anycast endpoint
   (`:400x`); fly routes it to the nearest machine (`fra`). That machine is the sole *ingress*; the
   rest get the chain via the intra-fly-6PN swarm. This is correct — distributing the single feed is
   the swarm's job (ADR-0038 constraint 1).

2. **The fed machine self-recovers; the non-fed machines do not.** The ingress runs
   `RelayUpstreamListener`, which carries **two** wall-clock backstops on the served window: the #90
   135 s read-timeout + keepalive-closes-mux (`steadyStateReadTimeoutMillis=135_000`, the
   `relay-upstream-keepalive` thread closing the mux on any exit), **and** the #155
   `CarryStallDetector` carry-watchdog (`relay-upstream-carry-watchdog`, samples
   `window.tip().blockNo()`, closes the mux when the tip is frozen past 180 s while keepalive stays
   ALIVE). That is why `fra` recovered to the live tip. **The swarm followers have no equivalent
   backstop** — `RelaySwarm.startFollower` → `FollowSession.followOnce` has only the reconnect loop and
   the extend-only / `reanchorAhead` policy, no wall-clock stall detector on the *served* window.

3. **`reanchorAhead` (#91 "Fix S") is necessary but not sufficient.** `N2nFollowEngine.run` will
   forward-re-anchor a swarm follower to a sibling **only when that sibling replies `IntersectNotFound`
   AND advertises a strictly-higher tip** (`notFound.tip().blockNo() > sink.tip().blockNo()`). Two ways
   this fails to fire for a stranded machine:
   - The laggard's checkpoint ladder **still intersects** a *frozen* sibling's window (both at
     `4903054`), so the follow returns `IntersectFound` and rolls forward **zero** blocks — no
     `IntersectNotFound`, so `reanchorAhead` is never even considered. The machine is "caught up" to a
     dead upstream.
   - The one machine that *is* ahead (`fra`) may not be in this machine's followed set at that instant
     (partial mesh / churny 6PN connections — the wedge-fix RCA measured ~423 conns/110 s of churn),
     so it never sees the higher tip to re-anchor toward. `int=5` means each machine follows only 5
     siblings; if `fra` is not among them, the laggard has no ahead-sibling.

4. **The staleness signal is blind.** `RelayHeartbeat.tick` computes `parked = slot - prevTipSlot <= 0`
   — pure forward-progress across one interval, **no absolute-lag reference** (the Javadoc admits: *"It
   cannot see the producer's absolute tip without new upstream hooks (out of scope for this
   package)"*). So a machine frozen 1165 blocks back and a machine at the leading tip on a quiet chain
   emit the **same** `⚠ PARKED`. Nothing on the laggard *knows* it is stale, so nothing triggers
   recovery.

**Net:** a single-feed freeze (fly-proxy deploy-half-open, or the ingress simply lagging) strands every
non-fed machine at a stale height, because (a) laggards have no wall-clock backstop, (b) `reanchorAhead`
only fires against an ahead-sibling they may not be following, and (c) the PARKED signal cannot
distinguish stale from quiet. The R fix (#90) + #155 cured the *ingress*; the *swarm-distribution* leg
is the residue.

### GAP 3 — pull-based first hop

producer→relay is **pull**: the relay is the ChainSync/BlockFetch *initiator*; the producer *serves*
its chain (`RelayUpstreamClient` parks on `mux.isClosed()` while the relay drives the follow). For a
forged block the sequence is: producer forges → relay's next `MsgRequestNext` yields
`RollForward(header)` → relay `MsgRequestRange(body)` → `MsgBlock`. That is one header round-trip + one
body round-trip on the first hop (~70 ms measured against the ~36 ms darwin-2→relay RTT), *before* the
relay can fan the block out. Meanwhile the **reverse** direction on the *same authenticated duplex*
already pushes: `RelayTxForwarder` is a `TxProvider` the relay pushes **up** to bean (TxSubmission2
initiator). So a producer-initiated **block PUSH down the authenticated channel** at forge time is
mechanically available and would collapse the first hop to ~one-way. This composes with the #169
opportunistic-announce fast path (which already makes the forged header *servable* at forge-time via a
lock-free `PendingHeaderBuffer`): #169 removes the producer's serve latency; SW-2 removes the relay's
*pull* latency.

---

## 3. Target architecture

### 3.0 The trust boundary — TWO views, one served (the #52 firewall)

The whole design turns on separating **what bean validated** from **what the network claims**. The
relay stays crypto-free; it must therefore **never** promote unvalidated external bytes to canonical.

- **The canonical served window** (`WindowedChainReader`, as today). Filled **only** by (a) the
  producer feed (bean's validated chain) and (b) swarm gossip *of that same canonical chain* between
  machines. This — and only this — is what the public fan-out (`:300x`) serves. Its `#52`-safety is
  exactly today's: one trusted source of forward/rollback authority (the producer feed), extend-only
  for siblings.

- **The network-candidate view** (NEW — a *separate* bounded structure). Filled by the swarm's reads
  of external pools/relays (GAP 1). It is **UNVALIDATED**. It is **never** served to the public as
  canonical and **never** merged into the canonical window on the relay's own authority. It exists for
  exactly one purpose: to be **offered up to the producer** (the pull-back arrow), which runs its real
  genesis-descent + Praos validation (`MultiPeerFollower`'s post-#52 gates) and, only if the candidate
  is genuinely better *and descends from bean's genesis*, adopts it — then re-feeds it **down** as
  canonical through the normal producer feed. The relay learns the candidate is canonical only when
  bean sends it back.

This is the firewall/NAT corollary made precise: a fully-firewalled producer dials **out** to the one
anycast endpoint and over that single authenticated duplex both **writes** (serves its canonical chain
to the swarm, which fans it out) and **reads** (pulls the network-candidate view the swarm aggregated).
The producer never accepts inbound, never learns the fleet, and never trusts the relay's bytes without
re-validating. The *only* privileged thing about pool↔swarm remains the **authenticated (relay-auth)
channel with PUSH**.

```
                     ┌──────────────────────── one fly machine ────────────────────────┐
 external pools ───▶ │  network-candidate view  ──(offered up)──┐                       │
 (READ, unvalidated) │  (UNVALIDATED, never served public)      │                       │
                     │                                          ▼                       │
                     │  canonical served window ◀── producer feed (validated) ◀─────────┼─── bean pool
 public peers  ◀──── │  (#52-safe, fan-out :300x)               ▲   (authenticated      │   validates the
 (canonical only)    │        │                                 │    duplex :400x)      │   candidate, adopts
                     │        └── swarm gossip (canonical) ──────┘                       │   if better+descends,
                     └─────────────────────────────────────────────────────────────────┘   PUSHes forged blocks
```

### 3.1 (i) Bidirectional external read + the pull-back arrow (the #93 core)

- **Read external peers into the candidate view.** Extend the swarm to run **ChainSync/BlockFetch
  initiators against a bounded set of external pools/relays** (seeded from the same `bootstrap=` /
  ledger-peer list `RelayBootstrapDialer` already dials for PeerSharing, plus PeerSharing-discovered
  addresses, all routed through `PublicPeerFilter.isDialablePeer` exactly as the dialer does). Each
  external follow writes headers/bodies into the **network-candidate view**, *not* the canonical
  window. This is a new `FollowPolicy` variant (`external()` — targeting the candidate sink, **never**
  a rollback authority over anything canonical). Bound the fan-in (a handful of external peers per
  machine; dedupe across the swarm so the fleet does not N×-fetch the network).
- **Aggregate the fleet's candidate.** The candidate view's *tip* (highest-block external header seen)
  is gossiped among swarm siblings exactly like the canonical tip, so each machine knows the fleet's
  best network-candidate without every machine dialing every external peer.
- **The pull-back arrow.** When the aggregated network-candidate tip is **ahead** of bean's canonical
  tip by more than a small margin, the machine the producer is currently dialed into **offers it up**
  the authenticated duplex: bean runs a ChainSync/BlockFetch **initiator against the relay** (the relay
  serves the candidate view over a *dedicated* responder, distinct from the canonical serve) and pulls
  the candidate blocks. **bean validates** (genesis-descent + Praos, the #52 gates) and adopts iff
  better+descending. The producer still sees exactly one endpoint.

### 3.2 (ii) Robust backhaul — SW-1 (cross-feed + absolute staleness + leader gossip)

Three independent fixes so a single-feed freeze can never strand a region. All relay-side; the producer
stays a one-endpoint client.

- **SW-1a — absolute staleness on the served window (wall-clock, every machine).** Reuse
  `CarryStallDetector` on **every** machine's served window (not just the ingress'
  `RelayUpstreamListener`). When the served tip has not advanced for a deadline set **well above the
  network's block interval + jitter** (so a genuinely quiet chain is not a false teardown; preprod's
  ~20 s blocks + margin), the machine declares itself *maybe-stale* and takes recovery action (SW-1b/c)
  — instead of sitting at `Δ=0` forever. This is the missing signal the current PARKED heuristic cannot
  provide: PARKED is relative forward-progress; SW-1a is an absolute wall-clock timer. Feed the
  *maybe-stale* flag into the heartbeat so a stale machine is finally distinguishable from a quiet one.
- **SW-1b — leading-tip gossip + directed re-anchor.** Gossip each machine's canonical tip
  (blockNo+point) across the 6PN mesh (cheap — a few bytes per heartbeat/discovery poll; `SwarmPeers`
  already resolves the sibling set). A machine that is maybe-stale (SW-1a) **and** below the gossiped
  fleet-max by more than a margin **actively seeks the leader**: it re-discovers/reconnects and follows
  the machine advertising the fleet-max tip, then `reanchorAhead` to it. This closes the two
  `reanchorAhead` gaps in §2/GAP-2.3: the laggard no longer needs to *happen* to be following the
  leader and *happen* to hit `IntersectNotFound` — staleness + the gossiped max drive it to the leader
  deterministically. (The existing passive `reanchorAhead` stays as the fast case.)
- **SW-1c — the real cross-feed: independent external read (subsumes the SPOF).** With §3.1 in place,
  every machine has an **independent** source of the current network tip (its own external reads).
  The single internal producer-feed is then just one input among many; a fed-machine freeze no longer
  strands the fleet, because each machine can advance its *canonical* window from a validated source
  even while the internal backhaul is stalled — **provided** the candidate has been validated (by bean,
  re-fed down) or the fleet-leader gossip (SW-1b) supplies it. SW-1c is why GAP 1 and GAP 2 are the
  same fix viewed twice: bidirectional read is *also* backhaul resilience.

### 3.3 (iii) Trusted push bean→swarm — SW-2

Add a **forge-time block PUSH** over the authenticated `:400x` duplex, complementary to the #169
producer-serve fast path. The instant a forge is confirmed on-chain (variant (a): after `addBlock`
returns true, so nothing phantom is ever pushed — mirrors #169's retract-free choice), the producer
pushes the full `(ns8Header, block-body)` bytes down the authenticated channel; the relay ingests them
**directly into the canonical window** (link-checked `addBlock`, no `IntersectNotFound`/pull round-trip)
and fans out immediately. The relay still runs its normal `RollForward`-driven follow as the fallback
for every non-forged/catch-up block, so PUSH is a *fast-path addition*, not a replacement.

- **Trust:** the push rides the **authenticated** relay-auth channel (pool-cold-vkey gated,
  `RelayAuth.challengeAndVerify`), so the relay trusts it exactly as it trusts the pull today — no new
  trust root. It is canonical by construction (bean forged it).
- **Ordering:** a pushed block must link the relay's canonical tip; if it does not (relay behind), the
  relay falls back to the pull path to close the gap, then the push lands. Push is best-effort-fast,
  pull is the correctness backstop.

> **SW-2 LANDED (default-OFF).** Implemented as the bean-custom `RELAY_BLOCK_PUSH` (id `0x5250`)
> mini-protocol on the authenticated `:400x` duplex: codec `RelayBlockPush`, producer initiator
> `RelayBlockPushClient` + forge-time feed `RelayBlockPushFeed` (fed by the new
> `ForgeLoop.BlockPushSink` at the #169 confirmed-on-chain publish site), relay responder
> `RelayBlockPushServer` (extend-only `window.addBlock`, header re-decoded so the ingest is
> byte-identical to the pull; a non-linking push is refused and left to the pull backstop). Wired
> through `RelayUpstreamClient`/`RelayUpstreamListener` + `FullNodeMain`/`ProducerWiring`, gated by
> the default-OFF flag **`bean.relay.blockPush`** (`BEAN_RELAY_BLOCK_PUSH=true`) — flag-off is the
> pure pull path byte-for-byte. Tests: `RelayBlockPushTest` + `Regression_172_trusted_block_push`.
> Not yet deployed.

### 3.4 (iv) Firewall/NAT support — already mostly present, completed by (i)

Topology-(i) (producer dials out via `RelayUpstreamClient`, `RelayUpstreamListener` accepts, relay
follows over the duplex) already gives a NAT'd producer the **write** half (its blocks fan out). §3.1's
pull-back arrow adds the **read** half over the *same* outbound duplex, so a fully-firewalled pool needs
**no inbound** at all: it dials one anycast endpoint and gets both diffusion of its blocks and a
validated view of the network. No new transport — it is the bidirectional duplex (ADR-0017) fully
realized.

---

## 4. Sequenced implementation plan

Task IDs: this is the **#93** ("two-way flow") umbrella. Sub-tasks **SW-1 = #171** (backhaul robustness)
and **SW-2 = #172** (trusted push) per the owner's numbering; the bidirectional-read core stays under
**#93**. (Note: #171/#172 are *also* used in the leios follow docs — these relay-swarm SW-1/SW-2 are a
separate workstream; refer to them as **SW-1/SW-2** to avoid the collision.) Prior landed context:
**R = #90** (ingress self-recovery, done+live) + #155 (carry-watchdog), **S = #91** (`reanchorAhead`,
landed).

**Ordering principle:** land the *robustness* fixes (SW-1) first — they are self-contained, testable
offline, deployable incrementally, and stop the live bleeding — **before** the bidirectional read
(#93), which is the larger coherent change and carries the #52 hazard. SW-2 is independent and can land
in parallel.

| # | Task | Depends on | Scope | Incremental? | TDD approach |
|---|------|-----------|-------|-------------|--------------|
| **SW-1a** (#171) | Wall-clock staleness on **every** machine's served window (reuse `CarryStallDetector`), plumb a *maybe-stale* flag into the heartbeat + recovery | — | small, relay-side | ✅ yes | `CarryStallDetector` is already pure/injected-clock unit-tested; add a served-window stall test + a heartbeat test asserting a *stale* machine (frozen below a gossiped max) is distinguishable from a *quiet* one (advancing-then-quiet at the leading tip). |
| **SW-1b** (#171) | Leading-tip **gossip** across the 6PN mesh + **directed re-anchor** to the fleet-max leader when maybe-stale | SW-1a | medium, relay-side | ✅ yes | Regression: a 3-window in-memory mesh where the fed machine freezes and a *fresh* one leads — assert every laggard converges to the leader's tip (today they stay frozen). Positive: normal `reanchorAhead` still fires. Negative: gossip must never drive a re-anchor to a **lower** tip (guard against a lying/stale sibling). Extends the wipe-RCA cascade test. |
| **SW-1c** (#171) | Wire the independent external read (once #93 lands) as the resilient cross-feed | #93-read | folds into #93 | — | covered by #93 tests + a "ingress frozen, external read current → canonical still advances via validated re-feed" integration test. |
| **SW-2** (#172) | Forge-time authenticated **block PUSH** bean→relay; relay ingests into canonical window; pull stays the fallback | (composes with #169) | medium; touches producer + relay + a push protocol frame | ✅ yes (default-off flag) | `PendingHeaderBuffer`/#169-style: +/- for the push primitive (link-checked ingest, non-linking → fallback, defensive copy); a producer-side test that a confirmed forge pushes the exact ChainDB bytes; regression that a pushed block is byte-identical to the pulled one and a phantom (abandoned) forge pushes nothing. |
| **#93-read-1** | New **network-candidate view** (separate bounded structure) + `FollowPolicy.external()` that writes into it and is **never** a canonical rollback authority | — | medium, relay-side | ⚠ coherent | Regression (the #52 invariant, load-bearing): an external follow that delivers a *foreign/longer* chain must **NOT** mutate the canonical served window and must **NOT** be served to a public consumer as canonical. Positive: the candidate view records the external tip. Negative: a candidate that does not descend from anything canonical is still held as *candidate only*. |
| **#93-read-2** | Swarm reads a **bounded, deduped** set of external pools/relays into the candidate view (seed from `RelayBootstrapDialer` list + PeerSharing, gated by `PublicPeerFilter`) | #93-read-1 | medium, relay-side | ⚠ coherent | Integration: swarm follows a stub external node, candidate tip advances; fan-in bound respected; fleet-wide dedupe (no N× network fetch). |
| **#93-read-3** | Candidate-tip **gossip** + the **pull-back arrow**: relay serves the candidate view over a dedicated responder; producer pulls it over the authenticated duplex; **bean validates + adopts iff better+genesis-descending** | #93-read-1, SW-1b (reuses gossip) | large, **coherent**, spans producer+relay | ❌ coherent change | End-to-end: relay aggregates a network candidate ahead of bean; bean pulls, runs the post-#52 genesis-descent gate, adopts a *valid* descending candidate, **rejects+bans** a foreign-genesis one (reuse `MultiPeerFollowerTest`'s foreign-genesis vector). This is the #52 gate — must be red-first. |

**Safely incremental (land any time, independently):** SW-1a, SW-1b, SW-2. Each is default-safe, has a
clean rollback, and improves the live fleet on its own.

**Needs a coherent change (do not half-land):** #93-read-1/2/3 — the candidate view, the external
reads, and the validated pull-back must land together behind the trust boundary, or the relay risks
serving unvalidated external bytes. Gate #93-read-3 (the pull-back) hardest.

**Infra prerequisite (separate track, owner-owned):** the `:400x` fly-proxy deploy-half-open stability
([relay-backhaul-and-sentry-health-followups.md](relay-backhaul-and-sentry-health-followups.md) §1). R
(#90) made the ingress *self-heal* over it; SW-1 makes the *swarm* self-heal over it; neither removes
the underlying fly-proxy flakiness. Consider whether the producer should dial a **stable per-region
DNS** target rather than the shared anycast — **without** leaking the fleet (a single stable name, not
per-machine addressing).

---

## 5. Observability — the tip-diffusion wavefront (TW-1 log-parse; TW-2 ClickHouse-push follow-up)

The per-machine tip **snapshot** (the #157 `relay-fly-telemetry` heartbeat) shows *where each machine's
tip sits*, but not *how a block propagates through the swarm*. The **tip-diffusion wavefront** (task
**#173 / TW-1**) is the observability half of this rework: it measures whether SW-1's re-anchor keeps
the wavefront tight, and (later) whether SW-2's push tightens the first hop.

### 5.1 TW-1 — log-parse wavefront (LANDED)

- **Relay emit.** `WindowedChainReader` emits ONE structured line the instant a NEW block enters the
  served window, from **every** ingest path (so all are measured + distinguishable): `📥 [tip-arrival]
  net=<net> blk=<n> slot=<slot> hash=<hex8> via=<pull|push|swarm-hdr|reanchor> tms=<epoch_ms>`. The emit
  is at the single `addBlock`/`addHeader`/`reanchorAhead` adopt point (so both the `RelayFollower`
  **pull** and the SW-2 `RelayBlockPushServer` **push** are covered — the push tags `via=push`). It is
  cheap for the 256 MB box: one small record + one line per adopted block, built only when a sink is
  wired, emitted outside the window lock. Mirrors the `RelayHeartbeat.Sample.logLine` pattern.
- **Collection reuses the existing pull.** `scripts/relay-tip-wavefront.sh` scrapes each machine's
  `📥 [tip-arrival]` lines via the **same** `fly logs --no-tail -j --machine <id>` parallel pull as
  `relay-fly-telemetry.sh` (`fetch_logs`) — no new infra — and streams them as `OBS`-tagged TSV.
- **Renderer.** `TipWavefrontMain --aggregate` (`TipWavefront.align`) aligns the observations by block
  hash across all machines and renders, per recent block: arrival time per machine (region), the
  inter-machine delta behind the first (leader) machine, and the **slowest hop** (largest consecutive
  gap). Driven by `make relay-tip-wavefront` (one-shot; `WAVEFRONT_INTERVAL=<sec>` makes it a periodic
  monitor-loop). Align logic is unit-tested against synthetic multi-machine observations
  (`TipWavefrontTest`); the collector's scrape/format has an offline fixture test
  (`scripts/test/relay-tip-wavefront-test.sh`).
- **Honest-staleness carry (gap a, LANDED).** `relay-fly-telemetry.sh`'s CARRY column now reads SW-1a's
  honest `⚠ STALE (behind fleet max N)` verdict + the `FLEET-MAX` reference instead of the old blind
  `Δ<=0 ⇒ PARKED`, so a caught-up-idle / fleet-leading machine is no longer false-flagged (`STALE` only
  when genuinely below the gossiped fleet-max; the coarse `PARK` remains only for a standalone non-swarm
  relay with no fleet-max reference).

#### 5.1b TW-1b/TW-1d — visual PDF renderer + heartbeat convergence (LANDED)

- **TW-1b (#174) — the PDF.** `make relay-wavefront-pdf` (`scripts/relay-wavefront-pdf.sh`) collects
  once, pipes the aligned wavefront through `TipWavefrontMain --csv`, and renders
  `reports/bean-relay-wavefront.pdf` (one page per net) via `scripts/relay-wavefront-plot.R`: **Panel A**
  the per-block arrival wavefront, **Panel B** convergence-over-time, **Panel C** per-region slowness.
  Dev-box render only (nix R), never on the 256 MB relay. Renderer smoke test:
  `scripts/test/relay-wavefront-plot-test.R`.
- **TW-1d (#180) — Panel B from 💓 heartbeats + an ideal-frontier line.** Panel A/C stay on the sparse
  `[tip-arrival]` arrivals (their purpose — leios still shows few regions there, correctly, since 5 are
  genuinely frozen in SW-1L-b). But Panel B was **under-sampling** (preview showed 4/6 regions, preprod
  2/6) because arrivals are sparse. Fix: the collector ALSO scrapes the relay's **regular** `💓 [relay
  <net>]` heartbeats (every machine, ~15 s) as `HB`-tagged TSV carrying the fly-log `.timestamp`;
  `TipWavefrontMain --hb-csv` (`HeartbeatWavefront`) projects them to a companion
  `bean-relay-wavefront-hb.csv` (`net,region,machine,ts_ms,iso_ts,blk,slot`); Panel B now plots tip
  block-height per region over wall-clock from that series — **all 6 regions** cleanly. A dashed
  **ideal-frontier** reference (block-height a fully-caught-up region would show) is overlaid from the
  arrival CSV's new `forge_ms_abs` column = **slot→wall-clock**: `anchor + slot × 1s`.
  - **Anchor provenance (`TipWavefront.slotAnchorMillis`).** A verified 1 s-slot constant for known nets,
    else a **data-derived fit** = median over blocks of `(leaderArrival − slot × 1s)` (the leader
    adoption ≈ forge time; self-calibrating, no genesis dependency — robust to a moving testnet genesis
    and to Byron). The constants match `FullNodeMain.networkSystemStart` /
    `Regression_preprod_byron_slot_offset`: **preview** `2022-10-25T00:00:00Z` (Shelley-from-genesis =
    slot 0); **preprod** `2022-06-20T00:00:00Z` — the **Byron-corrected** virtual anchor, NOT the genesis
    `systemStart` `2022-06-01` (preprod has a 4-Byron-epoch / 86,400-slot 20 s prefix, so a naive
    `systemStart × 1s` is ~19 days off). leios/Musashi (magic-164) has no constant → the data-derived fit.
  - **Tests.** Heartbeat projection + the anchor/forge math are unit-tested (`HeartbeatWavefrontTest`,
    `TipWavefrontTest`, hand-computed ground truth); the collector's HB scrape across all 6 regions has an
    offline fixture (`scripts/test/relay-tip-wavefront-test.sh`); the renderer draws Panel B for all 6 +
    the ideal-frontier line and stays empty-safe (`scripts/test/relay-wavefront-plot-test.R`).

### 5.2 TW-2 — persistent history via a ClickHouse push (FOLLOW-UP; documented, not built)

The log-parse (TW-1) only sees the **recent fly-logs buffer** — a bounded ring per machine. It cannot
trend diffusion over **hours/days**, it is lost across a machine restart, and on a 256 MB box we do not
want to retain arrival history on the relay itself. The follow-up is to **push the arrival events to the
existing sentry ClickHouse** for durable, queryable diffusion history:

- **Source of events:** the same `📥 [tip-arrival]` events already emitted for TW-1 (no new relay
  signal) — the relay additionally ships each as a structured row (net, blockNo, slot, hash, via,
  machine/region, tms) to the ingest side, best-effort/fire-and-forget so it never blocks the fan-out.
- **Sink — reuse the sentry ingest pipeline, do not build a new one.** The bean-sentry fleet already
  runs a production ClickHouse ingest on the collector box: the `sentry-ch-load` loader
  (`infra/modules/sentry-ingest.nix`) reads the captured JSONL event stream and loads it into
  ClickHouse, from which the public surfaces read (see the ingest RCA/discipline in
  [sentry-mempool-feed.md](../runbooks/sentry-mempool-feed.md) and the `SentryInbound` →
  `BodyCaptureCoordinator` → R2/ClickHouse path in CLAUDE.md). A `tip_arrivals` table (one row per
  `(machine, block-hash)` arrival) fed through that same loader gives durable history for free; the
  wavefront renderer then has a **ClickHouse mode** (align over a time-range query) in addition to the
  log-parse mode, so trends survive restarts and the bounded log buffer.
- **Why a follow-up, not part of TW-1:** it needs a schema + a relay→ingest transport decision (direct
  ClickHouse insert vs the existing coordinator/JSONL path) and touches the sentry infra; TW-1 stands
  alone on the zero-infra log pull and is enough to measure a single wavefront in real time. Land TW-1
  first (it is self-contained and CI-able); add the ClickHouse push when hours/days-scale trending is
  wanted.

---

## 6. Hazards

### ⚠ #52 (cross-network / wrong-chain adoption) — the dominant hazard of this rework

The one-way swarm is **#52-safe by construction** *because* it never reads a peer-discovered chain.
Introducing the external read (#93) **removes that structural safety** and must replace it with an
explicit trust boundary (§3.0):

- The relay **must never** merge an external read into the canonical served window on its own
  authority, and **must never** serve the candidate view to a public consumer as canonical.
- Only **bean** validates (genesis-descent — *"does this chain descend from my genesis?"* — the exact
  gate #52's fix added to `MultiPeerFollower`) and adopts. The relay learns a candidate is canonical
  only when bean re-feeds it down the trusted channel.
- The #52 regression vector (a peer offering a **foreign-genesis** chain — Preview adopting Preprod's
  slot-126.9M / block-4,872,360 chain via reused pool keys) **must** be reproduced in the #93-read-3
  test suite and the producer must **reject+ban**, never adopt.

Landing #93-read-1 (candidate view *never* canonical) **before** #93-read-2/3 keeps the hazard boxed:
until the validated pull-back exists, external bytes have nowhere to become canonical.

### Secondary hazards

- **Backfill thrash under a flaky link** (the #87 lesson): any re-anchor/backfill must be **idempotent
  under reconnects** — never `rollbackTo(ORIGIN)`-and-restart on every drop (that froze the fleet ~1170
  behind). SW-1b's directed re-anchor advances the tip forward (extend-only), never clears; keep it so.
- **The #33 wipe cascade:** a swarm follower is **never** a clear/rollback authority over a co-written
  window. SW-1b's leader-directed re-anchor must use the extend-only `reanchorAhead` (advance-only,
  never empties), so it cannot re-open the fleet-wide wipe.
- **Fan-in amplification:** external reads must be bounded + deduped across the fleet (the same lever
  the stake-weighted-ordering deferral in `RelayBootstrapDialer.java:94-104` flags), or N machines
  N×-fetch the network (bandwidth + a bad-neighbour signature).

---

## 7. Sources

- **Live evidence:** `fly logs --app bean-relays --no-tail`, captured 2026-07-06 07:04-07:05Z (frozen
  `sjc/iad/nrt` ~1165 behind fed `fra`; `fra` preprod leading-tip false-PARKED).
- **Code (relay), `node-app/.../node/relay/`:** `WindowedChainReader` (the one-way window +
  `reanchorAhead`), `RelayFollower`, `RelaySwarm`, `RelayUpstreamListener` (#90 read-timeout + #155
  carry-watchdog wiring), `RelayUpstreamClient` (producer dial-out, parks on `mux.isClosed()`),
  `RelayTxForwarder` (the existing reverse push, SW-2 model), `RelayHeartbeat` (the blind PARKED
  signal), `CarryStallDetector` (#155), `RelayBootstrapDialer` (serve-only, never reads chain —
  `:346-348`), `RelayService` (the one window at `:327`), `SwarmPeers` (fly-6PN DNS discovery),
  `SwarmBodyFetcher`/`SwarmConnectionPool`, `RelayPeerRegistry`/`PublicPeerFilter` (ext-vs-6PN split).
- **Code (TW-1 wavefront, #173):** `TipArrival` (the `📥 [tip-arrival]` emit record + parse),
  `TipWavefront` (align + slowest-hop + render), `TipWavefrontMain` (the `--aggregate` CLI), the
  `WindowedChainReader` per-adopt emit (all ingest paths), `FollowSink.addBlock(block, via)` +
  `RelayBlockPushServer` (`via=push`), `scripts/relay-tip-wavefront.sh` (log-parse collector), the
  `relay-tip-wavefront` make target + `:node-app:relayTipWavefront` gradle task, and the honest-STALE
  carry fix in `scripts/relay-fly-telemetry.sh` (reads SW-1a's fleet-max verdict). Tests:
  `TipArrivalTest`, `TipWavefrontTest`, `TipWavefrontMainTest`, `WindowedChainReaderArrivalTest`,
  `scripts/test/relay-tip-wavefront-test.sh`, + the SW-1a sub-test in `relay-fly-telemetry-test.sh`.
- **Code (follow engine), `node-app/.../node/follow/`:** `N2nFollowEngine` (the extend-only / re-anchor
  policy, `EGRESS_REANCHOR_DEPTH`), `FollowPolicy` (`ingress`/`swarm`/`egress`), `FollowSession`,
  `FollowDial`.
- **Deploy glue:** `cloud/relay-fly/entrypoint.sh` (the `--net` spec grammar: `listen`,
  `upstream-listen`, `swarm`, `bootstrap=`, `advertise=`, `proxy-proto`), `cloud/relay-fly/README.md`
  (the two-way-window statement), `cloud/relay-fly/fly.toml`.
- **RCA/prior art:** [ADR-0038](../decisions/0038-relay-swarm-bidirectional-network-window.md) (the
  decision), [relay :4002 backhaul-stall RCA](../reports/2026-07-03-relay-4002-backhaul-stall-rca.md)
  (R/S/two-way fix set), [swarm window-wipe RCA](../reports/2026-06-30-relay-swarm-window-wipe-rca.md)
  (#33), [swarm wedge fix attempt](../reports/2026-07-02-relay-swarm-wedge-fix-attempt.md) (#87
  thrash), [light-relay-design.md](../research/networking/light-relay-design.md) (the original
  one-way design), [opportunistic-announce-169.md](opportunistic-announce-169.md) (#169, SW-2's
  producer-serve complement), [#52 postmortem](../postmortem/2026-06-29-preview-follows-cross-network-chain.md).
- **ADRs:** [ADR-0017](../decisions/0017-unified-n2n-diffusion-layer.md) (duplex serve-on-outbound —
  the bidirectional bearer), [ADR-0020](../decisions/0020-history-truncation.md) (non-archival relay).
