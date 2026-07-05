---
type: Plan
title: "Relay outbound peering — get real preprod pools to pull bean's chain (#89)"
date: 2026-07-02
---

# Relay outbound peering (#89) — design + build plan

> **Goal:** real preprod (and preview) pools **PULL bean's chain from the fly relay**, so bean's forged
> blocks actually diffuse into the network core — the live blocker proven by a Δ>5 flag (block 4889805
> forged 93s early, still lost; the relay is current+deep but has ~0 real external peers: 180 internal
> fly-6PN / 1 RFC1918-private in a 90s sample). This is the **retire-socat readiness gate**.

## The mechanism (and the one real risk)

A Cardano node PULLS a peer's chain only over a connection **it chose to dial** (it runs ChainSync as
initiator against that peer's responder). We proved this the hard way: the **producer** dials 15
preprod peers with InitiatorAndResponder + PeerSharing=1 + advertise, and gets **0 outbound pulls** —
peers serve the producer but never sync *from* an inbound dialer.

So "bean's relay dials core pools and serves its chain" **will not, by itself, make them pull** (same
reciprocity wall). What actually produces pulls is a peer **DIALING bean's relay** — and for that the
peer must *discover* bean's relay address. Two facts make the relay different from the producer:

1. The relay advertises a **reachable public** address (`149.248.207.219:3002`), not the producer's
   un-dialable NAT address. Once gossiped, peers **can** dial it.
2. The relay is absent from the P2P graph today because it **never dials out** — it only serves inbound
   + swarms its own fly siblings. It advertises via PeerSharing, but only to peers that already dialed
   it (chicken-and-egg: nobody dials → nobody learns the address → nobody dials).

**The fix breaks the chicken-and-egg:** the relay dials a set of well-connected bootstrap peers with
**PeerSharing enabled**, serving the PeerSharing responder that returns its **advertised** address. Its
address enters the gossip graph → peers discover it → peers **dial** it → they pull. The relay's
existing inbound `RelayServer` already serves those pullers.

