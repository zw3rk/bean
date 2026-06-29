---
type: Research
title: "Peer-selection governor + ledger peers (P2P slices 2–3)"
---

# Peer-selection governor + ledger peers (P2P slices 2–3)

Authoritative digest from **IntersectMBO/ouroboros-network@1671947b** (verified vs live
`main` via `gh api`, not the stale local checkout). The generic governor core lives in
`ouroboros-network/lib/Ouroboros/Network/PeerSelection/…`; Cardano defaults/churn regimes
in `cardano-diffusion/lib/Cardano/Network/PeerSelection/…`. We mirror the **decision core**
(the testable essence) and defer the async job plumbing + live connection-manager wiring.

## Slice 2 — the governor

### Peer-state hierarchy (`PeerSelection/Types.hs`)
`PeerStatus = PeerCold | PeerCooling | PeerWarm | PeerHot`. Operationally the state is
**nested sets**, not a per-peer enum:
`activePeers ⊆ establishedPeers ⊆ knownPeers`, with
`cold = known \ established`, `warm = established \ active`, `hot = active`.
`PeerCooling` = logically cold but the connection still lingers (clean demotion in
progress); tracked via `inProgressDemoteToCold`, excluded from promotion candidates.

### Targets (`PeerSelectionTargets`) + defaults (`Diffusion/Configuration.hs`)
Seven `Int` fields: root, known, established, active, and the big-ledger trio
(knownBig, establishedBig, activeBig). **root is one-sided** (grow toward, never shrink to);
known/established/active are two-sided. Big-ledger targets are independent (total known =
known + knownBig). Sanity invariant: `0 ≤ active ≤ established ≤ known`, `root ≤ known`,
caps `active ≤ 100, established ≤ 1000, known ≤ 10000` (same for big).

| Field | Deadline (relay, caught-up) | Sync/Genesis |
|---|---|---|
| root | 60 | 0 |
| known | 150 | 150 |
| established | 30 | 10 |
| active | 20 | 5 |
| knownBig | 15 | 100 |
| establishedBig | 10 | 40 |
| activeBig | 5 | 30 |

(The old "85/40/15" numbers are obsolete.) `defaultNumberOfBigLedgerPeers = 5`.

### Promotion/demotion guards (the core loop)
Each direction is a `belowTarget`/`aboveTarget` guard; the universal count is
**`numToAct = target − current − inProgress`**, act only when `>0` and a candidate set is
non-empty. Order (priority): RootPeers.below → KnownPeers below/above → Established
below/above → Active below/above. Local roots first within each.
- **cold→warm** (`EstablishedPeers.belowTarget`): when `established + promoteInProgress <
  targetEstablished`; candidates = cold peers `availableToConnect` (past back-off) minus
  inProgress/localRoots; pick `policyPickColdPeersToPromote`. Cold-retry back-off
  `5·2^min(n,5)`+fuzz ⇒ **5,10,20,40,80,160 s**; forget after `policyMaxConnectionRetries=5`.
- **warm→hot** (`ActivePeers.belowTarget`): when `active + promoteInProgress < targetActive`;
  candidates = **ready** warm peers (past activation delay) minus inProgress/localRoots/big.
- **hot→warm** (`ActivePeers.aboveTarget`): when `active > targetActive`; never demote local
  roots; pick `policyPickHotPeersToDemote` = **worst by `upstreamyness+fetchynessBlocks`**.
- **warm→cold** (`EstablishedPeers.aboveTarget`): when `established > targetEstablished`;
  demotable = warm non-active non-local; pick warm-to-demote = random, **tepid peers ×2**.
- **forget cold** (`KnownPeers.aboveTarget`): when `known > targetKnown` **and** cold peers
  exist; never forget local roots / big-ledger / peers below the root floor; pick = random,
  **weighted ÷(failCount+1)** (more failures → likelier forgotten).
- **grow roots** (`RootPeers.belowTarget`): request public roots (DNS/ledger) with
  exponential back-off (cap ~256 s).

