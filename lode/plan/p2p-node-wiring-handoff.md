---
type: Plan
title: "P2P go-live handoff — ledger-peer source + node wiring"
---

# P2P go-live handoff — ledger-peer source + node wiring

> **STATUS 2026-06-15 — Gates 1 & 2 IMPLEMENTED** (golden-spinning-simon cleared the coordination
> boundary). Pool **relays** are now modelled + decoded from registration certs
> (`Relay` + `PoolParameters.relays`, `ledger-conway`); the **`LedgerPeerSource`** adapter +
> **`GovernorPeerProvider`** (`node-app`) turn live pool stake+relays into a governor-curated peer
> set; and **`FullNodeMain --ledger-peers N`** feeds it to the multi-peer follow (governor selects,
> follower connects). Two enhancements remain (details below): (i) the **snapshot pool-relay
> decode** so bootstrap pools have relays immediately (today they gain relays as they re-register);
> (ii) **live churn** — the follower taking a dynamic peer supplier so the `PeerSelectionLoop` can
> rotate the followed set. The original spec below is retained for context.

---

## Enhancement (i) — snapshot pool-relay decode: VERIFIED STRUCTURE (attempted 2026-06-15)

Attempted + reverted (the decode-back was non-trivial; recorded here so the next attempt starts from
the verified layout, not scratch). The bootstrap relays are NOT in the field `loadPoolParameters`
reads (the stake snapshot's reward-state row — no relays). They are in the cert state's `PState`,
which **cardano-ledger refactored** (current master, and present in the Preview Mithril snapshot —
verified by dumping the real `state`):

```
PState = encodeListLen 4 <> [ psVRFKeyHashes        : {VRFVerKeyHash => NonZero Word64}   -- idx 0: {bstr=>uint}
                            , psStakePools          : {KeyHash StakePool => StakePoolState} -- idx 1: {bstr=>ARRAY}  ← relays live here
                            , psFutureStakePoolParams: {KeyHash => StakePoolParams}          -- idx 2 (empty in the probe)
                            , <4th field>                                                    -- idx 3 (empty) ]
```
Navigation (mirrors `rawVState`, which is verified to reach CertState):
`walkToNewEpochState → enterAndSkipTo(3)=EpochState → enterAndSkipTo(1)=LedgerState → readArrayHeader
(LedgerState=[CertState,UTxOState]) → readArrayHeader (CertState=[VState,PState,DState]) → skipValue
(VState idx 0) → readArrayHeader (PState) → skipValue (psVRFKeyHashes idx 0) → readMapHeader
(psStakePools, idx 1) = {poolId => StakePoolState}`.

The remaining work: **`StakePoolState` is a wrapper** (an array) around `StakePoolParams` (which holds
`relays` — same `[* relay]` grammar `Relay.decodeList` already decodes). Find `StakePoolState`'s +
`StakePoolParams`' array layout in cardano-ledger (`libs/cardano-ledger-core/.../State/`), peel to the
relays, and feed `LedgerState.poolParametersOf(...).relays()` (or a dedicated relays map). This is a
**peer-discovery-only** read — a mis-decode yields unreachable peers (dropped), never a consensus
effect — and version-sensitive, so verify against the real snapshot (the probe pattern: assert
hundreds of pools, most with sane relays). The dump showed PState `[{=>uint},{=>array},{},{}]` exactly.

---


The P2P subsystem (slices 1–6) is **complete and on master**: PeerSharing(10), the governor, the
stake-weighted ledger-peer sampler, the connection-manager wiring, the async control loop, and the
polish (DNS resolution, timed churn, peer-quality metrics) — all in `network-protocols`'
`peerselection`/`peersharing` packages, fully tested. See
[../research/ouroboros-network/peer-selection-governor.md](../research/ouroboros-network/peer-selection-governor.md).

Two things remain to make it **live on the node**. Both are blocked on / belong to the
ledger + node-app (golden-spinning-simon's lane) — this is the ready-to-execute spec.

## Gate 1 — model pool **relays** in the ledger (ledger-conway)

The ledger-peer source needs `(stake, relays)` per pool. Stake is already available
(`LedgerState.poolDistributionForEpoch` → `PoolDistribution`); **relays are currently discarded**:
`ConwayTx.java:~504 skipItems(r, 2); // relays, pool_metadata` and
`StakeDelegationCerts.java:~225` ("relays … consumed but not modelled").

Decode the relay list and store it on `PoolParameters`. From `conway.cddl` (cardano-ledger@master):
```
pool_params      = ( …, relays : [* relay], pool_metadata / nil )
relay            = [single_host_addr // single_host_name // multi_host_name]
single_host_addr = (0, port/nil, ipv4/nil, ipv6/nil)   ; ipv4 = bytes .size 4, ipv6 = bytes .size 16
single_host_name = (1, port/nil, dns_name)             ; A/AAAA host
multi_host_name  = (2, dns_name)                        ; SRV host
port = uint .le 65535 ; dns_name = text .size (0 .. 128)
```
- Add `List<Relay> relays` to `PoolParameters` (a small sealed `Relay` = `HostAddr(ipv4?, ipv6?, port?)` / `HostName(dns, port?)` / `SrvName(dns)`), decoded where the cert is parsed (replace the `skipItems(r, 2)` with a relay-list decode then skip only `pool_metadata`).
- `SnapshotLoader` already documents the on-disk layout includes relays (`SnapshotLoader.java:~622`) — populate them there too so snapshot-loaded pools carry relays.

## Gate 2 — the `LedgerPeerSource` adapter + wiring (node-app)

`network-protocols` must **not** depend on `ledger-conway`, so the adapter lives in **node-app**
(which already depends on both). It bridges the ledger's `(stake, relays)` to the sampler's input:

```java
// node-app: LedgerPeerSource — LedgerState → List<LedgerPeers.PoolRelays>
List<PoolRelays> pools = ledgerState.poolDistributionForEpoch(epoch).pools().stream()
    .map(ps -> new PoolRelays(
        Rational.of(ps.relativeStakeNumerator(), ps.relativeStakeDenominator()),   // PoolStake
        ledgerState.poolParametersOf(ps.poolIdHex())                               // relays → RelayAccessPoint
            .map(pp -> pp.relays().stream().map(LedgerPeerSource::toRelayAccessPoint).toList())
            .orElse(List.of())))
    .filter(pr -> !pr.relays().isEmpty())
    .toList();
```
`toRelayAccessPoint`: `HostAddr` → `RelayAccessPoint.Address(PeerAddress.Ipv4/Ipv6)`; `HostName` →
`RelayAccessPoint.Domain(dns, port)`; `SrvName` → `RelayAccessPoint.SrvDomain(dns)`.

Then drive the loop (replaces the static-single-relay follow in `FullNodeMain`/`NodeFollower`/
`MultiPeerFollower` — golden-spinning-simon's files; do this **with** them, after G1–G7 settle):
1. Build a `ConnectionManager` whose `PeerConnection.activate()` starts ChainSync+BlockFetch for that
   peer (the follower's per-peer logic) and `deactivate()` stops them — the only real integration
   work. `MuxConnectionManager` already does connect + handshake + PeerSharing; subclass/compose it
   so `activate`/`deactivate` attach the follower instead of being no-ops.
2. `new PeerSelectionLoop(cm, PeerSelectionTargets.defaultDeadline(), executor, rootPeers, localRoots)`
   (byQuality default), run it on a virtual thread (`loop.run(idleMillis)`).
3. Each idle iteration: `churn.poll()` (a `ChurnScheduler.deadline(base, fuzz, loop::setTargets, System::nanoTime)`)
   and feed ledger peers: `loop`-side, periodically add `LedgerPeerDiscovery.discover(rng,
   ledgerPeerSource.pools(), targets.knownBig(), BIG, new SystemDnsResolver())` into the known set
   (a small `addKnown` hook on the loop, or seed via the root-peer mechanism).

Until Gate 1 lands, the loop already runs on **root + PeerSharing-discovered** peers (no ledger
peers) — so Gate 2's wiring can proceed independently and gain ledger peers for free once Gate 1 is in.

## Status / coordination
- Checked 2026-06-15: `PoolParameters` = `(pledge, cost, margin, rewardAccount, owners)` — **no
  relays**; relays are parsed-and-skipped. So Gate 1 is not done → the live ledger-peer source is
  blocked. Re-check `PoolParameters` for a `relays` accessor to know when Gate 1 lands.
- Gate 2 edits golden-spinning-simon's active follow files — coordinate; do it once G1–G7 are stable.
