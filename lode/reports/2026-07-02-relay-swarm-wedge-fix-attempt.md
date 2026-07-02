---
type: Report
title: "Relay swarm wedge — fix attempt, regression, rollback, and what we learned"
date: 2026-07-02
---

# Relay swarm wedge — fix attempt, regression, rollback, and what we learned

> **Strategic framing (owner):** the **relay path must work** — the `socat`/WireGuard forwarder is a
> temporary crutch we want to **retire**. The datacenter fan-out is the `bean-relays` fly app **and**
> the `bean-sentry` fly app; **both must work properly**. This report is the record of one attempt to
> make the relay's preprod fan-out correct, so the next attempt starts from evidence, not zero.

## TL;DR

- **Symptom:** preprod block-adoption sat at ~57–71% (vs preview ~87.5%). The `bean-relays` fly app —
  bean's datacenter fan-out — served a **stale/empty** chain from **4 of its 5 regions**; only the
  single producer-fed *ingress* machine served the current chain.
- **Root cause (correct):** the ingress relay's shared `WindowedChainReader` was **shallow** (~28
  blocks deep, not the ~k it is sized for). A swarm sibling that fell a little behind offered
  checkpoints *below* the ingress window bottom → `IntersectNotFound` → the (correct, #33) EXTEND-ONLY
  SKIP invariant froze it forever. The ingress was shallow because it anchored at whatever recent
  point sat in its window when the producer connected and then grew **forward-only** (an archival
  producer *has* that point, so the checkpoint intersect never fell through to the ORIGIN backfill).
- **Fix (correct in isolation, wrong in production):** make the ingress **deep-backfill** an
  under-filled window (re-anchor at ORIGIN so the producer's `relayBackfill` reader serves the recent
  ~k suffix). Unit-tested red-first; all guard suites green; deployed; **initially verified all 5
  machines current + deep.**
- **Regression:** ~30 min later the whole fleet **froze ~1170 blocks behind** (worse than before). The
  producer→relay `:4002` backhaul is **unstable** (`fly-proxy-p2p/tls/tcp-backhaul` errors), so the
  ingress follow keeps reconnecting; **each reconnect re-triggered the full-k deep-backfill** before it
  could complete → perpetual restart, never catches up.
- **Response:** rolled back to the pre-fix image (fly v11). Post-rollback the relay is **still stuck**
  ~1170 behind *on the old code too* → the `:4002` backhaul flakiness is **infrastructure**,
  pre-existing (the relay was already 4/5 broken before any change today).
- **Not affected:** the producer is healthy and forges when elected; the **socat path (the dominant
  preprod egress) stayed healthy and current** the whole time.

## Timeline / what we tried (chronological)

1. **Wrong first conclusions (corrected):** "near-ceiling / inherent VRF races", then "topology /
   discovery gap." Both were falsified by measurement:
   - Classified 10 recent preprod losses vs Koios: **7/10 were LONE-competitor losses where bean
     forged 5–38 slots (seconds) EARLIER and still lost** → a real diffusion gap, not inherent.
   - `RelayProbeMain` per-machine (bypassing anycast): **fly relay preprod side had ~0 real external
     peers**; and **`outbound:*.pulling our chain` = 0 on both nets** — the core relays bean *follows*
     never pull bean's chain (standard P2P: an inbound dialer is served, not promoted to sync-from).
     bean's only working egress is peers that DIAL it (socat, 146 pulls).
2. **Per-machine probe found the fault line:** `fly ssh --machine <id> -C 'java -cp /opt/node-app/lib/*
   com.zw3rk.bean.node.relay.RelayProbeMain localhost 3002 1 [slot hash]'`. Only the ingress was
   current; others stale (7h) / empty (`relayTipSlot=-1`). **Anycast probing is misleading — always
   probe each machine's localhost.**
3. **Localized the depth bug:** probed the ingress with points *below* its tip — it held a point ~28
   blocks back but **not** ~175 / ~316 back. So the ingress window was ~30 blocks deep, not k=2160.
4. **Read the producer's backfill:** `ChainDbChainReader.nextHeader` serves the *immutable tip*
   (≈ tip−k) as the block-after-origin **only on an ORIGIN intersect** (`relayBackfill=true`). A
   non-empty stale ingress intersects at its stale tip instead → forward-only → shallow.
5. **Implemented the fix (see below), TDD, deployed via `make relay-fly-deploy` (fly v12).**
6. **Initial verification passed:** all 5 machines current (within ~40 slots of live) + deep (held a
   ~250-block-back point). Looked like success.
7. **Regression surfaced ~30 min later:** all 5 frozen ~1170 blocks behind. Diagnosed the re-trigger +
   the `:4002` backhaul instability.
8. **Rolled back to v11.** Confirmed the relay is stuck even on the old code → infra-level `:4002`
   flakiness. Stopped churning (the relay had been deploy/rollback/restarted ~8× by this point).

## The fix (kept on branch `relay-swarm-wedge-fix`, commit `b23578f1c`)

Do **not** redeploy this as-is — it regresses (see below). The design is close; the re-trigger under a
flaky connection is the flaw.

- `FollowPolicy` — new `deepBackfillMinHeaders` field. `ingress(int)` sets it; `swarm(...)` leaves it
  `0` so swarm followers never clear a co-written window (the #33 cascade guard is preserved).
- `N2nFollowEngine.run` — after the normal intersect, if `deepBackfillMinHeaders > 0` and
  `sink.headerCount() < deepBackfillMinHeaders` and the upstream offers `IntersectFound(ORIGIN)`, then
  `rollbackTo(ORIGIN)` and re-anchor at ORIGIN (the producer serves the immutable tip → fills ~k deep).
- `WindowedChainReader` — added `maxHeaders()`.
- `RelayFollower` — both ingress entry points (`follow` dial-mode and `syncInto` topology-i) pass
  `window.maxHeaders() / 2` as the threshold (ingress only; swarm passes 0).
- **Test (KEEP — it is valid):** `Regression_relay_ingress_deep_backfills_shallow_window` drives the
  production `RelayFollower.follow` against a non-genesis `relayBackfill` producer with the window
  pre-seeded shallow (tip-only); pre-fix it stays tip-only, post-fix it deep-backfills to the immutable
  tip. **Verified red-first** (disabling the guard fails it). Guard suites stayed green: `Regression_33`
  (cascade), `NonArchivalBackfillSwarmIT`, `RelaySwarm`, `RelayUpstreamListener`, `MultiNetworkRelay`.

## Why it regressed (the lesson the unit test missed)

The unit test assumes a **clean, stable** upstream connection. Production is not:

- The producer→relay `:4002` backhaul emits `could not proxy TCP data … fly-proxy-p2p/tls/tcp-backhaul:
  unexpected end` — the TCP shows ESTABLISHED but data **stalls mid-stream**, so the ingress follow
  drops and reconnects repeatedly.
- On **every** reconnect, `N2nFollowEngine.run` re-evaluates the guard. Because the flaky link drops
  the deep-backfill **before** it fills past `maxHeaders/2`, `headerCount` stays low → the deep-backfill
  **re-fires**, `rollbackTo(ORIGIN)` **clears the window again**, and the relay restarts the full-k
  backfill from scratch. It never converges → frozen ~1170 behind.
- Pre-fix, the ingress grew **forward-only** from a shallow anchor — cheap, so even with reconnects it
  stayed near-current (shallow-but-current). The fix replaced a cheap-and-current behavior with an
  expensive-and-never-completing one under a flaky link.

## Infrastructure finding (needs its own investigation)

- The `bean-relays` fly app advertises **one anycast IPv4** `149.248.207.219` (`fly.toml`
  `PUBLIC_IP`), 5 machines (fra/nrt/sin/iad/syd), 256 MB each, `-Xmx160m`.
- The producer (darwin-2, NAT'd) **dials** `:4002` (anycast → nearest machine = the ingress). The
  ingress follows the producer; the other 4 get the chain via the intra-fly-6PN **swarm**.
- **The `:4002` producer→ingress backhaul is unstable** (fly-proxy p2p errors). This alone will keep
  the ingress from staying current regardless of relay code. **Before any relay-code re-work, the
  `:4002` path stability must be understood** — e.g. is anycast re-routing the long-lived dial-in? Is
  the 256 MB box OOMing under the hot-window body fetch (600 full bodies)? Is `--strategy immediate`
  vs rolling relevant? Is a dedicated (non-anycast) per-region upstream needed?
- Corroborating: the swarm mesh connections churn (`bf.i r0/s0` — 0 blocks fetched, ~423 conns/110s),
  and external real peers on `:3002` were ~0 in a 110s sample (15 internal fly-6PN, 0 external).

## What is actually healthy (don't lose sight of this)

- **Producer:** current tip, forges in 2–8 ms when elected. Long forge gaps (~40 min) are normal
  leadership sparsity, not a wedge.
- **Socat path (the dominant preprod egress):** producer → `x86_64-linux-1` socat → ~18–20 peers
  pulling **current** blocks. Healthy throughout. This is why bean still lands 57–71% despite the dead
  fly relay. It is the crutch we want to retire — but it works.

## Proper re-work plan for the deep-backfill (#87)

1. **Make the deep-backfill idempotent under reconnects.** It must fire **once** to establish a deep
   anchor and then **never re-clear** a window that already has one. Options: track "a deep anchor was
   established" per window/session; or only deep-backfill when the window bottom is genuinely far above
   the upstream's immutable tip *and* we have not just done so; or make a partial backfill count as
   progress (resume forward from where it got to) rather than restart from ORIGIN.
2. **Never discard progress on a flaky link.** `rollbackTo(ORIGIN)` on every reconnect is the killer.
   Prefer *extending* the window over *clearing* it; if clearing is unavoidable, gate it hard.
3. **Test with a simulated dropping upstream** — the missing coverage. A fake upstream that drops the
   connection mid-backfill, reconnects, and must still converge (not loop).
4. **Fix the `:4002` backhaul stability first** (infra) — a correct relay follow cannot converge over a
   link that stalls mid-stream. This is arguably the *prior* problem.
5. **Re-evaluate the swarm depth requirement.** Deep-backfilling the full k (2160 blocks, 600 with full
   bodies) on a 256 MB box may be too heavy; a shallower-but-sufficient depth (e.g. enough that swarm
   followers within the hot window intersect) may be the right target, but the producer's `relayBackfill`
   currently anchors at the immutable tip (tip−k) — changing the served depth is a producer-side change.

## Open questions

- Is the `:4002` instability anycast re-routing the long-lived dial-in, box OOM, or fly-proxy p2p? (own it separately)
- Should the producer dial **multiple** relay ingresses (per-region) instead of one anycast, so no single flaky link starves the fleet?
- **Sentry** (`bean-sentry` fly app) — the owner flagged it must work too; not covered here, needs its own health pass.
- Is retiring socat blocked *only* on the relay, or also on getting real external peers to dial the relay (the PeerSharing/discovery angle from earlier)?

## Artifacts

- Branch `relay-swarm-wedge-fix`, commit `b23578f1c` (flawed impl + **valid** regression test — keep the test, rework the impl).
- Rolled back live to fly **v11** (`registry.fly.io/bean-relays:deployment-01KWC7MXNV9FHJ8JCWDQG9Q98R`).
- Probe: `RelayProbeMain localhost 3002 1 [slot hash]` per machine via `fly ssh --machine <id>`.
- Machine IDs: fra `185743da94d308`, sin `48ed19df225428`, nrt `2879720c516398`, iad `839520b77070e8`, syd `d8925e0a346398`.
- Task #87; goal memory `goal-forge-every-block-preview-preprod`.