### Churn (`Churn.hs`) — eclipse resistance
Churn does **not** demote directly — it **lowers a target then restores it**, so the normal
guards evict the worst and re-fill from the wider known set. Per-resource decrease:
`decreaseWithMin u v = max 0 (v − max u (max 1 (v `div` 5)))` ⇒ **remove 20% (≥1)** each
step; the decrease propagates downward (active→established→known). Intervals:
`defaultDeadlineChurnInterval = 3300 s` (~55 min, caught-up), `defaultBulkChurnInterval =
900 s` (sync); fuzz `+0..600 s` (deadline) / `+0..60 s` (sync) so peers don't churn in
lockstep. Startup: `targetNumberOfRootPeers = 0` for ~3 s to give local-root/big-ledger
peers a head start.

### Peer-sharing integration
`PeerSharing = PeerSharingDisabled | PeerSharingEnabled` (monoid, negotiated `mine<>theirs`,
default Relay=Enabled / BlockProducer=Disabled). `PeerAdvertise = DoAdvertisePeer |
DoNotAdvertisePeer` (may this peer be shared?). `KnownPeers.belowTarget` discovers more
known peers by either adopting inbound-connection addresses (≤10/round) or sending the
PeerSharing mini-protocol (id 10) to established peers permitting sharing; per-request
amount `min(255, max(8, objective ÷ numReqs))`. Newly-learned peers wait
`policyPeerShareActivationDelay = 300 s` before being re-gossiped.

## Slice 3 — ledger peers (`PeerSelection/LedgerPeers*`)

### Relay model (`RelayAccessPoint.hs`)
`RelayAccessPoint = RelayAccessDomain name port | RelayAccessSRVDomain name |
RelayAccessAddress ip port`. (The ledger-registered `LedgerRelayAccessPoint` is the same
minus an SRV prefix; CIP-0155.) Consensus reduces on-chain pool registrations to
**`[(PoolStake, NonEmpty RelayAccessPoint)]`** — each pool's relative stake + its declared
relays. A draw picks a *pool* by stake, then a *relay* uniformly within that pool.

### Stake-weighted sampling (`LedgerPeers.hs`, `LedgerPeers/Utils.hs`)
`PoolStake`/`AccPoolStake` are exact `Rational` in [0,1]. Algorithm:
1. **`recomputeRelativeStake(kind)`**: drop relay-less pools; for `AllLedgerPeers` apply
   **`sqrt`** to each stake (flattens — small pools sampled more), for `BigLedgerPeers` use
   identity; renormalise so stakes sum to 1.
2. Build a **cumulative-stake-keyed sorted map**. All: `accPoolStake` (natural order). Big:
   `accumulateBigLedgerStake` — sort by stake **descending**, accumulate, keep pools up to
   and including the one crossing **`bigLedgerPeerQuota = 0.9`** (top 90% of stake).
3. **`pickPeers`** (per pick): draw `x = randomWord64 / 2^64` (× 0.9 for big-ledger),
   `Map.lookupGE(x)` ⇒ pool with prob ∝ stake; then uniform-random a relay in that pool.
4. Partition picks into literal addresses vs domains; DNS-resolve domains; pick one resolved
   address per domain; union into the result set.

### Constants
`bigLedgerPeerQuota = 0.9`; big-ledger targets 100/40/30; ledger-list lifetimes 30 s (empty)
/ 1847 s (~30 min); request count is governor-driven (`targetKnownBig − currentBig`).
`UseLedgerPeers = DontUse | Use AfterSlot(Always | After slot)` gates activation.

## bean port plan
- **Slice 2:** `PeerStatus`, `PeerSelectionTargets` (+ deadline/sync defaults + churn
  `decrease`), immutable `PeerSelectionState` (nested sets + inProgress + per-peer
  failCount/tepid), `PeerSelectionAction` (sealed), and a **pure** `PeerSelectionGovernor.decide(state,targets)`
  implementing the guards + count math. Pick policy abstracted (deterministic for tests;
  production adds metrics/weighting). Defers: async jobs, the live connection-manager seam,
  the big-ledger promotion track, bootstrap/Genesis regimes.