**The risk to validate (do not skip):** whether PeerSharing gossip actually propagates bean's
*advertised* address (vs the connection's source address) and yields inbound dials is an emergent
ouroboros-network behavior. We must **measure** it (via #88's external-peer count + the Δ>5 watcher),
not assume it. If gossip alone is too weak, the fallback lever is registering the relay in cooperating
topology — but the owner ruled (b) out, so PeerSharing is the path; we validate empirically.

## Existing pieces (mapped)

- **Dial + handshake:** `Mux.connectTcp(host,port,…, Mux.N2N_PROTOCOLS)` + `HandshakeClient.negotiate(
  chan, magic, minV, maxV, initiatorOnly=false, peerSharing=1)`.
- **Serve the chain on an outbound mux:** `N2nResponders.start(mux, window, /*mempool*/ null)` —
  serves ChainSync + BlockFetch + KeepAlive (+ Tx) so a peer can pull bean's chain. Its docstring is
  literally this use case.
- **PeerSharing:** `RelayServer.servePeerSharing(peerSource)` serves the PeerSharing responder inbound;
  `PeerSharingServer`/`PeerSharingClient` (network-protocols) are the protocol. The outbound serve must
  **also** run the PeerSharing responder returning the advertised address (N2nResponders does NOT
  include it today — add it, or run it alongside).
- **Dial shell to mirror:** `RelaySwarm.startFollower` (dial + reconnect-backoff loop on a virtual
  thread) and `FollowDial` — reusable reconnect machinery. The producer's
  `MultiPeerFollower.tcpFactory` is the outbound-serve template.
- **Discover more:** `PeerSharingClient` / `MuxPeerSharingQuerier` — request peer-share from the
  bootstrap peers to expand the dialed set beyond the seed list.

## Design: `RelayBootstrapDialer`

New component (`node-app/.../relay/RelayBootstrapDialer.java`), wired by `RelayService` per network:

- Input: bootstrap `List<HostPort>`, magic, the shared `WindowedChainReader` (serve), the advertise
  address (the PeerSharing responder's answer), `running`.
- Per bootstrap peer, on a virtual thread, reconnect-loop:
  1. `Mux.connectTcp` → `HandshakeClient.negotiate(initiatorOnly=false, peerSharing=1)`.
  2. `N2nResponders.start(mux, window, null)` + start the **PeerSharing responder** (advertised addr).
  3. KeepAlive (client probe, like RelaySwarm) to hold the connection.
  4. (optional, phase 2) `PeerSharingClient` request → dial discovered peers too (bounded fan-out).
  5. On drop → backoff → reconnect (respect `running`).
- **Serve-only, never window-write:** these are OUTBOUND-serve connections; they must NOT pull the
  peer's chain into bean's window (the window comes from the producer). Purely serve + PeerSharing.
- Bounded: a small dialed set (seed + a cap on PeerSharing-discovered), 256 MB heap safe.

## Config

- `--net <net>:…,bootstrap=host1:port1|host2:port2|…` added to `RelayMain` arg parse + `RelayService.Config`.
- `cloud/relay-fly/fly.toml`: `PREPROD_BOOTSTRAP` / `PREVIEW_BOOTSTRAP` env → `entrypoint.sh` appends
  `bootstrap=…`.
- **Bootstrap peer list (decision):** seed from stable, well-connected public relays — the IOG
  play/world preprod+preview relays and/or a few of the real preprod relays the producer already
  follows successfully (AWS-hosted `3.x:3001` etc., but those churn — prefer DNS names). This list is
  the seed for gossip, not the final peer set.

## TDD

- Unit: `RelayBootstrapDialer` dials a fake peer, completes the handshake with `initiatorOnly=false` +
  `peerSharing=1`, serves the chain (the fake peer can ChainSync bean's window), and the PeerSharing
  responder returns the advertised address. Reconnects after a drop.
- Regression: a fake peer that DIALS the relay after learning the advertised address can pull the
  window (the inbound path already works; assert the advertise answer is the reachable addr).

## Rollout + verify (empirical — this is the crux)

1. Deploy to the fly relay (`make relay-fly-deploy`).
2. **Verify with #88's signal:** `fly logs` external (non-`fdaa`, non-`172.16`) peer count on `:3002`
   goes **> 0** and climbs; the **Δ>5 watcher** stops firing propagation losses.
3. If external peers stay ~0 after a soak, PeerSharing gossip is insufficient → escalate (revisit
   topology seeding despite (b), or a stronger bootstrap). **Measure before concluding.**

## Non-goals / cautions

- Not a window-writer (outbound-serve only; must not let a bootstrap peer roll bean's window).
- Keep the dialed set bounded (256 MB box).
- Do NOT assume gossip works — the producer's 0-pulls is the cautionary precedent; the difference is
  the relay's reachable advertised address, which must be validated live.

## Implementation status (2026-07-02)

**DONE:** `RelayBootstrapDialer` (`node-app/.../relay/RelayBootstrapDialer.java`) — the core: dials
each bootstrap peer, handshakes InitiatorAndResponder + PeerSharing=1, serves the responder bundle
(`N2nResponders.start`, serve-only, never writes the window) + the `PeerSharingServer` responder
(advertises the reachable address), holds with `KeepAliveClient` probes, reconnects with backoff.
Includes `parse("host:port|…")` and a `Peer(host,port)` record.

**REMAINING WIRING (precise):**
1. `RelayService.Config` — add `String bootstrap` as the last canonical field; update the 2 convenience
   constructors (`Config(...)` dial-mode + the delegating one) to pass `null`.
2. `RelayService` — store the advertise `peerSource` as a field (it is built inline today at ~L196 for
   `servePeerSharing`); in `start()` (after `swarm.start()` / `relay.start()`), if
   `config.bootstrap()` is non-blank, `new RelayBootstrapDialer(RelayBootstrapDialer.parse(config.bootstrap()),
   config.networkMagic(), window, peerSource, running::get).start()`. Guard: only when a peerSource
   (advertise) exists — advertising the reachable address is the whole point.
3. `RelayMain` — add `case "--bootstrap" -> bootstrap = args[++i];` in the `--net` spec parse (key
   `bootstrap=host:port|…`), and pass it to the `new RelayService.Config(...)` at L276.
4. `MultiNetworkRelay` — thread the per-network `bootstrap` from the `--net` spec into each network's
   `Config` (mirror how `advertise`/`swarm` flow).
5. Test call sites (~9 in `RelayServiceTest`, `MultiNetworkRelay*Test`, `NonArchivalBackfillSwarmIT`)
   — add a trailing `null` bootstrap arg (or use the convenience constructor that defaults it).
6. `cloud/relay-fly/entrypoint.sh` — read `PREVIEW_BOOTSTRAP` / `PREPROD_BOOTSTRAP` env and append
   `,bootstrap=$val` to the `--net` arg. `cloud/relay-fly/fly.toml` — set them to the IOG public
   relays: preprod `preprod-node.play.dev.cardano.org:3001`, preview `preview-node.play.dev.cardano.org:3001`
   (owner-approved: "the public ones … official ones + PeerSharing"; extend when an official list exists).

**TDD (write first):** `RelayBootstrapDialerTest` — a fake N2N peer accepts the dialer's handshake
(assert `initiatorOnly=false`, `peerSharing=1`), the dialer serves the window (the fake peer can
ChainSync it), the PeerSharing responder returns the advertised address, and the dialer reconnects
after the fake peer drops. Model on `RelaySwarmTest` / `NonArchivalBackfillSwarmIT` harness.

**Deploy + verify:** `make relay-fly-deploy`; then the crux — `fly logs` external (non-`fdaa`,
non-`172.16`) peer count on `:3002` climbs > 0, and the Δ>5 watcher stops firing. If external peers
stay ~0 after a soak, gossip is insufficient → escalate.

## DEPLOYED (2026-07-03) — working; empirical soak pending

Deployed to the fly `bean-relays` app (all 5 machines) on branch `relay-outbound-peering`
(ff-integrated to master `db05bd015`). Boot log confirms it works end-to-end:
`🌐 relay bootstrap: peered with preprod-node.play.dev.cardano.org:3001 (v14) — serving chain +
PeerSharing` (+ preview), `📣 relay: advertising 149.248.207.219:3001/:3002 via PeerSharing`. The IOG
connections are **held stable** (no `dial failed` over a 60s window). So the relay is now in the
gossip graph, advertising a reachable address. **Remaining = the empirical soak**: whether gossip
yields external inbound dials + pulls (watch the Δ>5 forge watcher + external inbound peer count).

### Diagnostic finding — the fly relay image has no `ss` (avoid this rabbit hole)

The first post-deploy check used `ss -tn state established`, which returned nothing — I misread that as
"the dialer isn't connecting" and spent ~1h chasing a phantom "no IPv4 egress / IPv6-only / musl" bug.
Root cause: **`ss` is not installed** on the `eclipse-temurin:25-jre` image (Ubuntu 26.04, **glibc —
not musl**; also no `ip`, no `jstack`/`jcmd`). `ss …` → command-not-found → empty (suppressed) → false
"no connection". **fly egress works over BOTH v4 and v6** — proved with the app's own probe:
`java -cp '/opt/node-app/lib/*' com.zw3rk.bean.node.relay.RelayProbeMain <host> <port> <magic>`
(IPv4 literal, hostname, and IPv6 literal all `reachable=true`; machine is private `172.19.x`, default
route via `172.19.1.153`, fly NATs egress). To check relay connectivity on fly, use the app's own logs
(virtual threads do NOT appear in a `kill -3`/SIGQUIT dump), `RelayProbeMain`, or `/proc/net/tcp{,6}` —
never `ss`. `fly ssh console -C` runs via execve (no shell), so wrap any pipe/glob/redirect in
`sh -c '…'`. Added loud dialer logging (startup + handshake-refused + dial-failure) so the path is no
longer silent.

## #156 (2026-07-06) — dial only DIALABLE gossip; widen the leios bootstrap set

Follow-up to B1 (#154): on the fly `bean-relays` **leios** relay (magic-164) every outbound dial to a
PeerSharing-learned peer FAILED — B4 telemetry showed `DIAL-OK=0 / DIAL-FAIL 71-91` on every machine.
Root cause: magic-164 PeerSharing gossip returns mostly **UNDIALABLE** addresses (inbound-peer
ephemeral SOURCE ports, CGNAT `100.64.0.0/10`, SLAAC-temp IPv6), and the dial path had **no
dialability filter** — `RelayBootstrapDialer` dialled everything, burning the whole fan-out cap +
connect threads on peers no one can reach. (This is REDUNDANCY + tail reach, not the primary diffusion
lever — the producer's direct diffusion is load-bearing — but it stops wasting the dial budget.)

Fix (landed, branch off master `bfd091527`; **not** ff'd/deployed — fly deploy is coordinated):

- **(a) config** — `cloud/relay-fly/fly.toml` `LEIOS_BOOTSTRAP` widened from the single IOG hub to a
  `|`-list of dialable canonical-builder relays: `leios-node.play.dev.cardano.org:3001` (IOG hub) `|`
  `185.161.193.61:6001` (clio.one) `|` `152.53.17.13:3010` (a live magic-164 SPO relay). Bootstrap
  peers are always dialled + bypass the discovered-peer filter. Harvest more from KleioScan pool
  `relays` as SPOs come online.
- **(b) code** — `PublicPeerFilter` (the PS-1 gate already used on the ADVERTISE side,
  `RelayPeerRegistry.knownPublicPeers`) EXTENDED to reject CGNAT `100.64.0.0/10` (RFC 6598, not caught
  by `isSiteLocalAddress`) + implausible/ephemeral source ports (`>= 32768`, the Linux
  `ip_local_port_range` floor / IANA dynamic range) via `isDialablePeer` /
  `isPlausibleListeningPort` / `EPHEMERAL_PORT_FLOOR`. Applied on the DIAL side:
  `RelayBootstrapDialer.dialableLearned` filters every discovered peer before it is reserved into the
  dial set (injectable predicate so in-process loopback tests pass a permissive filter). Regression:
  `Regression_156_relay_dial_filter` (+ CGNAT boundary cases in `PublicPeerFilterTest`).
- **Hard limit (residual, not a bug):** a builder that fronts ONLY on a CGNAT address is unreachable by
  ANYONE — declining the dial is correct; that reach gap is the builder's NAT, not ours.

### Producer-side note (the bigger potential win — scoped follow-up) — DONE as B5 (#163)

The load-bearing PRODUCER diffusion path has the **same gossip class** but is only PARTIALLY guarded:

- The producer's `--ledger-peers` set is **on-chain registered pool relays** (`LedgerPeerSource` /
  `LedgerPeerHarvest`) — stable LISTENING addresses, dialable by construction; **not** affected.
- BUT the producer ALSO blends **PeerSharing-DISCOVERED** relays into the follow set
  (`FullNodeMain` → `SharedPeerBlend.blend` ← `PeerSharingDiscovery.poolSupplier`). Those pass a
  dialability gate — but it is `PublicAddressFilter.isPublic`
  (`network-protocols/.../peerselection/`), which has the **identical gap**: it rejects
  RFC1918/loopback/link-local/ULA but **NOT** CGNAT `100.64.0.0/10` and **NOT** ephemeral source
  ports. So the producer still auditions CGNAT + ephemeral-port peers until `PeerHealthMonitor` evicts
  them — wasting audition slots on the same undialable class.
- **Recommended follow-up — LANDED as B5 (#163)** (branch `b5/producer-dial-filter-163` off master
  `057d99978`; **not** ff'd/deployed — ships in the next lockstep bundle). `PublicAddressFilter`
  extended symmetrically in `network-protocols`: `isPublic(InetAddress)` now rejects CGNAT
  `100.64.0.0/10` (`isCgnatV4`, RFC 6598), plus a new `EPHEMERAL_PORT_FLOOR` (32768) /
  `isPlausibleListeningPort(int)` / `isDialablePeer(PeerAddress)` (public address AND plausible
  listening port). `PeerSharingDiscovery.admit` now gates on `isDialablePeer`, so the undialable
  class never enters the discovered pool / follow set. The `--ledger-peers` path is untouched
  (on-chain relays are dialable by construction). Tests: CGNAT `/10` boundary + port-plausibility
  cases in `PublicAddressFilterTest`; regression `Regression_163_producer_dial_filter` drives
  `PeerSharingDiscovery` and asserts a CGNAT peer + a public-address-on-ephemeral-port peer are both
  dropped while a genuine public listener is admitted.
- **Honest impact:** this is likely **mostly efficiency**, not a large mover of the fixable
  propagation losses. The producer already reaches the dominant-stake canonical builders via
  `--ledger-peers` (on-chain relays) + the seed; those are dialable and unaffected. This fix stops
  wasting the bounded discovery/audition slots (max `ledgerPeerTarget/4` blended newcomers) on
  gossip that always DIAL-FAILs, so the auditioned-newcomer slots convert to *reachable* peers
  faster — a second-order reach gain on the discovered tail, not the ledger-peer core. Whether it
  materially moves the D1 `make forge-winrate` fixable-orphan split is an empirical question the
  post-deploy measurement will answer; the prior is a small positive, not a step change.
