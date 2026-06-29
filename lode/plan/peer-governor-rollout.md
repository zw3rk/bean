---
type: Plan
title: "Peer-selection-governor rollout (shadow → flag → flip)"
---

# Peer-selection-governor rollout (shadow → flag → flip)

> **STATUS 2026-06-29 — SHADOW stage IMPLEMENTED.** The governor's would-be peer
> decisions are computed + logged in the live follow loop behind `--peer-governor`,
> defaulting OFF, with **zero change to live peer selection in any mode**. The flag
> and flip stages below are **reserved** (`--peer-governor flag|enforce` throws). See
> [the governor research digest](../research/ouroboros-network/peer-selection-governor.md).

bean already has the **pure** peer-selection governor (the decision core) — slices 2–6
in the [research digest](../research/ouroboros-network/peer-selection-governor.md):
`PeerSelectionGovernor.decide(state, targets, policy)`, `PeerSelectionState`,
`PeerSelectionTargets`, `PeerSelectionPolicy.byQuality(PeerMetrics)`,
`PeerSelectionAction`. What it does **not** yet do is **drive the live followed set**.
The live curation path on a running node is a different, simpler machine:

- `MultiPeerFollower.follow(peerSupplier, running, reconcileMillis)` — every ~60 s
  re-reads a ledger-peer sample (`GovernorPeerProvider` + `StickyPeers`) and
  `reconcile(...)`s it against the connected set (`delta` → start/stop peer threads);
- `PeerHealth` fast-evict — every ~4 s drops peers that fall behind the field / go silent;
- `StickyPeers` — keeps ~75 % of peers across reconciles, ranked by tip-delivery recency.

The two are not connected: the governor's promotion/demotion guards never touch which
peers `MultiPeerFollower` follows. Wiring the governor into the live path is a **sensitive
live-network change** — a bad decision could de-peer a producing node. So it lands in
**three de-risked stages**, each a mechanical gate the next builds on.

`--peer-governor <off|shadow>` (env `BEAN_PEER_GOVERNOR`) selects the mode; `flag` and
`enforce` are parsed but **throw `IllegalArgumentException`** (`reserved — not yet
implemented`) so an operator cannot select an unimplemented stage and silently get
shadow/off semantics. The flag mirrors `--forge-veto`'s `ForgeVetoMode` idiom exactly.

## Stage 1 — SHADOW (this change) ✅

**Bar:** the governor's would-be peer decisions are **computed and logged** in the live
follow loop, behind the flag defaulting OFF, with **zero change to live peer selection in
any mode**.

- `NodeConfig.PeerGovernorMode { OFF, SHADOW, FLAG, ENFORCE }` + `parse` (off→OFF,
  shadow→SHADOW, flag/enforce→throw reserved, unknown→throw, null/blank→OFF), the record
  field, env default `BEAN_PEER_GOVERNOR`, CLI `--peer-governor`.
- `ShadowGovernor` (`node-app/.../node/p2p/`) — the **pure** shadow computation: map a
  `Snapshot` of the live loop → `PeerSelectionState`, rank quality, call the real
  `PeerSelectionGovernor.decide(...)`, return the would-be `Decision`. No live state is
  reachable from it (it takes copies), so it is structurally non-invasive and directly
  unit-testable (like `MultiPeerFollower.delta`).
- `MultiPeerFollower` hook — in the ~60 s reconcile cycle, **after** the live
  `reconcile(...)` (so the live decision already happened and is unaffected) and **only**
  when `mode == SHADOW`, gather a snapshot, compute, and log the would-be action beside
  what the live path did. The whole block is doubly guarded (compute + gather) so a shadow
  exception is logged and swallowed, **never** propagated into the loop. It never touches
  `selectionMonitor` and mutates no live set.

The shadow is **logging-only**. Its value: weeks of "what the governor *would* have done
vs what the live path actually did" on real networks, so the flag stage flips onto
evidence, not hope.

### Live ↔ governor state mapping

The live loop tracks peers as `host:port` **strings** with a single connected/serving
notion; the governor models nested `PeerAddress` sets (`active ⊆ established ⊆ known`) +
local roots + in-progress jobs. The shadow maps (in `ShadowGovernor.mapState`):

