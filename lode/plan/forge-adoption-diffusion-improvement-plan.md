---
type: Plan
title: "Forge adoption & diffusion improvement plan — tip-currency-first, ranked by adoption ROI"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Forge adoption & diffusion improvement plan

**Status:** partially landed (source-backed addendum 2026-07-05). Commissioned by the owner from a
three-agent research round + a P2P-governor deep-dive + a Leios-cert investigation, then critically
reviewed and synthesized here. The original plan text below was written before the later July 5
implementation stack; read it with the addendum here first.

**2026-07-05 ground-truth addendum:** current local `master` includes source/test-backed landings for
P0.1 `--forge-veto monitor` guard preservation (`9b37fff0d`,
`Regression_142_forge_veto_monitor_keeps_guard`), P0.3 announce-first/lazy body/async telemetry
(`48091f381`, `Regression_141_announce_first`, `Regression_141_forge_service_defers_body`), P1.1
VRF-aware equal-height forge gate (`21f0803f0`, `Regression_143_vrf_aware_forge_gate`), P1.2 slow
reference churn (`bbafdaa17`, `Regression_144_follow_stability_slow_churn`), P1.3 opt-in Leios
upstream diversity floor (`d5df8e24c`, `Regression_110_leios_pool_relay_discovery`), P2.1 wider
relay active fan-out cap (`3c5a913b2`, `Regression_147_relay_fanout`), P2.2 body-fetch latency
(`5252b24d3`, `Regression_146_body_fetch_latency`), P3.2 trace additions 6.1-6.5 (`61dc3de51`,
`32e35ef43`, `d052d2dbb`, `806356a91`), and sub-ms `total_ms`/`wake_ms` CSV precision
(`53552c6f7`, `Regression_148_forge_metrics_subms_total_wake`). The deploy-lockstep commit
`59ab02f23` moved darwin-2 to bundle `cardano-bean-5252b24d3`. This does **not** close P2.3, P3.1,
Phase 4, Phase 5, or the live 90%+ adoption acceptance; keep those as open until their own code
and/or operator evidence lands.

**One-line:** bean forges blocks that orphan not because they fail to *diffuse* but because
they are born on a **stale / sibling / worse-VRF parent** — the fork-selection / tip-currency
axis. This plan ranks the fixes by **adoption ROI** (win-rate moved per unit of effort/risk),
front-loads the cheap live wins and prerequisites, then attacks the dominant forge-on-fork
driver, and only afterwards spends effort on reach, Δ-race latency, forge frequency, and
robustness.

---

## The critically-reviewed synthesis (all three research agents converge)

The dominant orphan driver on **leios and preprod** is **fork-selection / tip-currency** —
bean forges on a branch that is not the network's current best (stale height, a sibling at
equal height, or the losing side of a same-slot VRF tiebreak) — **not diffusion.** The
convergent proof: blocks with **465–1301 BlockFetch pulls still orphan at reorg-depth 3**
(`forge-diffusion-leios.csv`: mean 20.3 pulls/block, max 1301, yet 219/222 ORPHANED). If
diffusion were the bottleneck, heavily-pulled blocks would land; they do not. The tip gap at
forge (leios median **52 slots**, p90 **593**, max **2552**; only 3/194 forged on a current
tip) is three orders of magnitude larger than the entire forge-latency budget (p90 ~32 ms).
See [forge-cross-network-behavior.md](../research/performance/forge-cross-network-behavior.md)
§0–1 and [forge-latency-levers.md](../research/performance/forge-latency-levers.md) §2.

