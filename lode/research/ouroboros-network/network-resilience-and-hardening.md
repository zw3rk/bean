---
type: Research
title: "Network resilience, adversarial tests & the P2P gap"
---

# Network resilience, adversarial tests & the P2P gap

> **Purpose.** Analyse bean's network stack against the attacks the Cardano
> networking layer is designed to survive; decide which of ouroboros-network's
> (large) adversarial test suite and the alternative nodes' network tests we can
> port; and answer honestly: **does bean support the Cardano P2P network?**
>
> **Companion to** [../test-fixtures/cross-client-test-inventory.md](../test-fixtures/cross-client-test-inventory.md)
> (the general port audit), [mux-wire-format.md](mux-wire-format.md),
> [mini-protocols.md](mini-protocols.md), [node-to-client.md](node-to-client.md),
> and the survey [../reference-nodes/client-diversity-and-ai-engineering.md](../reference-nodes/client-diversity-and-ai-engineering.md).
>
> **Provenance.** Compiled 2026-06-10 from a 3-agent research pass (rule 11):
> ouroboros-network (web), the six alt-nodes' network tests (web), and a
> read of bean's own `network-mux`/`network-protocols`/`node-app` — plus a direct
> re-read of `SduHeader.java` to verify the SDU direction-bit handling. All
> sources Apache-2.0 except Stretto (MIT); all portable with attribution.

---

## 1. Executive verdict

**Does bean support the Cardano P2P network? No — bean is static-topology only.**
It connects to **one hard-coded relay per network** (`NetworkTarget.java`:
`{preview,preprod}-node.play.dev.cardano.org:3001`, `backbone.cardano.iog.io:3001`)
and reconnects on failure. There is **no** peer-selection governor, connection
manager, PeerSharing (N2N id 10), ledger peers, churn, or peer discovery. An
optional inbound `RelayServer` exists but is **unhardened** for untrusted peers.

**Is the mux/mini-protocol layer hardened? Partially.** What's solid: SDU header
validation (id ≤ `0x7FFF`, length ≤ `0xFFFF`, short-header rejection — *verified*),
the **correct** direction bit (`0x8000 = responder`), a per-channel reassembly cap
(16 MiB) with teardown, comprehensive **message-arity** validation (H-9, 46 cases),
and per-channel error isolation. What's missing are the core DoS defenses
ouroboros-network is built around (timeouts, per-protocol limits, connection
limits, protocol-state limits) — see §3.

**Three distinct concerns — don't conflate them:**

1. **Per-peer protocol hardening** — needed **now**, even with a single upstream:
   *any* peer (even an IOG relay) is untrusted from a protocol standpoint. This is
   the highest-priority gap and is independent of P2P.
2. **Inbound-relay hardening** — needed **before** bean serves untrusted inbound
   at scale via `RelayServer` (connection limits, rate limiting).
3. **The full P2P stack** — a *feature* (eclipse resistance, trustless peer
   discovery, public-relay operation), an M-class milestone, not just tests.

Bean's current deployment (consumer/SPO talking to **trusted** IOG dev relays +
serving N2C locally) makes #3 non-blocking and #2 low-risk *today* — but #1 is good
hygiene that protects bean from a misbehaving upstream right now.

---

## 2. Bean's network reality (verified)

- **Mux** (`network-mux`): `SduHeader` (8-byte, big-endian; id+length range-checked;
  `0x8000=responder` ✓). `Mux`/`MuxChannel`/`StreamBearer`: egress splits into
  `MAX_SDU_PAYLOAD = 12288`-byte SDUs; ingress reassembles into a per-channel buffer
  capped at `MAX_MESSAGE_BYTES = 16 MiB` (overrun → channel teardown); demux routes
  on `key(protocolId, !responder)`; per-channel error isolation. A bearer-level I/O
  error tears down that connection's whole mux — **correct** (one socket = one mux),
  not a defect.
- **Mini-protocols:** N2N — Handshake(0), ChainSync(2), BlockFetch(3),
  TxSubmission2(4), KeepAlive(8). N2C — Handshake(0), LocalChainSync(5),
  LocalTxSubmission(6), LocalStateQuery(7), LocalTxMonitor(9). State machines guard
  ordering; arity validated. **PeerSharing(10): not implemented** (the handshake
  negotiates the `peerSharing` flag but no protocol backs it).
