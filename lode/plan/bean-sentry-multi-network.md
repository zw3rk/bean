---
type: Plan
title: "bean-sentry — multi-network awareness (one process, many networks)"
---

# bean-sentry — multi-network awareness (one process, many networks)

**Goal.** Run **one** sentry process per host that captures **multiple** Cardano networks
(preview, preprod, mainnet, leios, …) concurrently — one JVM, one JRE, one coordinator connection,
one spool/upload stream, one log/heartbeat — instead of N separate processes (or N machines). It
cuts per-host cost and ops, and it is the natural model because the coordinator and the dedup path
already key everything by network.

> Status: **plan** (2026-06-20). Supersedes the "supervisor launches N JVMs" idea — that duplicates
> the heap+JVM per network with no upside, whereas one process shares everything but the per-network
> follow set. Companion to [bean-sentry-coordinator.md](bean-sentry-coordinator.md).

## Why it is mostly already there

A Cardano connection speaks exactly **one** network (the magic is fixed at handshake), so you cannot
multiplex networks over one link — each network needs its own connections to its own peers. But the
machinery *below* the agent is already network-parameterized:

- `SentryFollower(Network …)` — the handshake uses `network.magic()`; one follower = one network.
- `CoordinatorClient` / `BodyCaptureCoordinator` / `KnownSet` — keyed by network **per call**
  (`submit(network, …)`, R2 key `raw/<network>/…`, `mightContain(network, id)`).

So one agent can run *N* independent follow-sets that **share** the sink, coordinator client, body
coordinator, known-set, and uploader — all network-keyed already. The only thing that is **not**
network-aware is how an event gets its `network` field.

## The one real change: event network is per-CONNECTION, not per-SENSOR

`SpoolingEventSink.envelope` (sentry-protocol `SpoolingEventSink.java:170–171`) stamps the event's
`network` / `networkMagic` from a single `SensorIdentity` — one network for the whole sensor. And
`PeerContext` (`PeerContext.java:30–40`) *receives* the magic in `forPeer(host, port, magic, …)`
only to compute the peer-id HMAC, then **drops it**. So one sink shared across networks would
mis-tag every event with one network.

The fix is also the **correct model**: the network is a property of the *connection*, so it belongs
on `PeerContext`. Carry `network` + `networkMagic` there; `envelope` stamps from the peer, falling
back to the identity for `PeerContext.NONE` (sensor-local events). Then a single shared spool works —
each `SentryEvent` self-describes its network (`SentryEvent.java:57–58`) and the ingest routes on it.
This is **backward compatible**: for a single-network sensor `peer.network()` equals that network, so
the stamping is unchanged.

## Architecture

```
SentryAgent  (one JVM / one process / one JRE)
 ├─ shared:  SpoolingEventSink · CoordinatorClient · BodyCaptureCoordinator · KnownSet
 │           uploader · heartbeat · bloom-refresh (loops every configured network)
 └─ one FollowGroup per network unit { Network, peers, targetPeers }:
        PeerPool (seeded with that network's peers)
        SentryFollower(network)               ← handshake magic = network.magic()
        CaptureState (own seen-caches — a txid on preview ≠ preprod)
        governor thread + AtomicInteger activeFollowers   (R3 slot accounting, per network)
```

Events from all groups flow into the one shared sink, each tagged (via its `PeerContext`) with its
own network; bodies flow into the one shared `BodyCaptureCoordinator` (already `submit(network,…)`);
the bloom-refresh loop pulls each network's bloom into the shared `KnownSet` (already per-network).

## Concrete changes (with exact touch points)

1. **`PeerContext`** → `record PeerContext(String connectionId, String peerIdHmac, String
   peerHmacKeyId, String network, long networkMagic)`; `forPeer(String network, String host, int
   port, long magic, byte[] secret, String keyId)`; `NONE = (…, "", 0L)`. Callers to update:
   `SentryFollower.java:146` + `:183`, and tests `SpoolingEventSinkTest:55`,
   `HttpEventUploaderTest:62`, `LocalDirUploaderTest:60`.
2. **`SpoolingEventSink.envelope`** → `net = peer.network().isEmpty() ? identity.network() :
   peer.network()` (and the same for magic) at lines 170–171.
3. **`SentryFollower`** → pass `network.tag()` as the first `forPeer` arg (it already holds `network`).
4. **`SentryConfig`** → add `record NetworkUnit(Network network, List<PeerAddress> peers, int
   targetPeers)` and a `List<NetworkUnit> networks` field; keep `network`/`peers`/`targetPeers` as the
   **primary** (= first unit) for the `SensorIdentity` and backward compat. `fromProperties` parses
   either form (below). `SentryMain`'s "no peers" guard becomes "every unit has no peers".