Corollary: **the fix is follow-side (make bean's own adopted tip current before it forges),
not send-side.** Diffusion, reach, and latency work is real but *secondary* — it buys orphan
margin and closes the residual Δ-race, it does not move the win rate. Rank accordingly.

## What's already correct — do NOT touch

Two things the research explicitly cleared, so no effort is spent re-litigating them.
**(1) Header announce-on-forge is already prompt and event-driven.** `ChainDb.addBlock`
(`storage/.../ChainDb.java:187-197`) appends then `notifyAll()`s the followers, and the
`ChainSyncResponder` serves `MsgRollForward`/`MustReply` off that wakeup — the faithful port
of `chainSyncServerForFollower` in ouroboros-consensus; a forged block is announced to peers
within the same tick it is appended, with no polling delay. **(2) The Praos chain-order
comparator is a faithful port.** `ChainOrder.preferCandidate`
(`consensus/.../ChainOrder.java:70-105`) implements longest-chain → opcert-issueNo →
restricted-VRF-tiebreak exactly as `comparePraos` in `ouroboros-consensus/.../Praos/Common.hs:126-169`
(smaller raw VRF wins within the Δ window, first-seen keeps ties). The bug is **not** that
bean compares chains wrong — it is that the *forge gate* does not consult this comparator
(P1.1) and that bean's *adopted tip* is stale when it forges (P1.2/P1.3/P3.1).

---

## Execution order (priority, by adoption ROI)

1. **P0.1** — restore the forge-on-fork guard under `--forge-veto monitor` (highest live ROI; a live regression).
2. **P0.2** — re-mint v2 relay-auth certs for preview+preprod (unblocks relay egress + the uniform deploy).
3. **P0.3** — move announce/telemetry off the forge critical path (announce-first).
4. **P1.1** — VRF-aware forge gate (the dominant driver: forge only on the VRF-best validated tip).
5. **P1.2** — follow stability (slow, meritocratic churn; stop peer thrash that keeps the tip stale).
6. **P1.3** — leios upstream diversity (#110: follow ≥3–5 real Musashi SPOs so the best-candidate reflects the canonical chain).
7. **Phase 2** — reach + Δ-race latency (relay fan-out, body-fetch latency, warm/hot governor).
   Source state: P2.1 and P2.2 have landed in narrower as-built form; P2.3 remains deferred.
8. **Phase 3** — forge frequency + observability (σ-credit-all-20 / #167, tracing).
   Source state: P3.2 tracing landed; P3.1 σ-credit-all-20 remains open.
9. **Phase 4** — uniform node + from-genesis migration (owner Q1, #140/#137).
10. **Phase 5** — robustness + forward-compat, landed **before** any enforce flip / #110 / #115.

The P0 items are cheap and unblock everything; P1 is where the win-rate actually moves. Do not
start Phase 2+ before P1.1–P1.3 are landed — otherwise effort is spent widening a pipe whose
water is already on the wrong fork.

---

## Phase 0 — cheap live wins + prerequisites

### P0.1 — restore the forge-on-fork guard under `--forge-veto monitor` [HIGHEST live ROI]

- **bean:** `node-app/.../ProducerWiring.java:476-539` (the `if (forgeVetoMode == OFF)` block
  wrapping both the `caughtUp` gate at 495-511 and the `#101` `onBestValidatedChain` fork-choice
  gate at 529-539); the MONITOR branch `ProducerWiring.java:604-637` (returns
  `ForgeLoop.Verdict.forgeOn(tip)` at 636 after only logging). Live wiring:
  `ops/darwin-2/bean-node.sh:42,54,63,74` (`FORGE_VETO` defaults to `monitor` on both preview
  and preprod).
- **Why it hurts:** `--forge-veto monitor` is meant to be a *de-risking* observe-only mode, but
  it is implemented as **strictly weaker than OFF**. The legacy stale-tip + fork-choice skips are
  gated behind `if (forgeVetoMode == OFF)` (line 476), so any non-OFF mode *disables* them; the
  intended replacement in the MONITOR branch only computes + logs `ForgeSyncGate.forgeAction` and
  then `return forgeOn(tip)` regardless (lines 620-636). So on the two nets that actually land
  blocks, the #101 born-orphan guard that the whole plan's Phase 1 is trying to *strengthen* is
  currently **switched off in production.** This is a live regression, not a latent one.
- **Fix:** decouple *observing the new decision* from *disabling the old guard.* Keep the OFF-path
  `caughtUp` + `onBestValidatedChain` skips **active in MONITOR** (they already fail-open on the
  single-peer path via `Long.MIN_VALUE`, so they are safe to leave on). MONITOR should additionally
  compute and log the new event-driven `forgeAction` decision for comparison, but must **not**
  return `forgeOn` unconditionally while a legacy gate would have skipped. Only ENFORCE *replaces*
  the legacy skips with the bounded late-spin. Net effect: MONITOR = "OFF's guards + the new
  decision logged side-by-side"; ENFORCE = "the new decision is authoritative."
- **Risk:** LOW. Re-enabling an already-shipped, fail-open guard; MONITOR stops silently forging
  born-orphans. The only behavioural change is that MONITOR now skips the same slots OFF would —
  which is the correct baseline. Regression test: a leader slot on a demonstrably-behind tip under
  MONITOR must return the skip verdict (mirror `ForgeSyncGateTest`).
- **Acceptance:** on a synthetic multi-peer scenario where bean's tip is 1 block behind a validated
  candidate, MONITOR returns "skip" (not `forgeOn`); the log still emits the new-decision line. Live:
  after redeploy, preview/preprod born-orphan forges on a stale parent drop to the OFF baseline
  (no `⚒️  [forge-veto monitor] … forging anyway` lines on a stale tip).

### P0.2 — re-mint v2 relay-auth certs for preview + preprod

- **bean:** `node-app/.../relay/RelayAuthCert.java:136-139` (`decode` rejects the legacy v1
  arity-3 cert: *"legacy v1 cert has no network/expiry policy; re-mint a v2 cert"*). On-disk state:
  preview/preprod carry v1 certs (counter 83) which are **rejected**; leios carries a v2 cert
  (counter 85) which is accepted.
- **Why it hurts:** the fly relay's upstream-listen (producer-dials-in) path authenticates the
  producer with this cert. With a rejected v1 cert, the producer's relay egress is **dead** —
  `netstat` shows **no established :4001/:4002** connections. That means preview/preprod forged
  blocks are not being fanned out through the relay swarm (only the SSH-tunnel path), and it blocks
  the uniform `7ae6c3c69` deploy (**task #140**) because that bundle is the one enforcing v2.
- **Fix:** mint fresh **v2** relay-auth certs (5-element wire form: authVKey ‖ counter ‖ networkMagic
  ‖ expiresAtEpochSecond ‖ coldSignature, per `RelayAuthCert.encode` at
  `RelayAuthCert.java:125-129`) for preview (magic 2) and preprod (magic 1), bump the counter past
  83, install them beside the leios v2 cert, and re-establish the :4001/:4002 upstream sessions.
- **Risk:** LOW-MEDIUM. Cert minting is an ops action (owner-gated key use); the code path already
  accepts v2. Risk is purely operational (correct magic/expiry/counter monotonicity).
- **Acceptance:** `netstat` on the relay shows established :4001 (preview) and :4002 (preprod)
  upstream sessions; the relay logs a v2 cert accept; a forged preview block appears in the relay
  fan-out to a public peer (not only the tunnel). Unblocks P4's uniform deploy.

### P0.3 — announce-first: move announce + telemetry off the forge critical path (task #141)

- **bean:** the synchronous `System.out.printf` inside `forgeSlot` **after the append fence**
  (`consensus/.../ForgeLoop.java:769-780`); the CSV telemetry writes executed on the block-producer
  thread (`node-app/.../ProducerService.java:1341-1366`); and the eager `mempool.bodyTxs()` snapshot
  evaluated **before** t0 (`consensus/.../ForgeService.java:124`).
- **Why it hurts:** everything on the forge thread between "I lead this slot" and "the header is
  announced" adds directly to the time-to-announce, which is the head of the Δ-race. The residual
  ~0.62 ms is small versus the 52-slot tip gap (so this is *not* the dominant lever), but it is free
  latency on the one thread that must publish fastest, and — worse — the eager `bodyTxs()` snapshot
  materialises the block body *before* leadership is even decided, wasting work on non-leader slots
  and coupling body construction to the leadership check.
- **Fix:** (a) make the post-append log + CSV telemetry **fire-and-forget** off the producer thread
  (hand to a bounded single-consumer queue drained by a virtual thread), so the append→announce path
  contains only the append + `notifyAll`. (b) Pass a `Supplier<List<Tx>>` into `ForgeService`
  (`ForgeService.java:124`) and evaluate `mempool.bodyTxs()` **only after `isLeader`** — build the
  body lazily, after t0, once leadership is confirmed. Owner directive per task #141.
- **Risk:** LOW. No semantic change to what is forged, only *when* the body snapshot and telemetry
  run. Watch for ordering guarantees on the CSV (append order must be preserved by the drain).
- **Acceptance:** forge-stage detail shows the announce path free of the printf/CSV cost; body-build
  work is absent on non-leader slots; the `slot start → header announced` sub-time drops by the ~0.62 ms
  residual. No change in forged bytes (byte-exact vs pre-change on a replayed leader slot).

---

## Phase 1 — forge-on-fork core (the dominant driver)

### P1.1 — VRF-aware forge gate

- **bean:** `ForgeSyncGate.onBestValidatedChain` (`node-app/.../ForgeSyncGate.java:114-119`) is
  **height-only**: `return ourBlockNo >= bestCandidateBlockNo` — it compares block *number* and
  nothing else. The VRF-correct selection lives elsewhere, in `selectAndMaybeSwitch`
  (`node-app/.../MultiPeerFollower.java:2494-2565`), which *does* consult the Praos comparator. The
  two are **decoupled**: the forge gate can pass at equal height on a sibling fork that the selector
  would (correctly) reject on the VRF tiebreak.
- **Reference:** `ouroboros-consensus/.../NodeKernel.hs:574-586` — the reference forges on
  `getCurrentChain`, which is *always* the VRF-best chain because ChainSel is synchronous; there is
  no separate height-only forge gate that can disagree with fork choice. The comparator bean already
  ports faithfully is `Praos/Common.hs:126-169` (== `ChainOrder.preferCandidate`,
  `ChainOrder.java:70-91`).
- **Why it hurts:** at equal height, height-only says "we are level, forge" while the network's
  canonical tip is a *different* block at the same height that wins the VRF tiebreak. bean forges a
  sibling that loses fork choice the instant the selector runs → a born-orphan at reorg-depth ~1–3.
  This is exactly the "465–1301 pulls, still orphaned" class: the block diffused fine; it was on the
  losing side of the tie.
- **Fix:** publish the winner's identity from the selector so the forge gate can consult the VRF
  order. Beside `bestCandidateBlockNoCache` (`MultiPeerFollower.java:2500,2506`), publish a
  `volatile` `bestCandidateTipHash` + the winner's `SelectView` (the tip hash is available at
  `CandidateFragment.java:136` via `fragment.tipHash()`). Add a `ForgeSyncGate` overload whose
  **equal-height branch** consults `ChainOrder.preferCandidate` (the VRF tiebreak,
  `ChainOrder.java:70-91`): if the best candidate at equal height is strictly preferred to bean's
  own tip, skip. Gate this behind the **same** `abandonOwnForkAtEqualHeight()` policy already in
  `NodeConfig.java:209-210`. This also **refines** the blunt `--abandon-equal-height-fork` flag (a
  deliberate anti-Praos deviation, `MultiPeerSelection.java:118-128`, correct *only* for a
  no-relay sole producer per `FullNodeMain.java:1789-1790`) into a **VRF-aware** abandon that never
  surrenders a legitimately-won tie: bean keeps forging when its own VRF *wins* the tie, and abandons
  only when it *loses*.
- **Do NOT** re-add inline `adoptBestNow`. #101 removed the inline adopt from the forge thread
  (`ProducerWiring.java:520-526`) because a `selectAndMaybeSwitch` BlockFetch under `selectionMonitor`
  stalled the forge loop past a slot boundary and silently dropped leader slots (the JAVA8 miss). The
  gate must stay a **pure in-memory** check (chainDb tip + published candidate view); adoption keeps
  running on `MultiPeerFollower`'s selection ticker, off the forge thread.
- **Risk:** MEDIUM. The equal-height VRF branch must exactly match the shipped comparator (reuse
  `preferCandidate`, do not re-implement), and must fail-open when no candidate view is known
  (single-peer / sole-producer). The published `SelectView` must be a consistent snapshot (publish
  hash + view together, or the gate reads a torn pair). Regression: a synthetic equal-height sibling
  where bean's VRF *wins* must still forge; where it *loses* must skip.
- **Acceptance:** on a synthetic equal-height fork corpus, the gate's skip/forge decisions match
  `ChainOrder.preferCandidate` on every pair (byte-exact tiebreak). Live (leios/preprod): equal-height
  born-orphans at reorg-depth 1–3 drop toward the ~2 % inherent VRF-luck ceiling; no legitimately-won
  tie is surrendered (no regression in landed count on preview).

### P1.2 — follow stability (slow, meritocratic churn)

- **bean:** bean churns peers every few slots. Evidence: **233 `[multipeer]` STALL events** and
  fast-evict swapping among 7–9 peers. `StickyPeers` uses `churnFraction = 0.25`
  (`node-app/.../FullNodeMain.java:1467`), re-dialing ~5 of 20 peers per minute; the faithful slow
  churn cadence exists but is **UNUSED** (`peerselection/Churn.java:38-41` defines the 3300 s cadence
  but nothing drives it in prod). Never-strand floor: `PeerHealth.java:213-214`.
- **Reference:** `ouroboros-network/.../Diffusion/Configuration.hs:61-72` (targets: active 20 /
  established 30 / known 150, +bigLedger 15/10/5) and `.../Churn.hs:670-697` (deadline churn cadence
  **3300 s + U[0,600]**, bulk-sync **900 s + U[0,60]**, decrease by 20% floored at 1). The reference
  churns **slowly and meritocratically** — it demotes the worst peer occasionally, it does not swap a
  quarter of the active set every minute.
- **Why it hurts:** churning the active set every few slots means the peer that would have delivered
  the *current* tip is frequently just-evicted or just-added and not yet hot — so bean's adopted tip
  lags, and the forge gate (P1.1) then either vetoes (good, but a missed forge) or the block is born
  stale. Peer thrash is a *direct* cause of tip staleness. It also produces the STALL storm.
- **Fix:** slow the base churn cadence to the reference (3300 s deadline / 900 s bulk, with the
  jitter), and re-key retention on **real fetch contribution / tip-delivery** (keep the peers that
  actually deliver the current tip, per `PeerMetrics`/`RttTracker`), while keeping the fast eviction
  of **genuinely DEAD** peers (the `PeerHealth` never-strand floor stays). Wire the existing
  `Churn.java` cadence into prod instead of the 0.25 `StickyPeers` fraction. Reuse the existing
  follow loop and peer-selection components (do not reinvent — per the reuse directive).
- **Risk:** MEDIUM. Slowing churn risks holding a *degrading* peer too long; the tip-delivery keying
  must demote a peer that stops delivering the current tip promptly, and the DEAD-peer fast path must
  remain. Over-slow churn on a small peer set (leios's ~1 upstream) could strand — but that is what
  P1.3 fixes.
- **Acceptance:** leios `[multipeer]` STALL/churn events drop **10×+** (233 → ~20s); tip-gap-at-forge
  **median < 5 slots** on the nets with real peer diversity. No increase in "stuck on a dead peer"
  incidents (DEAD eviction latency unchanged).

### P1.3 — leios upstream diversity (#110)

- **bean:** leios follows **ONE** hub. `ops/darwin-2/bean-node.sh:101-102` sets
  `--target leios-node…:164` + `--peers leios-node…:3001` + `--ledger-peers 8`, but `--ledger-peers`
  finds no *distinct* upstreams because **all magic-164 stake advertises that one relay** in the
  peer snapshot. So the "multi-peer" follow degenerates to a single upstream.
- **Reference:** the magic-164 pool-relay record format (Dijkstra pool registration relays) — the
  on-chain source of real SPO relay addresses to discover, cross-checked against a live Musashi pool
  registration.
- **Why it hurts:** with one upstream, `bestCandidateBlockNo` reflects only that hub. If the hub lags
  or feeds bean a stale/sibling branch, bean has **no corroborating peer** to reveal the canonical
  tip — so the P1.1 gate has nothing better to compare against and the tip stays stale. Single-upstream
  follow is the structural reason leios's tip gap is 52 slots: there is no second opinion.
- **Fix:** discover real magic-164 SPO relays **on-chain** by extending `LedgerPeerDiscovery` /
  `LedgerPeers` to parse **Dijkstra pool-relay records**, and follow **≥3–5** distinct upstreams. A
  corroborating upstream makes `bestCandidateBlockNo` reflect the network's canonical chain → the
  existing (now VRF-aware, P1.1) gate correctly vetoes the stale forge, and P1.2's tip-delivery keying
  has real peers to rank.
- **Risk:** MEDIUM. New record parsing (Dijkstra pool-relay records are a moving CDDL target on
  Musashi; parse defensively, fail-soft on unknown fields). Discovery must not regress the preview/
  preprod ledger-peer path.
- **Acceptance:** leios follows ≥3 distinct magic-164 SPO relays (verified in the peer-connection
  log); `bestCandidateBlockNo` tracks the KleioScan tip within a few slots; combined with P1.1/P1.2,
  the leios forge-on-stale-tip rate (currently 174/194 forges on a >10-slot-stale tip) collapses.

---

## Phase 2 — reach + Δ-race latency (secondary: orphan margin, not win-rate)

### P2.1 — relay governor-driven downstream fan-out

- **Current source state (2026-07-05):** the old hard cap of 10 is no longer current.
  `RelayBootstrapDialer.DEFAULT_MAX_DIALLED_PEERS` defaults to 20 and is tunable via
  `-Dbean.relay.maxDialledPeers`; `Regression_147_relay_fanout` proves the relay admits and actively
  dials/serves a downstream beyond the old-10 cap. This is a **reach widening**, not the full
  original stake-weighted/governor design.
- **Why it hurts:** the relay reaches only a handful of downstreams and dials none by stake weight, so
  a forged block fans out to a narrow, arbitrary slice of the network — this is the `ext_pulls = 0` /
  hot-peer-promotion gap seen in the relay-diffusion CSVs (external peers connect warm but never get
  promoted to BlockFetch-hot). Reach is a *diffusion* lever (secondary to tip currency), but a narrow
  fan-out widens the Δ-race and costs orphan margin.
- **As-built fix:** raise the active dial cap and keep serving every dialled downstream the full
  responder bundle. Stake-weighted ordering remains deferred because the crypto-free relay does not
  fold ledger state; `RelayBootstrapDialer` documents the producer-written peer-snapshot option that
  would let the relay feed stake-weighted relays into `LedgerPeers.selectBig` without importing
  ledger-conway.
- **Risk:** MEDIUM. More outbound connections on a 256 MB relay tier — watch RSS (do not bump to
  512 MB without a proven OOM). Governor on a crypto-free relay must not import a ledger dep.
- **Acceptance:** source-level cap/dial proof is covered by `Regression_147_relay_fanout`. Live
  relay `ext_pulls > 0`, downstream consumer count, and any stake-weighted-majority claim remain
  operational/evidence gates; do not claim them from the code change alone.

### P2.2 — body-fetch latency

- **Current source state (2026-07-05):** the two source-level latency regressions are fixed. At tip,
  `N2nFollowEngine.flushHotBatchNow(1, 1)` flushes the single hot block immediately while bulk
  catch-up keeps batching; `SwarmBodyFetcher` fans body requests out in parallel and production wiring
  uses `SwarmConnectionPool` to reuse pooled, pre-authenticated muxes. `Regression_146_body_fetch_latency`
  pins flush-at-tip, bulk batching, parallel fail-soft deadline, and connection-pool reuse.
- **Reference:** `ouroboros-network/.../BlockFetch/Decision.hs:251` — BlockFetch runs on a **forked
  decision thread** and `fetchDecisions` re-runs on every candidate change, so a new tip's body is
  requested immediately, not batched.
- **Why it hurts:** (a) at tip, target == 1 (the :256 single-feed), so batching to 32 just delays the
  one block that matters by a round trip. (b) per-body fresh-TCP + handshake, serially, at 5 s timeout,
  is the worst case for the volatile-window body the producer needs *now* — it serialises latency the
  reference parallelises.
- **As-built fix:** exactly the above source-level change landed in `5252b24d3`.
- **Risk:** MEDIUM. Immediate-flush must not thrash BlockFetch under a real batch backlog (only flush
  when target == 1). Pooled muxes add lifecycle/state to manage; sub-second deadline must fail-soft to
  another peer.
- **Acceptance:** the code-level behavior is regression-covered. The measured live p90 and adoption
  impact remain operational evidence, not a claim closed by this plan.

### P2.3 — warm/hot governor (real established tier)

- **bean:** the P2P governor is compute-only in prod. `PeerSelectionLoop`/`Driver`/`ChurnScheduler`
  are **never instantiated** — only `ShadowGovernor` computes + logs
  (`node-app/.../ShadowGovernor.java:53-58`). So connected == active == hot; there is **no warm /
  established tier**, and the ceiling is a flat `--ledger-peers 20`. The `--warm-pool` machinery exists
  (Stages 1+2 landed) but is off.
- **Why it hurts:** with no warm pool, a demoted/evicted peer must be **cold-dialed + handshaked** from
  scratch before it can deliver a block — adding connection latency exactly when bean needs a fresh
  upstream (tip staleness again). A warm established pool promotes instantly.
- **Fix:** either run the real driver (`PeerSelectionLoop`/`Driver`/`ChurnScheduler`) in prod, **or**
  maintain a warm established pool at ~1.5–2× the active target that promotes to hot instantly.
  Ties **task #64**.
- **Risk:** MEDIUM. Running the full driver is a larger surface; the warm-pool-only option is the
  smaller step. Warm connections cost sockets/RSS on the shared box — size against the 3-JVM
  co-tenancy budget.
- **Acceptance:** a demotion→promotion no longer incurs a cold-dial+handshake; warm pool holds ~1.5–2×
  active; time-to-hot for a replacement upstream drops to sub-RTT.

---

## Phase 3 — forge frequency + observability

### P3.1 — σ-credit-all-20 (from-genesis EB-aware fold; #167 / #126)

- **bean:** `FullNodeMain.java:1118` calls the **2-arg** `FromGenesisCertStateReplay.rebuild` with an
  **empty EB resolver** (`FromGenesisCertStateReplay.java:97`) → the fold is **RB-only** → ~18 of 20
  pools end with σ = 0 because EB-carried delegations are dropped. The EB tx bodies live **only in
  memory** (`LeiosProducerService.java:144`) and are never persisted. The **3-arg EB-aware fold is
  COMPLETE but inert** (`FromGenesisCertStateReplay.java:120-161`, `EbFoldingBlockSink.java:62-69`,
  `Regression_167`).
- **Why it hurts:** with 18/20 pools at σ = 0, bean has **1/10th the leader slots it should** on
  from-genesis nets (leios) — and the two credited pools compute σ off an incompletely-folded ledger.
  Combined with the `no_eta 75.9 %` storm (`led-slot-outcomes-leios.csv`), leios's leadership machinery
  is not trustworthy, which is *the structural reason* leios's tip is stale (feeds P1). This is the
  frequency + correctness lever behind the whole leios orphan story.
- **Fix:** (a) **persist EB tx bodies durably** — bean-index already has the EB `rawBytes` + tx-ref
  hashes (`LeiosEbTxRefs.java:23`), so wire a durable EB-body store; (b) **flip to the 3-arg rebuild**
  (`FromGenesisCertStateReplay.java:120-161`) with a real EB resolver; (c) **widen EB retention during
  catch-up** so the resolver can find the bodies; (d) fix the **#126 no-EB-body follow crash** (a
  follow that references an EB body bean did not retain must fail-soft, not crash).
- **Risk:** MEDIUM-HIGH. Touches the from-genesis fold correctness path; a wrong EB fold silently
  mis-credits σ (the exact failure it fixes). Gate behind `Regression_167` + a synthetic ground-truth σ
  test (per the CLAUDE.md synthetic-ground-truth guidance: construct known EB-carried delegations,
  assert per-pool σ by construction).
- **Acceptance:** on leios from-genesis, all 20 stake-bearing pools show σ > 0 (18/20 → 20/20 credited);
  `no_eta` rate collapses once η settles on the fuller fold; leader-slot count rises ~10×; the #126
  crash is replaced by a fail-soft skip (regression test).

### P3.2 — tracing (5 additions, from the diffusion RCA)

- **bean & fix (each a small, additive trace):**
  1. **(6.1) distinct-external-pull + first_external_pull_ms** in
     `DiffusionTracker.recordPull:273-335` — so "did a *distinct external* peer pull, and how fast?"
     is measurable, not inferred.
  2. **(6.2) hot/warm-by-path connectivity gauge** in `ConsumerSummaryLogger.summaryLine:91-105` —
     surface the (missing) warm tier from P2.3.
  3. **(6.3) relay-egress health gauge** in `RelayUpstreamClient.serve:118-184` + the relay's own
     `downstream consumers = N` — makes the P0.2 dead-egress and P2.1 fan-out visible.
  4. **(6.4) forge-outcome attribution join** — join `forge-diffusion` ↔ `forge-adoption-decided` by
     block hash into one row: `(verdict, reorg_depth, distinct_external_pulls, dominant_path)`. **The
     highest-value artifact** — it turns "was it diffusion or fork-choice?" from a manual CSV
     cross-reference into one attributed row per forge, and would have proven the tip-currency thesis
     directly.
  5. **(6.5) cert/version visibility at startup** — log the relay-auth cert version + magic + expiry
     (catches the P0.2 v1/v2 mismatch at boot instead of via `netstat`).
- **Reference:** `cardano-node` `BlockFetchServer`/`ChainSync` `TraceLabelPeer` — per-peer labelled
  tracing is the reference's model; bean's aggregate counters lose the per-peer attribution.
- **Why it hurts:** the research round repeatedly had to *infer* diffusion vs fork-choice from
  disjoint CSVs and even found the adoption verdict is a **follow-back artifact** (mis-logs on-chain
  blocks as ORPHANED — `ForgeAdoptionTracker.java:27-61`). Without attribution tracing, each future
  investigation re-derives the same joins by hand.
- **Risk:** LOW. Additive tracing; keep it off the forge critical path (route through P0.3's async
  drain).
- **Current source state (2026-07-05):** 6.1 is in `DiffusionTracker`/`DiffusionTrackerTest`; 6.2 is
  in `ConsumerSummaryLogger`/`ConsumerSummaryLoggerTest`; 6.3 and 6.5 are in `RelayEgressStatus` and
  `RelayUpstreamClient`; 6.4 is `scripts/forge-attribution-join.sh` with
  `scripts/test/forge-attribution-join-test.sh`. The `53552c6f7` / #148 follow-up additionally keeps
  `forge-metrics` `total_ms` and `wake_ms` at 3-decimal sub-ms precision.
- **Acceptance:** source/test-backed tracing is landed. Live dashboards/reports consuming the new
  columns and any conclusion drawn from them remain separate evidence work.

---

## Phase 4 — uniform node + from-genesis migration (owner Q1, task #140)

Sequenced, canary each step:

1. **v2-cert re-mint** (P0.2) — prerequisite; `7ae6c3c69` rejects the legacy v1 certs.
2. **Uniform `7ae6c3c69` deploy** across all three producers (owner: same bundle, all nets), **canary
   each net** before the next (deploy ships scripts, restarts stay owner-gated per the darwin-2 rules).
3. **Migrate preview/preprod OFF `--snapshot`** (`bean-node.sh:47,67`) **to from-genesis** — the M8
   goal. Once preview/preprod run from-genesis, **#137** (the from-genesis η/σ family) applies to them
   too, so P3.1 must land first (otherwise preview/preprod inherit leios's σ under-credit). Per
   `CLAUDE.md`: from-genesis is the **default**, a Conway Mithril snapshot is a **fallback**.

- **Risk:** HIGH (operational). A from-genesis migration on a live producer is a cold refold; sequence
  it behind P3.1 (σ correctness) and a proven catch-up, canary on one net, keep the snapshot bundle for
  instant rollback.
- **Acceptance:** all three producers on `7ae6c3c69` (git tag per deploy); preview/preprod resume
  from-genesis with correct η/σ (20/20 pools credited) and continue landing blocks; snapshot path
  retained as fallback.

---

## Phase 5 — robustness + forward-compat (land BEFORE enforce / #110 / #115)

These harden the forge path so the Phase 1 gate and the enforce flip are safe, and keep the leios
codec forward-compatible with the moving Dijkstra CDDL.

- **Per-pool late-spin thread.** ENFORCE late-spin runs on a **single shared** block-producer thread
  (`ProducerService.java:1016`); `LateForgeSpinner` blocking there **blocks all pools**. Give each pool
  its own virtual thread so a bounded spin for one pool cannot stall the others (the JAVA8-miss class,
  now on the enforce path). *Prereq for any enforce flip.*
- **Always-on tip monotonicity.** Add an unconditional `tip.slot ≥ currentSlot` monotonicity guard at
  forge (`ForgeLoop.java:579-587`), mirroring `NodeKernel.hs:846-886` — never forge on a tip whose slot
  is ahead of the wall-clock slot (a future-slot lie / clock skew).
- **Streaming BlockFetchServer.** `BlockFetchServer.java:143-186` double-reads the block bytes; stream
  once. Cuts relay egress cost + a copy on the send path.
- **PeerSharing discovery ON.** `NodeConfig.java:345` defaults PeerSharing **off**; turning it on
  improves upstream diversity (aids P1.3) and tip currency.
- **Guard `abandonOwnForkAtEqualHeight` never leaks onto a relayed / multi-peer producer.** It is a
  deliberate anti-Praos deviation correct **only** for a no-relay sole producer
  (`MultiPeerSelection.java:118-128`, `FullNodeMain.java:1789-1790`); P1.1 refines it to VRF-aware, but
  the *blunt* form must be provably unreachable on a producer with relay/multi-peer follow.
- **Concurrent multi-peer body fetch** for #110 — a corollary of P1.3 + P2.2 (bodies from ≥3 upstreams
  in parallel).
- **Leios cosmetic — verify the no-cert RB `leios_cert` byte.** Confirm a real Musashi no-cert RB
  encodes the leios-cert field as **nil `0xf6`** vs bean's **`[]` `0x80`** (`ForgeLoop.java:623-626` →
  `DijkstraBlock.java:189-191`, the #125 tension). Byte-exact adoption depends on matching this; verify
  against a live Musashi RB before assuming either.
- **CIP-176 non-segregated forge switch.** `NonSegregatedBlockBody.java:34-55` is staged but gated on
  the Dijkstra CDDL freeze — keep it inert until the freeze, then flip.

- **Risk:** MIXED. The per-pool thread + tip monotonicity are LOW-risk hardening; the CDDL-gated leios
  items must stay inert until the freeze (do not chase a moving spec into enforce). None of Phase 5 is
  on the critical path to win-rate — it is the safety envelope for enforce/#110/#115.
- **Acceptance:** a blocked late-spin on one pool does not delay another pool's forge (synthetic
  multi-pool test); the tip-monotonicity guard rejects a future-slot tip; the no-cert RB byte is
  confirmed against a live Musashi block (documented either way).

---

## Cross-links

- **Research (this plan's evidence base):**
  - [lode/research/performance/forge-cross-network-behavior.md](../research/performance/forge-cross-network-behavior.md)
    — the tip-currency-not-stake thesis, the win-rate-cause ranking, the 465–1301-pulls-still-orphan proof.
  - [lode/research/performance/forge-latency-levers.md](../research/performance/forge-latency-levers.md)
    — where forge *time* goes (per-stage split) and why the ms-tail is negligible for adoption vs the
    52-slot tip gap.
- **Handoff (pickup state):**
  - [lode/handoff/2026-07-05-leios-90pct-adoption.md](../handoff/2026-07-05-leios-90pct-adoption.md)
    — the 90%-adoption lever stack landing state, deployed bundles, and the measurement caveat.
- **Related plans:**
  - [lode/plan/leios-relay-wiring-and-orphan-rca.md](leios-relay-wiring-and-orphan-rca.md) — the
    100%-orphan RCA, tip-gap evidence, relay-is-enhancement verdict.
  - [lode/plan/adoption-latency.md](adoption-latency.md) — the preview tip-lag analog (pipelined
    ChainSync + tip-delivery peer ranking).
  - [lode/plan/leios-full-node-roadmap.md](leios-full-node-roadmap.md) — #110 multi-peer follow, #115
    EB production, the roadmap this plan's Phase 1/4 feed.