| Governor set | Live source | Note |
|---|---|---|
| `known` | this cycle's `desired` (ledger-peer sample) **∪** the currently-connected peers | everything known right now |
| `established` | the currently-connected peers (`sessions` keys) | they have a live session |
| `active` | `= established` | the live model has no warm/hot split — ChainSync/BlockFetch start on connect, so **connected ≈ active**. Collapses the warm tier; the hot/warm distinction is advisory only (explicit simplification). |
| `localRoots` | the configured `--peers` roots **∩** `known` | never demoted/forgotten; empty when the roots are not ledger-sampled and not connected |
| `inProgress.promoteCold` | `desired \ connected` (the cycle's **start** delta) | so the governor doesn't re-promote what the live path is already starting |
| `inProgress.demoteWarm` | `connected \ desired` (the cycle's **stop** delta) | so it doesn't re-demote what the live path is already stopping |

A **String ↔ `PeerAddress` bridge** (per-snapshot, in `ShadowGovernor`) assigns each live
peer string a unique synthetic `PeerAddress`, so the pure governor stays untouched; the
`Decision` reverse-maps the action's addresses back to live strings for the log. Since the
output is only logged, the synthetic identity need only be unique + reversible within a cycle.

**Consequence (a faithful property, pinned by `ShadowGovernorTest`):** `cold = known \
established = (desired ∪ connected) \ connected = desired \ connected` — which is **exactly**
the `starting` delta, recorded as in-progress promotions. So the forget-cold / promote-cold
candidate sets (which exclude in-progress promotions) are always empty under this mapping:
**PromoteCold / ForgetCold / RequestPeerShare never fire**, and `DemoteWarm` never fires
either (the warm tier is empty, `active = established`). The meaningful live shadow signal is
therefore **over-active `DemoteHot`** — "the live path holds more active peers than the
governor's active target wants; here is the worst-quality one it would shed" — plus a
quiescent confirmation otherwise (the governor agrees the live churn is right). That is the
honest, useful signal at bean's scale.

### Targets

Documented constants for now (no CLI knob this stage), in `MultiPeerFollower.shadowTargets(n)`.
The upstream caught-up "deadline" defaults are 60 root / 150 known / 30 established / 20
active (the [research digest](../research/ouroboros-network/peer-selection-governor.md)),
tuned for a full diffusion node holding hundreds of peers. bean today follows
`--ledger-peers N` (≈20) with `connected ≈ active`, so the shadow scales `active = N`,
`established ≈ 1.5·N`, `known = 3·established` — keeping the over-active shed signal
meaningful without inventing a churn regime. `active` sits close to the followed count so
the shadow reports "shed the worst" only when the live path is genuinely over the active
ceiling (e.g. the brief churn overshoot when a stopped peer is still connected).

### Policy (quality ranking)

`ShadowGovernor.metrics` builds a `PeerMetrics` over the synthetic addresses, ranking
**higher = healthier** (the `PeerMetrics` contract) with strict lexicographic priority
encoded into one `double`:

1. **primary — candidate-tip freshness:** `−(bestTip − peerTip)`, 0 at the best cross-peer
   tip, −1 per block behind (clamped to a window); a peer with no tip yet is the deepest
   laggard. Source: `registry.candidateTips()` `blockNo`.
2. **secondary — RTT EWMA (lower better):** normalised into a `[0, 0.5)` sub-band — strictly
   below one freshness unit, so a fresher peer always outranks a faster one; RTT only decides
   among equally-fresh peers. Source: the shared `RttTracker` smoothed reading, surfaced
   read-only via `MultiPeerFollower.RttView` (the tracker lives in the `tcpFactory` closure;
   a new factory overload shares one instance with the follower).
3. **tertiary — last-served recency (more recent better):** a tiny sub-band below the RTT
   band, breaking effective RTT ties only. Source: `MultiPeerFollower.servedAtMillis`.

`PeerSelectionPolicy.byQuality(metrics)` then takes the highest-quality peers to add and the
lowest to remove. Unknown RTT/recency score mid-band (neutral), so a peer with the signal
ranks by it while peers without sit neutrally between.

### Log line

`[peer-governor] shadow: would <action> {peers} | live kept active=<N> (evicted <M> this
window)` — emitted only when the would-be action is non-empty; a throttled (~10 min)
`[peer-governor] shadow: quiescent (live path within governor targets) | active=<N>`
summary otherwise (no per-60 s spam).

## Stage 2 — FLAG (reserved)

**Bar:** the governor's decision feeds the followed set **behind a kill-switch**, observed in
production. Likely shape: in `flag` mode the `desired` set handed to `reconcile(...)` is the
**governor-adjusted** set (e.g. the governor's would-be demotions are removed from `desired`,
its would-be promotions added from the known pool), but a single env/CLI kill-switch reverts
to the live path instantly. Gated on: the SHADOW soak showing the governor's decisions track
(or safely improve on) the live path over ≥1 epoch on Preview/Preprod, **0** cases where it
would have de-peered a healthy producing node. Targets become CLI-tunable here.

## Stage 3 — ENFORCE / flip (reserved)

**Bar:** the governor **is** the live peer-selection authority — `PeerSelectionLoop` (slice 5,
already built) drives connect/disconnect via the connection-manager seam, replacing the
ad-hoc `reconcile` + `StickyPeers` + `PeerHealth` top-up with the governor's guards + churn
schedule. Gated on the flag-stage production evidence + an enforcement-flip runbook entry (as
the header/phase-1/phase-2 flips have). `PeerHealth` fast-evict likely stays as a
producer-latency backstop feeding the governor's `PeerMetrics`, not as a parallel authority.

## Files

- `node-app/.../node/NodeConfig.java` — `PeerGovernorMode` + `--peer-governor` + `BEAN_PEER_GOVERNOR`.
- `node-app/.../node/p2p/ShadowGovernor.java` — the pure shadow computation (state map + quality + bridge).
- `node-app/.../node/MultiPeerFollower.java` — `RttView`, `shadowTargets`, `shadowDecision`,
  the `shadowTick` reconcile hook, `setPeerGovernor`, the RTT-sharing `tcpFactory` overload.
- `node-app/.../node/FullNodeMain.java` — wires mode + `RttView` (shared `RttTracker`) + roots.
- Tests: `NodeConfigTest` (parse), `ShadowGovernorTest` (pure compute + mapping + quality),
  `MultiPeerFollowerShadowTest` (non-invasiveness + exception-isolation + the would-be action).