- **Slice 3:** a minimal exact `Rational`, `RelayAccessPoint` (sealed), and `LedgerPeers`
  (recomputeRelativeStake + accumulate(All/Big) + pickPeers with a seeded RNG). Defers: live
  CertState source (G2's lane) + DNS resolution of domain relays.
- **Slice 4 (done):** `ConnectionManager`/`PeerConnection` (the network seam) + `PeerSelectionDriver`
  (the control loop: decide → perform → update; grows known from roots + peer-share; bounded
  retry-then-forget; `setTargets` for churn/sync-switch demotion) + `MuxConnectionManager` (real:
  `Mux.connectTcp` + N2N handshake + PeerSharing). Connectable peer identity = `PeerAddress`
  (`socketAddress()`); `RelayAccessPoint`→(DNS)→`PeerAddress` is the seam.
  - **Priority-order note:** the single-action-per-tick model uses **shed-excess → fill-from-known
    → discover-LAST** (deactivate→close→forget→connect→activate→peer-share), *not* the upstream
    textual order (known-first). The upstream races its guards via STM so order is not a strict
    priority; under strict priority, discovery (peer-share) starves connection work when `known` is
    perpetually below target — caught by the driver convergence test. Shedding before filling is
    causally correct (deactivate before close, establish before activate).
  - `activate`/`deactivate` are hooks the consensus follower attaches ChainSync/BlockFetch to.
- **Slice 5 (done):** `PeerSelectionLoop` — the **async** control loop. Dispatches the slow
  connection ops to an `Executor` (virtual threads in prod) so the control thread never blocks, and
  tracks the governor's `inProgress` sets (finally exercised). Actor-style: all mutable state is
  control-thread-only; jobs capture inputs on the control thread, do I/O on a worker, and post a
  completion `Runnable` to a thread-safe queue the control thread drains (the queue is the only
  cross-thread structure). `run(idleMillis)` blocks on the queue (no busy-spin); peer-share is
  bounded by an in-flight cap + a tick cooldown.
- **Slice 6 (done) — polish:**
  - **DNS resolution** — `DnsResolver`/`SystemDnsResolver` (A/AAAA via `InetAddress`, SRV via JNDI,
    best-effort) + `PeerAddress.of(InetAddress,port)` + `LedgerPeerDiscovery` (sample relays →
    resolve → cold peers).
  - **Timed churn cadence** — `ChurnScheduler`: reduce → hold (reduce window) → restore on the
    55-min interval with anti-lockstep fuzz; clock + target-sink injected (deterministic tests, live
    wires `System::nanoTime` + `loop::setTargets`).
  - **Peer-quality metrics** — the pick policy takes a `Pick` direction (BEST to add, WORST to
    remove); `byQuality(PeerMetrics)` ranks by a single quality score; `MutablePeerMetrics` records
    connection failures + the tepid flag; the loop defaults to `byQuality` over its own metrics, so
    flaky peers are deprioritised. Block-level metrics (upstreamyness/fetchyness) remain a follower-fed input.
- **Gates 1 & 2 (done) — live ledger-peer source + node wiring** (golden-spinning-simon cleared the
  boundary; spec in [../../plan/p2p-node-wiring-handoff.md](../../plan/p2p-node-wiring-handoff.md)):
  - **Gate 1** — pool **relays** modelled (`Relay` sealed Address/Host/Srv, decoded from the
    registration cert's `relays` field, byte-exact) + `PoolParameters.relays` (`ledger-conway`).
  - **Gate 2a** — `LedgerPeerSource` (`node-app`): current-epoch pool stake × relays → `PoolRelays`.
  - **Gate 2b** — `GovernorPeerProvider` + `FullNodeMain --ledger-peers N`: the follow set =
    config roots + stake-weighted, DNS-resolved ledger peers; the governor <em>selects</em>, the
    multi-peer follower <em>connects</em>.
  - **Remaining enhancements:** (i) decode `psStakePoolParams` from the snapshot so bootstrap pools
    carry relays immediately (today they gain them as they re-register — the snapshot's reward-state
    row has none); (ii) live churn — the follower taking a dynamic peer supplier so the
    `PeerSelectionLoop` rotates the followed set (not just an initial selection).
- **Staged rollout into the LIVE follow loop** — [../../plan/peer-governor-rollout.md](../../plan/peer-governor-rollout.md):
  wiring the pure governor (the decision core above) into `MultiPeerFollower`'s live curation path
  in three de-risked stages, `--peer-governor <off|shadow>` (env `BEAN_PEER_GOVERNOR`; `flag`/`enforce`
  reserved). **SHADOW (done):** the governor's would-be decision is computed + logged each reconcile
  cycle with **zero change to live peer selection** — including the live↔governor state mapping
  (connected ≈ active; cold = the start-delta; in-progress = the churn delta) and the
  freshness ≫ RTT ≫ recency quality ranking. FLAG/FLIP reserved.