- **P2P/diffusion:** outbound = single peer via `NodeFollower.follow` + reconnect;
  inbound = `RelayServer` accept loop (per-peer mux on a virtual thread) with **no
  connection limit / rate limit / per-peer cap**; N2C = `NodeToClientServer` over a
  Unix socket (unlimited local clients — fine, it's local). No CM, governor, ledger
  peers, or churn.
- **Existing network tests:** `SduHeaderTest`, `MuxLoopbackTest`,
  `Regression_mux_reassembly_bound` (H-7, the 16 MiB cap); 21 protocol tests — codec
  round-trips, server/loopback, Preview integration ITs, and regressions incl.
  `Regression_message_arity_validation` (H-9, 46 cases), indefinite-array find-intersect,
  tip-deadlock. **Negative coverage today:** malformed/short reads, wrong arity, wrong
  handshake magic, oversized reassembly. **Absent:** timeouts, truncated-SDU, invalid
  protocol-id, burst/flood, out-of-sequence (vs out-of-arity), CBOR depth bombs.

---

## 3. Attack taxonomy → upstream defense → bean status (the gap matrix)

The numbers are ouroboros-network's, verified from source (`network-mux`,
`cardano-diffusion/.../NodeToNode.hs`, `…/Protocol/Limits.hs`, `Driver/Limits.hs`,
`Server/RateLimiting.hs`, `TxSubmission/Inbound/V2/Policy.hs`).

