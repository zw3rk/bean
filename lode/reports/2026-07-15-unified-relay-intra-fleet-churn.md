---
type: Report
title: "Defect note — #101 unified relay: intra-fleet BlockFetch churn starves external serving"
date: 2026-07-15
---

# #101 unified relay (v39): intra-fleet BlockFetch churn → preview fan-out starvation

**For the #101 relay-unification workstream owner.** Observed live on `bean-relays` v39
(image `deployment-01KXJ2GZRSGX1Y5FFAWGQGXBJV`, deployed ~2026-07-15T05:04Z, the B1-B4
one-JVM/`relays`-group unification, master `03b266328`).

## Symptom

- **Preview producer landings dropped to ZERO** (Koios by-pool: 0 between ~05:04Z and at least
  12:00Z; elections ~1.75/h — ≥12 missed). The producer itself is healthy: forges on time
  (e.g. block 4471794 @ slot 117452775, hash `7f05f198…` — network filled the height 12 slots
  later from another pool), and its backhaul serves the swarm (`relay-egress :4001 UP
  served=4471856`, current). Its only egress is the swarm ⇒ the swarm did not serve externally.
- `relayProbe bean-relays.fly.dev 3001` (magic 2): **`reachable=false` — handshake never
  completes** (control probe against the IOG relay from the same vantage passes).

## Signature (fly logs, all machines, continuous)

```
mux[out fdaa:…:3001] terminated LOCAL after 2-7s (2 SDUs, 26 bytes):
  MuxException: bearer read failed after 0/8 bytes: Socket closed
  [hs.i r1/s1@~4s  bf.i r1/s1@~200ms]
```

Intra-fleet 6PN dials to the per-net fan-out: handshake completes, exactly **one BlockFetch
request/response**, then the dialing side closes — repeated several times per second per
machine pair (a fetch-retry hot loop; the #184b refetch-storm class, but *inside* the swarm's
backhaul). External inbound appears starved/refused while the loop runs. Note the arity-5
handshake fix IS in this build (zero `versionData` violations) — this is a different defect.

## Stopgaps applied (owner authority)

- `fly apps restart` ~10:30Z — **only restarted the FIRST machine** (`080e091f745648`); the
  fan-out handshake recovered on that machine (probe `reachable=true`) but preview landings
  stayed 0 and the churn signature persisted (15 hits in a later log window).
