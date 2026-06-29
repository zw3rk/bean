---
type: Plan
title: "Light bean-relay — build + deploy handoff (#58)"
---

# Light bean-relay — build + deploy handoff (#58)

**For a fresh agent picking this up.** Build `bean --relay-mode` and deploy it to the
public host `x86_64-linux-1.zw3rk.com` so the NAT'd producers fan out properly. This
doc is the action plan; the **design is authoritative in
[../research/networking/light-relay-design.md](../research/networking/light-relay-design.md)** —
read it first.

## Why (one paragraph)
The darwin-2 producers are NAT'd. Today they're reachable via a per-port `socat` forward on x
over a WireGuard link (the interim from #62). That works but does NOT amplify: bean still serves
every one of ~N peers itself over the WG link, and every peer appears to bean as the single WG IP
`10.2.0.1` (no real source IPs; per-IP cap risk #63). A **light relay** at x fixes all of it at
once: pull each block **once** from bean and **fan out** to N peers from x's datacenter uplink;
peers terminate at the relay so x logs **real IPs**; the per-IP cap (#63) becomes moot. It is the
proper successor to the socat interim, not a parallel effort.

## What to build (NOT a full node)
`bean --relay-mode`: speak the N2N protocols, serve a **bounded recent window**, validate nothing,
hold no ledger. Reuse is near-total — see the design doc §8(a). Concretely:

**Reuse as-is** (confirm signatures before coding):
- `network-protocols/.../relay/RelayServer.java` — the inbound accept loop; constructor
  `RelayServer(int port, long magic, ChainReader reader, TxConsumer txConsumer)` is exactly the seam.
  Proven over real TCP (`RelayTcpTest`).
- `network-protocols/.../ChainReader.java` — `tip()`, `findIntersect(points)`, `nextHeader(cursor)`,
  `block(point)`, `blockRange`, event-driven `awaitNextHeader` — the per-consumer-cursor surface.
- The duplex `Mux` (`network-mux`); all five responder + initiator mini-protocols; `N2nDuplex` /
  `N2nResponders` (serve-on-outbound, ADR-0017).
- Precedent for a ledger-free serve-only process: `sentry-protocol`'s `SentryInbound` builds
  `new RelayServer(port, magic, new EmptyChainReader(), consumer)` — the light relay is that shape
  with `EmptyChainReader` swapped for a **live windowed reader**.

**New code (small):**
1. A relaxed windowed `ChainReader` — a header ring ≥ k (k=432 Preview / 2160 preprod+mainnet, from
   `GenesisVrfReplay.java:73`) + a recent-body LRU + on-demand upstream refetch on a cache miss.
   Differs from `ChainDb`/`ChainDbChainReader` in two ways only: relaxed ingest (trust the single
   upstream; header+body, minimal checks) and LRU cap instead of settling to disk. Reuse
   `ChainDbChainReader`'s `awaitNextHeader` (tipVersion bump + notifyAll) so announces are ~0-latency.
2. A single-upstream follow loop, **no fork choice** — use the `NodeFollower.follow` shape
   (`NodeFollower.java:172`: ChainSync→BlockFetch→addBlock→tip-bump, pipelined PIPELINE_DEPTH=100),
   NOT `MultiPeerFollower` (drags in MultiPeerSelection/CandidateRegistry/ReorgCoordinator/
   PeerHeaderValidator). Strip the `BlockSink`/ledger and header validation. **Preserve** the
   pipelined `AwaitReply` accounting (a tip-reaching request stays counted in-flight).
3. A `RelayMain` / `--relay-mode` entrypoint wiring the single-upstream follow into the window +
   `RelayServer` over it + inbound-tx→upstream forwarding. Mirror `FullNodeMain`'s `--listen` wiring
   (FullNodeMain.java:465-483) minus ledger/forge/snapshot.

## Build plan (TDD, phased — check in between phases)
- **Phase 1 — windowed reader.** Write +/- tests first: window holds last ≥k headers, serves
  `findIntersect`/`nextHeader`/`block` from it, LRU evicts oldest bodies, cache-miss → refetch hook,
  rollback within the window, a consumer that falls off the window → re-intersect. Then implement.
  No networking yet (drive it with a fake upstream). Gate: green + matches `ChainReader` contract.
- **Phase 2 — single-upstream follow.** A `NodeFollower`-shape loop that fills the window from one
  upstream (a fake, then a real bean over a socket). Tests: pipelined fill, rollback propagation,
  reconnect. Gate: window tracks a scripted upstream's tip.
- **Phase 3 — `RelayMain` + serve.** Wire window + `RelayServer` (public listener) + tx-forward.
  Test against a real cardano-node / a second bean as the downstream peer (like `RelayTcpTest`).
  Gate: a downstream peer chain-syncs + block-fetches from the relay; an inbound tx reaches upstream.
- **Phase 4 — deploy to x + cut over.** See deployment below. Gate: real public peers served by the
  relay (real IPs in x's logs); socat retired.

## Deployment (x = NixOS; the WG link already exists)
- Topology: the relay is the **single consumer** of bean. Reuse the existing WG link
  `bean(10.2.0.4) ↔ x(10.2.0.1)` (iface `wg-darwin2`) as the relay→bean upstream pull (one
  connection). The relay listens **public** on x:3001 (preview) / x:3002 (preprod), **replacing the
  socat forwarders** (`bean-wg-fwd-3001/3002`).
- Build the relay into the same `make dist` bundle; run it on x (x is x86_64-**linux**, the bundle is
  darwin-arm64 → either cross-build a linux bundle, or run the relay as its own small artifact — decide
  in Phase 4; the protocol code is JVM-portable, the native crypto libs are NOT needed by a relay that
  validates nothing, which simplifies the linux packaging).
- Cut over per network, **preview during a forge gap**: start the relay on a spare port, verify a real
  peer syncs from it, then move it to :3001 and `systemctl stop bean-wg-fwd-3001`. Keep socat as the
  instant rollback until the relay is proven.

## Verification
- A real public peer chain-syncs + block-fetches from the relay; x's relay log shows **real source
  IPs** (not 10.2.0.1).
- bean has exactly **one** inbound (the relay) instead of ~N; bean's forged block reaches the relay
  once and the relay serves it to all downstream peers.
- Producers keep forging; orphan rate measured before/after (the fan-out should help the diffusion-
  bound losses — see design §7.3 for the honest, stake-gated caveat).

## Guardrails (live infrastructure)
- The two producers (preview pid on 5d67f5c42, preprod on ea3657c6c) are **live and forging** — do
  not disturb them. The relay is **additive**; test on spare ports, cut over per-network during gaps,
  socat is the rollback.
- `#52`-safe by construction: single **pinned** upstream (bean), no fork choice, nothing to fork-select
  — see [../postmortem/2026-06-29-preview-follows-cross-network-chain.md](../postmortem/2026-06-29-preview-follows-cross-network-chain.md).
- Access: `ssh root@aarch64-darwin-2.lan` (id_rsa) for darwin-2; passwordless `sudo` on x. WG facts +
  the socat interim are in memory `producer-relay-topology` and `scratchpad/wireguard-cutover-infra-spec.md`.

## Related
- Supersedes: #62 (socat interim), #63 (per-IP cap waiver — moot once peers hit the relay).
- Design: `lode/research/networking/light-relay-design.md`. Tracking task: **#58**.