| Attack class | ouroboros-network defense (verified) | bean status |
|---|---|---|
| Oversized / malformed frame | `u16` length structurally caps SDU at 65535; `SDUDecodeError` on bad/short header | ✅ length∈[0,65535] + short-header `MuxException` |
| **Per-peer memory exhaustion** | per-protocol `maximumIngressQueue` (+10% margin): ChainSync ~462 KB, BlockFetch ~9.9 MB, TxSub2 ~721 KB, KeepAlive ~1.4 KB, PeerSharing 5760 B → `IngressQueueOverRun` teardown | ⚠️ **one global 16 MiB** reassembly cap per channel + teardown — not per-protocol-tuned (a ChainSync msg may buffer 16 MiB vs upstream's ~462 KB) |
| **Slow-loris (drip-feed)** | SDU read timeout 10 s (handshake) / 30 s (post) | ❌ no bearer read/idle timeout |
| **Protocol-state stalling** | `ProtocolTimeLimits` (shortWait 10 s / longWait 60 s / waitForever per state) + `ProtocolSizeLimits` (small 65535 / large 2.5 MB) → `ExceededTime/SizeLimit` | ❌ no per-state time/size limits (a peer parked in `LSQ Result`/`ChainSync MustReply` hangs) |
| Empty-slot stall / synchronized peer death | randomized per-peer ChainSync `MustReply` timeout 135–269 s (trusted = waitForever) | ❌ none |
| **Connection exhaustion / accept flood** | `AcceptedConnectionsLimit` soft (linear backoff) + hard (block accept); per-IP cap (Dingo masks IPv6 to /64) | ❌ `RelayServer` accepts unlimited inbound |
| Racing / duplicate connections | Connection-Manager state machine (Overwritten / duplex dedup / simultaneous-open) | ❌ no connection manager |
| Idle-connection hoarding | InboundGovernor 5 s idle / 60 s post-reset | ❌ none |
| **Tx flooding** | pull-based + `maxUnacknowledgedTxIds=10`, `maxNumTxIdsToRequest=3`, per-peer inflight byte budget | ⚠️ pull-based (structural) ✓ but ack-window/inflight enforcement unverified |
| Tx withholding (announce, don't deliver) | peer-scoring leaky bucket (`scoreRate 0.1/s`, `scoreMax 900 s`) + `txInflightMultiplicity=2` | ❌ single peer, no scoring |
| **Eclipse** | ledger + big-ledger peers (stake-weighted, on-chain), churn rotation, governor target maintenance, bootstrap-only in fallback | ❌ static single relay (inherently eclipse-trusting) |
| Malformed CBOR / wrong arity | CDDL conformance + state machine | ✅ arity (H-9) + codec tests; ✅ CDDL conformance gate (handshake + 4 mini-protocols + Conway value); ⚠️ **not** CBOR depth-bomb / unknown-proto-id / wrong-message-in-state |
| Wire-format injection | bidirectional CDDL conformance (`cddl validate`/`generate`) | ✅ `validate` gate on bean's encoded messages (`make cddl-check`, 9/9); ⚠️ no `generate`-side fuzz yet |

---

## 4. The P2P stack — what "proper" means, and who has it

"Proper Cardano P2P" (the diffusion layer, `cardano-diffusion`) requires:

- **Connection Manager** — socket lifecycle, duplex connections, inbound/outbound
  dedup, accepted-connection rate limiting.
- **Inbound Governor** — responder-side driver + idle/reset timeouts.
- **Peer-Selection Governor** — cold/warm/hot peer sets toward targets, with
  **churn** (rotation → eclipse mitigation over time).
- **Root peers** (local + public/DNS) **+ ledger peers** (SPO relay addresses
  derived from on-chain pool registrations, stake-weighted) **+ big-ledger peers**
  (top-stake subset; Genesis trust signalling) **+ bootstrap peers** (trusted, used
  in fallback/sensitive ledger states).
- **PeerSharing** mini-protocol — **N2N id 10** (confirmed), gossip of warm-peer
  addresses, bounded to ≤255 addrs/reply.

**Confirmed N2N ids:** Handshake 0, (DeltaQ 1), ChainSync 2, BlockFetch 3,
TxSubmission2 4, KeepAlive 8, **PeerSharing 10**, (Peras Cert 16 / Vote 17).
→ **CLAUDE.md's N2N id list omits PeerSharing(10)** — add it when P2P is in scope.

**Who implements full P2P** (governor + CM + peer-sharing + ledger peers + churn):
**Dugite** (Rust, `peer/governor.rs` ~2571 lines, churn, big-ledger peers),
**Dingo** (Go, `peergov/` + `connmanager/` with per-IP /64 rate limiting),
**Amaru** (Rust, ADR-024 cold/warm/hot + "forgotten" adversarial state). **Codec-only
/ static topology** (like bean): gouroboros (lib), pallas-network, Stretto.

**Verdict for bean:** full P2P is a **future milestone**, not a current blocker —
the consumer/SPO-to-known-relay model works without it. But it is required for a
robust, decentralised mainnet relay (eclipse resistance, trustless discovery).
Amaru's **ADR-024** is the clearest written design reference to mirror when we go
there; Dugite/Dingo are the implementation references.

---

## 5. What to port, and from where

**Tier A — vendor DATA (Apache-2.0, near-free):**
- **ouroboros-network CDDL specs** (`cardano-diffusion/protocols/cddl/specs/*.cddl`)
  → bean's `network-protocols` test resources, *and* add the `cddl` + `diag2cbor.rb`
  toolchain to the nix shell to run **bidirectional CDDL conformance** against bean's
  codecs (`cddl <spec> validate -` / `generate`). ⚠️ ouroboros-network ships **no
  frozen `.cbor` golden** — conformance is generated, so vendor the CDDL, not binaries.
- **The numeric limits as named constants** (the §3 table + `shortWait=10s`,
  `longWait=60s`, `smallByteLimit=65535`, `largeByteLimit=2.5MB`, SDU timeouts 10/30 s,
  idle 5 s / reset 60 s, `AcceptedConnectionsLimit`, `TxDecisionPolicy` 10/3/2). Also
  in gouroboros's `protocol/PROTOCOL_LIMITS.md` (spec-cited, Apache-2.0) — a convenient
  cross-reference.
- **Stretto `MiniProtocolTestVectors.scala`** (MIT) — hand-built hex CBOR **positive**
  vectors (Handshake N2N v14+, ChainSync, BlockFetch, Mux frames) → drop into bean as
  positive conformance fixtures. (Inputs trustworthy; it's vibe-coded so don't treat
  its *expected* values as an oracle — cross-check vs Blueprint.)

**Tier B — re-implement as jqwik/JUnit (the adversarial matrix):** seed bean's
negative suite from **Dugite's documented A-/B- threat IDs** (Apache-2.0; each fuzz
target = one threat + one mitigation) and **gouroboros `message_fuzz_test.go`**
(all-decoders × arbitrary CBOR) + `muxer_test.go` (oversized/invalid segment):
- SDU header decode over arbitrary bytes (no crash) — *Dugite `mux_demux`*.
- **CBOR depth-bomb / stack-overflow guard** — *Dugite `mux_ingress`, `cbor_skip_value_depth`* (bean's `cbor` needs a max-depth limit if absent).
- **Unknown / reserved protocol-id → error**, not silent route — *Dugite A-005/A-011*.
- **`MAX_INTERSECT_POINTS` cap (100) on ChainSync `MsgFindIntersect`** — *Dugite B3/B19* (bean already detects indefinite find-intersect; add the count cap).
- **Wrong-message-in-state → typed error** (sequence, not just arity) — *Dugite B1*.
- **Ingress-overrun teardown** per-protocol (Tier-A constants) — property test.
- **Connection rate-limit decision** (pure fn over count/limits) + **per-IP /64
  masking** — *Dingo `ip_rate_limit`* — for `RelayServer`.
- **TxSubmission2 ack-window / inflight / scoring** enforcement — property tests over
  the `TxDecisionPolicy`.
- **PeerSharing address filtering (`is_routable`)** rejecting private/loopback/
  link-local/`169.254.169.254`/multicast — *Dugite `peer_sharing_client_addr_injection`*
  (an SSRF/eclipse defense) — **when** PeerSharing is implemented.

**Tier C — defer (architecture refs, not ports):** the **IOSim** diffusion/governor
simulation (`Test.Cardano.Network.Diffusion.Testnet`, peer-selection properties) has
**no JVM equivalent** — a faithful port is a deterministic virtual-clock+network
simulator + the whole governor/CM, i.e. a multi-month milestone, **not** a test port.
Use those property *names* as a hardening checklist; use **Amaru ADR-024** +
Dugite/Dingo as the P2P design references for the eventual `consensus`/diffusion work.

---

## 6. License compliance

All network sources are **Apache-2.0** (ouroboros-network, gouroboros, pallas, Dugite,
Dingo, Amaru) except **Stretto (MIT)** — all vendorable with attribution (preserve
upstream `NOTICE`/copyright; log in [../test-fixtures/SOURCES.md](../test-fixtures/SOURCES.md)).
Pallas-network is happy-path only (low adversarial value). **Vibe-coded caveat**
(Dugite, Stretto): port the threat *scenarios* and *input* vectors; do not treat their
*expected* values as authoritative — anchor expected outputs on the CDDL specs and a
live Conway node.

---

## 7. Prioritized hardening + test queue

Ordered by risk-reduction per effort. Items 1–3 protect bean from a malicious
**upstream** (needed regardless of P2P); 4 gates untrusted **inbound**; 8 is the P2P
feature.

1. **Bearer read/idle timeout** (slow-loris) — **DONE.** Inbound (`RelayServer`): a 10 s read
   timeout during handshake, cleared once a version is agreed. Outbound (`Mux.connectTcp`,
   `DEFAULT_READ_TIMEOUT_MILLIS = 135 s`): a steady-state backstop that tears down a silently-dead
   upstream so the follow loop reconnects — generous over the 20 s keep-alive so a healthy idle
   follow is never dropped. **Soak-confirmed** (local, Preview, 6 min at-tip follow past 135 s, zero
   false-drops; `NetworkReadTimeoutSoak`, `-Dbean.soak=true`).
2. **Per-mini-protocol ingress byte caps** — **DONE** (`a208e344`): `MuxChannel.ingressCapFor` adopts
   the exact upstream `maximumIngressQueue` table; `MuxIngressCapTest` covers values + overrun
   teardown. (Found bean's old 16 MiB blanket was *too tight* for BlockFetch's ~22 MiB.)
3. **Per-protocol-state time/size limits** — *remaining.* The ingress caps (item 2) already bound
   per-peer memory; the finer per-state `ProtocolTimeLimits`/`SizeLimits` couple to the typed state
   machines + the follow loop's timing, so they belong with the follow owner (regression-risky;
   soak-gated).
4. **`RelayServer` connection limits** — **DONE** (`55d72c51`): the global cap (256) already existed;
   added a per-exact-IP cap (32) + the handshake timeout (item 1). Per-/64 grouping is a refinement.
5. **TxSubmission2** ack-window / inflight — **already in place**: `MAX_UNACKED=10` enforced both
   directions (window-overrun teardown), `MAX_REQUEST_TXIDS`, `MAX_REPLY_BYTES`, `MAX_OUTSTANDING`,
   Word16 ack/req bounds. Per-peer *scoring* (withholding) is the only remaining refinement.
6. **Adversarial codec/state-machine matrix** (Tier-B): CBOR depth cap **already done**
   (`CborReader.MAX_NESTING_DEPTH`); intersect-points count cap **deliberately skipped** (interop
   false-reject risk; the ChainSync ingress cap already bounds that message). Wrong-message-in-state
   covered by the existing arity validation (H-9). Remaining: a consolidated adversarial test matrix.
7. **CDDL conformance gate** — **DONE (handshake + all 4 N2N mini-protocols + Conway value).**
   `cddl/specs/` vendors `handshake-node-to-node.cddl`, `chain-sync.cddl`, `block-fetch.cddl`,
   `keep-alive.cddl`, `tx-submission2.cddl` (ouroboros-network@1671947, base types inlined) and
   `conway-value.cddl` (cardano-ledger conway.cddl: `value`/`multiasset`/`positive_coin`). The
   shared `CddlSupport` helper (in `testkit`) drives the RFC-8610 `cddl` tool;
   `HandshakeCddlConformanceTest`, `MiniProtocolCddlConformanceTest` (ChainSync requestNext/
   findIntersect, BlockFetch requestRange, KeepAlive, TxSubmission2 init/requestTxIds), and
   `MaryValueCddlConformanceTest` (ada-only + multiasset arms) validate bean's own encoded bytes —
   **9/9 conform** (`make cddl-check`). Ledger-polymorphic payloads (header/tip/point/tx) stay
   `any`, so the network gate checks message *framing* (tag + arity); the value gate checks the
   full ledger encoding. The flake provides `cddl` + `rubyPackages.base64` (Ruby 3.4 LoadError
   workaround); tests fall back to `nix shell` and skip cleanly when neither is available.
8. **P2P milestone (M-class) — slices 1–5 DONE:** (1) PeerSharing(10) codec + client/server
   (CDDL-gated, real-mux round-trip; [peer-sharing.md](peer-sharing.md)); (2) the **peer-selection
   governor** decision core; (3) **stake-weighted ledger-peer sampling** (ALL sqrt-weighted + BIG
   top-90%-stake); (4) the **connection-manager wiring** (`PeerSelectionDriver` + `MuxConnectionManager`:
   connect + N2N handshake + PeerSharing); and (5) the **async control loop** (`PeerSelectionLoop` —
   jobs on virtual threads, `inProgress` tracking, actor-style single-threaded state) — all tested,
   verified vs upstream ([peer-selection-governor.md](peer-selection-governor.md)).
   plus (6) **polish** — DNS resolution (`DnsResolver`/`SystemDnsResolver` + `LedgerPeerDiscovery`),
   the **timed churn cadence** (`ChurnScheduler`), and **peer-quality metrics**
   (`byQuality`/`MutablePeerMetrics`, the loop deprioritising flaky peers) — all tested.
   Remaining to fully go live: the live **ledger-peer source** (CertState pool relays, G2's lane) and
   **wiring the loop into the node** (replace the static single relay with the governor-driven peer
   set; the follower attaches ChainSync/BlockFetch to active peers). The single static relay
   (eclipse-trusting) is the gap this milestone closes once those land.

## 8. Corrections & confirmations

- **Confirmed:** bean's SDU direction bit is correct (`0x8000 = responder`,
  `SduHeader.java`). Per-connection mux teardown on bearer error is correct, **not** a gap.
- **Correction (CLAUDE.md):** the N2N id list omits **PeerSharing = 10** — add when P2P lands.
- **OPEN:** no `.cbor` network golden exists upstream to vendor — conformance is
  CDDL-generated; bean's frozen wire bytes come from Stretto's hex vectors + live
  Conway captures. The big resilience win is **constants + targeted jqwik properties**,
  not a binary-fixture port.
