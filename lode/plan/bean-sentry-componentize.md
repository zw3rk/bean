---
type: Plan
title: "bean-sentry — componentize onto master (inbound capture + peerselection reuse)"
---

# bean-sentry — componentize onto master

**Why.** While the sentry branch was in flight, master grew the very pieces the sentry had been
hand-rolling: a full P2P **peer-selection framework**
(`network-protocols/.../peerselection/` — `PeerSelectionGovernor`, `ConnectionManager`/
`MuxConnectionManager`, `LedgerPeerDiscovery`, `Churn`, `DnsResolver`, `RelayAccessPoint`, …),
**PeerSharing in the handshake** (it duplicated ours; the rebase kept master's), and a hardened N2N
**`RelayServer`** that already takes `(port, magic, ChainReader, TxConsumer)`. The branch is now
rebased onto master (73 ahead / 0 behind). This plan reuses those instead of reinventing.

**The decisive finding (why inbound at all).** N2N TxSubmission2 is **directional**: the connection
**initiator (dialer) pushes** its mempool (runs the tx-submission *provider/initiator*); the
**acceptor receives** (runs the *consumer/responder*). Proven in-repo — node-app's `N2nDuplex`
(outbound) is push-only, `RelayServer` (inbound) is the consumer — and live: the outbound-only
sentry captured blocks but **zero `tx_id_seen`** across preview+preprod+mainnet. So an outbound-only
observer **cannot** pull a relay's mempool. To capture the mempool the sentry must **accept inbound**
connections (peers dial it and push). fly dedicated IPs are assigned: v4 `137.66.56.242` ($2/mo),
v6 `2a09:8280:1::12f:d029:0` (free). Reachability strategy: self-advertise via PeerSharing now, add
ourselves as pool relays later (ledger peers are stake-weighted; PeerSharing is the interim trickle).

---

## 2a — inbound capture via a shared `RelayServer` (the actual goal)

The sentry's `CapturingTxConsumer` **is** a `TxConsumer`; `EmptyChainReader` **is** a `ChainReader`.
So inbound capture is `new RelayServer(port, magic, emptyReader, capturingTxConsumer)` — a dialing
peer pushes its mempool into our consumer. The only thing in the way is that `RelayServer` lives in
`node-app` (which `sentry-protocol` cannot depend on), coupled to node-app's `DiffusionObserver` via
a per-peer `LoggingChainReader`.

**Extract `RelayServer` to `network-protocols`** (the one shared leaf both `node-app` and
`sentry-protocol` already depend on), decoupling the observability:

1. Move `RelayServer` → `network-protocols/.../relay/RelayServer.java`
   (package `com.zw3rk.bean.network.protocols.relay`). Its imports are otherwise all
   network-mux + network-protocols already.
2. Replace the `DiffusionObserver` field + the internal `new LoggingChainReader(reader, peer,
   diffusion)` with an injectable **per-peer reader decorator**:
   `BiFunction<ChainReader,String,ChainReader> perPeerReader` (overload default = identity
   `(r,p) -> r`). node-app passes `(r,p) -> new LoggingChainReader(r, p, diffusion)` and keeps
   `LoggingChainReader`/`DiffusionObserver` where they are; the sentry passes the default.
3. Update node-app's `RelayServer` call sites to the new package; move/duplicate `RelayHardeningTest`
   into `network-protocols`. Re-verify `:node-app:check` + `:network-protocols:check` (master's
   recently-changed code — verify nothing regressed).

**Then the sentry inbound** (multi-network): one `RelayServer` per network, each on its own port +
that network's magic (the handshake responder takes a single magic, so per-network ports — we
advertise the right port per network via PeerSharing). Each serves an empty chain + a
`CapturingTxConsumer` bound to that network. Positive test (loopback: a `TxSubmission2Client`/provider
pushes txs → our inbound listener emits `tx_id_seen`/`tx_body_seen`); negative (malformed frame /
handshake refuse on wrong magic).

**Config + self-advertisement.**
- `SentryConfig`: per-network inbound port (e.g. `<net>.inbound.port`) + the public **advertise
  address(es)** (`advertise.v4` / `advertise.v6`). An empty inbound port ⇒ inbound disabled (pure
  outbound, backward-compatible).
- `PeerSharingServer`: today the sentry answers with an **empty** list (`amount -> List.of()`).
  Change it to return **our own** advertised `(address, this-network's-inbound-port)` so peers that
  ask us learn how to dial us. Honest caveat in the doc: relays must run PeerSharing toward us and
  use our self-reported address; the reliable advertisement is the later pool-relay registration.

**Wire-up.** Start the per-network inbound listeners in `SentryAgent` (alongside the `FollowGroup`s),
report inbound peer counts in the heartbeat (`in[preview:N preprod:M …]`). `fly.toml`: a raw-TCP
`[[services]]` per inbound port. `fly ips allocate-v6` (+ the dedicated v4) — anycast routes a dialer
to the nearest sentry; the long-lived connection pins there.

---

## 2b — rebuild outbound discovery on master's `peerselection` (the cleanup)

Retire the sentry's hand-rolled outbound machinery in favor of master's framework, keeping **only**
the capture specifics:

- **Retire** `SentryFollower` (its connection lifecycle), `PeerPool`, and the governor loop in
  `SentryAgent`. **Keep** the capture wiring — `CapturingTxConsumer`, the empty-chain serve,
  per-connection network tagging (`PeerContext`), multi-network grouping, the spool/coordinator.
- **Reuse** `PeerSelectionGovernor` + `ConnectionManager`/`MuxConnectionManager` for outbound
  connect/maintain/churn, and `RelayAccessPoint`/`DnsResolver` for seeds. The sentry plugs its
  per-connection protocol handlers (capture consumer + empty-chain responders + KeepAlive) into the
  connection lifecycle the framework drives. (Exact seam: per the study task — how node-app installs
  per-connection mini-protocol handlers via the connection manager.)
- **Drop** our duplicate `HandshakeClient.negotiate(...)` overload in favor of master's
  `negotiate(channel, magic, minVersion, maxVersion, initiatorOnly, peerSharing)` /
  `negotiateWithPeerSharing`.

This is the larger, riskier step; it lands after 2a has delivered the mempool. Incremental, each step
green (`:sentry-protocol:check`, `:sentry-agent:check`), the multi-network + inbound + capture paths
preserved.

---

## Definition of done

All sentry modules compile + tests pass on master; `docs-check` green; the inbound path captures
`tx_id_seen` end-to-end in a loopback test; the outbound path runs on `peerselection` with the
duplicate handshake overload gone; this plan reflects what landed. Recovery point:
`backup/sentry-multinet-pre-rebase`.