5. **`SentryAgent`** → build one `FollowGroup` per unit (its own `PeerPool`, `SentryFollower`,
   `CaptureState`, governor, `activeFollowers`); share sink/coordinator/body/known/uploader. The
   heartbeat reports per-network (`peers=preview:1 preprod:2 mainnet:0`); the bloom-refresh loop and
   the body coordinator are unchanged (already network-keyed).
6. **`entrypoint.sh` / fly** → `SENTRY_NETWORKS=preview,preprod,mainnet` + per-net peers; a `512mb`
   VM variant (the heap is `~95 MB × #networks`).

## Config format

Multi-network (new):
```properties
networks = preview,preprod,mainnet
preview.peers        = preview-node.play.dev.cardano.org:3001
preview.target.peers = 4
preprod.peers        = preprod-node.play.dev.cardano.org:3001
mainnet.peers        = backbone.cardano.iog.io:3001
mainnet.magic        = 764824073          # optional for known tags; required for custom nets
```
Backward-compatible single-network (unchanged):
```properties
network = preview
peers   = preview-node.play.dev.cardano.org:3001
target.peers = 10
```
Parsing rule: if `networks` is set, each entry is a unit with `<net>.peers` (required),
`<net>.magic` (optional — resolved from the tag via `Network.resolve` when known), and
`<net>.target.peers` (default = the global `target.peers`). Otherwise a single unit from
`network`/`peers`/`target.peers`. The first unit is the **primary** (drives `SensorIdentity` +
local-event tagging).

## The 135 s read-timeout fix (folded in — related to the fleet)

`Mux.DEFAULT_READ_TIMEOUT_MILLIS = 135_000` is sized for a **node**'s ChainSync (its randomized
135–269 s `MustReply` timeout). A **sentry** KeepAlives every 20 s, so a dead-but-connected peer
(`0 SDUs, 0 bytes` — TCP accepts but never even answers the handshake) wastes a follow slot for
135 s, and with R3 that is 135 s × 5 ≈ **11 minutes** before the peer is abandoned. With a
multi-region fleet meeting many NAT'd/stale discovered peers, that starves slots.

Fix: dial sentry connections through the existing `Mux.connectTcp(host, port, connect, readTimeout)`
overload with a shorter steady-state read timeout (`sentry.read.timeout.millis`, default **60 000**).
Safe — a healthy link sees KeepAlive traffic every 20 s, so 60 s of silence still means dead — and it
roughly halves the time to shed a dead peer. `SentryConnector.tcp(int connect, int read)` threads it;
`SentryConfig` adds the key; `SentryAgent` passes it.

## Staged implementation (each commit builds + tests green)

1. **PeerContext + envelope** — per-connection network on `PeerContext`, `envelope` stamps from it
   (fallback to identity for `NONE`); update the 5 callers. Test: an event published with a peer
   carrying network X has `SentryEvent.network == X`; regression: two networks in one spool land
   **distinct** `network` fields (the bug this prevents).
2. **SentryFollower** — thread `network.tag()` into both `forPeer` sites.
3. **135 s fix** — `SentryConnector.tcp(connect, read)` + `sentry.read.timeout.millis` + wire through
   `SentryAgent`. (Independent; lands here so the fleet stops churning on dead peers during testing.)
4. **SentryConfig** — `NetworkUnit` + `networks` + multi/single parsing; `SentryMain` guard. Tests:
   multi-network parse (2 units, peers/magic/target) + single-network backward-compat (1 unit).
5. **SentryAgent** — per-network `FollowGroup`s, shared resources, per-network heartbeat.
6. **entrypoint.sh + fly** — `SENTRY_NETWORKS`, 512 MB variant; update `cloud/sentry-fly` docs +
   `config/sentry.properties.example`.

## Backward compatibility & risk

Every change is additive. A single-network config produces exactly one `FollowGroup` and one unit
whose `peer.network()` equals the sensor's network, so event tagging, the spool, the coordinator
path, and the wire are byte-for-byte unchanged — the existing fly sentry keeps working without a
config change. The one behaviour change is the shorter sentry read timeout (60 s vs 135 s), which
only affects how fast dead peers are shed.

## Tests (rules 4/8/9)

- `PeerContext`/`SpoolingEventSink`: per-connection network stamping; **regression** `two networks in
  one spool keep distinct network fields`.
- `SentryConfig`: multi-network parse + single-network backward-compat (and per-net target/magic
  defaults).
- `SentryAgent`: a multi-network wiring test (one group per unit; the shared coordinator/sink reused).
- The existing follower/uploader/sink tests stay green (the `forPeer` signature change is mechanical).