- ~11:00Z: **all six machines restarted individually** (`fly machine restart <id>` × 6).
- Watch: if the churn re-establishes after a clean fleet start, it is a v39 **code** defect
  (state-independent), not a wedged-state artifact — the intra-fleet fetch path (likely the
  #101 A6 4MiB in-flight bound / A5 backoff interplay, or the unified store's fetch-reply
  behavior for bodies a peer doesn't hold) deserves a look with this signature in hand.

## Cross-references

- The leios workstream (merged `8c579d4de`) hardened the *node's* fetch paths against the same
  unserved-reply wedge class (`Regression_wp15_unserved_closure_reply_wedges_follow`,
  bounded `MuxChannel.receiveItem(timeout)`) — the relay's `WindowedChainReader`/fetch client
  may want the same bounded-receive treatment.
- History: the 2026-07-13 22:25Z→07-14 11:26Z fleet-wide wedge (pre-#101) had a different
  signature (handshake-dead, 1-CS-message churn) — see
  [2026-07-13-node-relay-sentry-deep-review.md](2026-07-13-node-relay-sentry-deep-review.md)
  RELAY-1/2/3 for the seam catalogue.

## Resolution (2026-07-15, relay workstream — FIXED + deployed)

Root cause **confirmed from the signature** (`hs.i` + `bf.i`, no `cs.i` ⇒ an on-demand BODY pull,
NOT a follow) + code trace: it is the **`#184b` refetch-storm inside the swarm's body-fetch path**.
`SwarmBodyFetcher` (the `WindowedChainReader.BodyFetcher`) had **no negative cache**, so a body no
peer holds — a stale window whose producer is wedged, or one whose recent bodies were never ingested
— was **re-fanned-out to EVERY sibling on every consumer request/retry** (`SwarmConnectionPool`,
`READ_TIMEOUT_MILLIS=0`). Self-sustaining: the dials saturate CPU/accept, handshakes slow past the
900 ms fan-out deadline, every pull fails, consumers retry harder → the storm feeds itself and
starves external serving (hence `reachable=false`). It is preview-only because preview's producer is
wedged (the separate node-side forge bug) → stale bodies; preprod/leios advance → bodies cached →
no storm. **Not** the A6 4 MiB bound / A5 backoff (those are the follow path).

**Fix** (`171e4388f`, master): a short-TTL (1 s) **negative cache** in `SwarmBodyFetcher` — a point
that comes back empty is short-circuited until the TTL, so an unheld body is fanned out ~once per
window instead of per request; a body that becomes available is re-probed after the TTL and a
success clears the entry. Cache bounded (8192 entries, expired-first eviction). Failing-first:
`Regression_101_intra_fleet_body_refetch_storm`; `Regression_146` + full relay suite green.

**Deployed + verified live** (`deploy/relay-fly/20260715T115601Z`, image
`deployment-01KXJSS0G0V5VPW0TGG3EX2C6W`, 6 machines rolled): `:3001` intra-fleet churn **3171 → 173
per 30 s (~18×)**; external anycast probe **`reachable=true`** (was false), handshake **79 ms** (was
~4 s); preview carrying, all three nets up. The WP15 bounded-receive (`READ_TIMEOUT_MILLIS=0` on the
pooled mux) remains a sensible follow-up hardening but was not needed to break the storm — the
negative cache caps the fan-out RATE, which is what starved serving.

> Note: the `:4001` producer dial-in churn (short `terminated PEER` connections) is a **separate**
> matter and NOT a relay bug — the relay's admission=1 + newest-wins correctly drops the producer's
> *surplus* concurrent `:4001` dials while the one serve connection stays UP (egress advances). The
> churn source is the producer opening excess dials (node `RelayClientWiring`).

## Resolution part 2 (2026-07-16, R-FANOUT — the *successful-serving* churn, FIXED + deployed)

The negative cache above caps the fan-out RATE for bodies **no peer holds**. A deeper, distinct
churn remained on the **successful-serving** path — for bodies that ARE held. `SwarmBodyFetcher`'s
#146 parallel fan-out interrupted **every losing branch the instant the winner answered**. A warm
peer wins in ~1 ms while cold siblings are still mid-handshake (`openLocked` → `HandshakeClient.
negotiate`, an unbounded receive on the `READ_TIMEOUT_MILLIS=0` pooled mux), so the interrupt tore
down their half-open connections **before they could complete a handshake and pool a mux**
(`SwarmConnectionPool` `catch (RuntimeException) → mux=null`). The next fetch re-dialed them, was cut
off again, forever — a `terminated LOCAL` dial storm **proportional to serving throughput** that
defeated the #146 pool even while ~98 % of fetches succeeded.

**Fix** (`b5053bd14`, master): defer the straggler interrupt from "winner-found" to the fetch
**deadline** (+100 ms grace) via a reaper. A losing branch now runs long enough to finish its
handshake and pool its mux (future fetches reuse it — no re-dial), while a genuinely dead peer still
blocked at the deadline is still interrupted so it cannot linger unbounded. The +100 ms grace fires
the reaper *past* the pull deadline so the pull cleanly fails soft first (a boundary interrupt can
never inject a late body into an already-decided pull). This **is** the relay-side answer to the
WP15 "bounded-receive" follow-up flagged above: the reaper bounds the pooled-mux handshake/fetch
receives *collectively* at the deadline+grace, **without** a socket-level `READ_TIMEOUT` that would
tear down idle-but-healthy pooled muxes between on-demand pulls. Failing-first:
`Regression_101_fanout_defers_interrupt_to_deadline` (loser runs to completion — RED under the old
immediate interrupt; straggler still bounded near the deadline); `Regression_146` + the full
relay suite green ×3 (fixed one pre-existing timing-flaky #146 latency assertion the deadline-grace
resolves cleanly).

**Deployed + verified live** (`deploy/relay-fly/20260716T010536Z`, image
`deployment-01KXM6Z70Q7864ZBZGF3PBZ3HS`, 6 machines rolled to v42): the deploy also cleared a
pre-existing **fra accept-path wedge** — `fra` proxy connect-timeouts **104 → 0 per 60 s**,
heartbeats resumed. After a ~14 min warmup soak the fleet is fully settled: on both `fra` and `iad`,
`terminated LOCAL` **0/60 s** (body-fetch pool **0**, header-follow **0**), proxy-timeouts **0**, and
all three nets at Δ=0 with fra≡iad tips (fleet consensus). The transient warmup churn (~124/60 s of
`cs.i r1/s1 bf.i r0/s0` header-follow re-anchor, `:3003`-heavy) was **leios re-anchoring across the
freshly-rolled fleet** (leios `slot=-1` → `1300724`), a *separate* path from R-FANOUT, and settled
to 0 once leios acquired a tip — not a persistent defect. Live body-fetch demand was light during
verification (`ext=0–5` peers), so the deterministic proof of the fan-out fix is the unit test; the
live "0 fan-out churn" corroborates.
