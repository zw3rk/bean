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
