---
type: Decision
title: "Leios fetch server: a request for a missing EB is skipped, not a disconnect (BF-7)"
date: 2026-12-18
tree: origin/master a035d6fe3 + BF-1/2/3
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Missing-EB serving response (BF-7)

## Context

The node-gym LEIOS-W51 campaign (finding N6, `docs/replays/LEIOS-W51/N6/summary.md` in node-gym)
sent 32 codec-valid LeiosFetch (MP19) `BlockRequest`s for an EB point the victim does not hold.
This is the distilled form of the fork/promotion race: a fetch arrives for a body that was never
retained or was evicted between promotion and fetch.

- **Haskell** (`cardano-node 11.3.0.164`): traces `LeiosFetch.Server.UnknownBlock`, throws
  `ExnLeiosUnknownBlockRequested`, and the mux takes the whole connection down (32/32). Upstream
  records the promotion race as an open TODO (`Server.hs:170-175`).
- **Bean**: `DemoLeiosFetchServer.serve` logs `⚠️ LeiosFetch: no EB body … skipping` and keeps the
  responder alive (32/32). This guard was added for #126: an uncaught miss used to drop the
  per-peer responder, the relay fell behind the tip, and the producer forged stale.

## Decision

Keep Bean's behavior. A request for a missing EB body is logged and skipped; the connection and
the responder stay up. Bean does not mirror the Haskell disconnect.

Reasons:

1. The miss is usually honest. Under the promotion race the requester did nothing wrong, so
   tearing down its connection (and every other mini-protocol on it) punishes an honest peer.
2. #126 showed what losing the responder costs Bean operationally: a lagging relay and stale forges.
3. It costs an attacker nothing extra. Each skipped request is one store lookup and one log line,
   the same lookup Haskell does before it throws.

## Known cost

The requester gets no reply for that point. Its own fetch timeout has to recover the request.
A Haskell client sees the same outcome as a dropped request.

## Re-evaluate when

Upstream fixes the promotion race (`Server.hs:170` TODO) and settles the reply semantics for an
unknown block. If upstream defines an explicit "not found" reply or keeps the disconnect as
specified behavior, align Bean then (BF-7 in `LEIOS-W51-BEAN-FAILURES.md`).

No code change is made for BF-7.
