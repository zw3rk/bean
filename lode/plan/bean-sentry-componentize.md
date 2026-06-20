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

## 2b — outbound discovery + `peerselection` (the cleanup)

**Investigation finding (the original "retire SentryFollower onto peerselection" goal is the wrong
move — recorded here so it isn't re-attempted blindly).** Studying how master's framework is actually
used changed the plan:

- **The sentry is ledger-free by design** ("the edge has NO ledger dep"). The framework's main value
  is `LedgerPeerDiscovery` — stake-weighted sampling of the *registered pools' relays* from the
  ledger state. A sentry has no ledger state, so it cannot use it. The framework's selection layer
  buys the sentry nothing.
- **node-app itself uses the framework for *selection only*** (`GovernorPeerProvider`: *"the governor
  selects, the existing follower connects"*). The live connection-management integration
  (`PeerSelectionLoop` driving `ConnectionManager`, continuously churning the connected set) is
  *"a documented follow-up"* node-app has **not** built.
- **`MuxConnectionManager` cannot attach the sentry's capture protocols.** Its `PeerConnection` does
  not expose the mux, and `activate`/`deactivate` are explicit no-op seams ("wiring ChainSync +
  BlockFetch … is the follow path's job … when the follower is integrated"). So driving the sentry's
  connections through the framework would require *pioneering* that deferred protocol-attach seam —
  for a node that gains no selection-layer benefit — to replace a `SentryFollower`+`PeerPool`+governor
  that already works.

**Decision.** Do **not** retire `SentryFollower`. The valuable, low-risk componentization is the
shared **`RelayServer`** (done in 2a — both node-app and the sentry now use one copy) plus dropping
the handshake duplication:

- **Drop** our duplicate `HandshakeClient.negotiate(channel, magic, initiatorOnly, peerSharing)`
  overload (added by `69c28dfe`, duplicating master's) in favour of master's 6-arg
  `negotiate(channel, magic, minVersion, maxVersion, initiatorOnly, peerSharing)`. `SentryFollower`
  is the only caller. **Done.**

**Deferred (a real future, gated on master).** If/when master builds the `ConnectionManager`
protocol-attach seam (so a connection can start/stop arbitrary mini-protocols) and exposes ledger
peers to ledger-light consumers, the sentry can integrate then — pioneering it here, ahead of
node-app, is out of scope. The sentry's `PeerPool`+governor remain the right fit for a ledger-free
observer until then.

---

## Definition of done

All sentry modules compile + tests pass on master; `docs-check` green; the inbound path captures
`tx_id_seen` end-to-end in a loopback test; `RelayServer` is shared (extracted to network-protocols)
and the duplicate handshake `negotiate` overload is gone; the full peerselection rebuild is recorded
as deferred-with-reasons (2b above); this plan reflects what landed. Recovery point:
`backup/sentry-multinet-pre-rebase`.

---

## Follow-ups (noted, not done)

1. **Engineering — peerselection live-connection integration** (the deferred 2b, *gated on a master
   framework change, benefits node-app too*). Today `MuxConnectionManager`'s `PeerConnection` does not
   expose the mux and `activate`/`deactivate` are no-op seams, so connections cannot start/stop
   arbitrary mini-protocols. **Task:** extend `ConnectionManager`/`PeerConnection` with a
   protocol-installer hook (e.g. `activate` attaches a supplied set of mini-protocol handlers). Then
   **node-app** can drive *live churn* through `PeerSelectionLoop` (its own documented follow-up,
   `GovernorPeerProvider`), and **the sentry** can retire `SentryFollower`/`PeerPool`/the governor
   onto the framework (its connections attach the capture consumer + empty-chain responders +
   KeepAlive). Until that seam exists, the sentry's own follower is the right fit for a ledger-free
   observer — do not pioneer it here. (The sentry still gains no `LedgerPeerDiscovery` value, being
   ledger-free; the win would be unifying the connection lifecycle, not peer selection.)

2. **Ops — feed the mempool deterministically.** Inbound capture works, but `in=` only moves when a
   peer dials us; PeerSharing self-advertisement is slow/uncertain. Point a cardano-node you control
   at the sentry's inbound port via `localRoots` — see
   [`lode/runbooks/sentry-mempool-feed.md`](../runbooks/sentry-mempool-feed.md). The reliable
   long-term path is registering the sentry's IP as a pool relay (stake-weighted ledger peers dial
   it).
