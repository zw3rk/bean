---
type: Plan
title: "Light relay — remaining-work roadmap (#58)"
---

# Light relay — remaining-work roadmap (#58)

What's left after the build + cleanup, as discrete, ordered, checkable steps. Each step names its
acceptance criterion; **(owner-gated)** marks steps that touch live producers / spend / push, or
rewrite consensus-critical code, and must not be done unprompted.

## Done (context)

- `WindowedChainReader` (header ring + `BodyStore`) · `RelayFollower` (single-upstream pipelined
  follow) · `RelayTxForwarder` · `RelayService`/`RelayMain` (`--relay-mode`, `make relay`).
- Off-heap bodies: `BodyStore` seam + `InMemoryBodyStore` (default) + `DiskBodyStore`
  (`--body-store disk`).
- fly.io packaging (`cloud/relay-fly/`, `make relay-fly-*`) + deploy/cutover runbook
  ([light-relay-deploy.md](../runbooks/light-relay-deploy.md)).
- Reuse audit + dedup backlog ([relay-follow-dedup.md](relay-follow-dedup.md)).
- **Today the relay DIALS its upstream** (topology (ii)): `--upstream <host:port>`, reachable over the
  WireGuard link. NAT is solved by WG, not the protocol.

---

## W1 — Topology (i): the NAT'd node dials the relay, the relay follows  *(no tunnel)*

The clean NAT answer (design §4(i), ADR-0017): the producer dials out to the relay; the relay accepts
and runs the chain **initiators** over the accepted mux while the producer runs the **responders**
(it already does — `N2nDuplex` on its outbound conns). Value: no WireGuard mesh — especially for fly.

> **STATUS — IMPLEMENTED + tested (W1a–W1d), one owner-gated step left.** Relay side: `RelayAuthCert`
> + `RelayAuth` (challenge-response) + `RelayUpstreamListener` (accept → handshake → auth → follow) +
> `--upstream-listen`/`--pool-cold-vkey`. Producer side: `RelayUpstreamClient` (dial → auth → serve →
> reconnect) + `RelayAuthKeygen` (offline cert ceremony). `MiniProtocolId.RELAY_UPSTREAM_AUTH` (0x5241)
> + `Mux.connectTcp(..,allowedProtocols)` + `Mux.isClosed()`. 100 relay tests incl. a closed-loop
> producer↔relay round trip. **Remaining (owner-gated):** wire `RelayUpstreamClient` into
> `FullNodeMain` startup (one client per configured relay + load the relay-auth key/cert) = W1.5; then
> deploy (W6).

- [x] **W1.1 Upstream accept-and-follow path.** — `RelayUpstreamListener`. Add a relay upstream *listener*: bind a port, accept a
  connection, `Mux` it, run `HandshakeServer` (respond to the producer's handshake), then run the
  existing `RelayFollower.syncInto` with `ChainSyncClient`/`BlockFetchClient` on the **initiator**
  channels (`mux.channel(...)`, not `responderChannel`). Reuse `HandshakeServer` + `syncInto`
  unchanged. *Accept: a fake producer that DIALS the relay is followed into the window.*
- [x] **W1.2 Authenticate the dial-in cryptographically** so the relay follows the *genuine* producer.
  Threat: an impostor that dials the upstream port could hijack the relay onto a foreign chain — the
  relay would fan out garbage that peers *reject* (the relay has **no fork choice**, so this is a
  diffusion **DoS** on the producer, NOT a #52 chain-adoption). **Preferred: a key challenge-response**
  — the relay holds only the producer's **public** key; on dial-in it sends a fresh random nonce and the
  producer signs `nonce ‖ networkMagic` with its key; the relay verifies (reuses bean's existing
  **pure-JVM Ed25519** in the `crypto` module — already on node-app's classpath, **no native dep, no fly
  image change**).

  > **DECISION (chosen): option (1)** — a dedicated op-cert-style relay-auth Ed25519 key, certified
  > offline by the pool cold key; the relay embeds only the stable pool cold vkey/pool-id. Most durable
  > (no redeploy on rotation/KES evolution), simplest (plain Ed25519, no KES period/clock), safest (a
  > dedicated key never signs blocks). Relay-side is built TDD against a fake authenticated producer;
  > the producer-side responder + key/cert ceremony is the tracked follow-up (W1.5).

  Key options, best hygiene first:
    1. **Op-cert-style (recommended): a dedicated online relay-auth Ed25519 key certified offline by the
       pool COLD key.** The relay is configured with the pool's **cold vkey / pool-id (public, on-chain)**;
       the producer presents a cold-signed cert (hot pubkey + counter, like a KES op-cert) and signs the
       nonce with the hot key. Binds the relay to a specific on-chain pool; the cold key stays OFFLINE;
       the relay holds only public material (a compromised relay leaks no secret).
    2. **Bare dedicated Ed25519 key** — relay configured with the hot pubkey directly; no cert/cold key.
       Simplest first cut.
    3. **KES (reuse the exact online block-signing key)** — producer signs with the KES key, relay
       verifies via the op-cert chain. Most reuse, but KES verify (evolving key + period) is more code.

    **Durability — what the relay embeds, and redeploys:** for (1) and (3) the relay embeds **only the
    pool's cold vkey / pool-id** — public, on-chain, **stable for the pool's life**. The rotating
    material (the relay-auth cert for (1); the op-cert for (3), which is already in every block header)
    is **presented over the wire** and verified against that stable anchor — so **no relay redeploy on
    key rotation, and none on KES evolution.** KES evolution doesn't even change the KES *vkey* (only
    op-cert renewal ~90 d does, and that new op-cert just arrives over the wire). Only the **bare key
    (2)** embeds the rotating pubkey ⇒ it alone needs a redeploy/config-reload on rotation. (3)
    additionally needs the relay to track the **KES period** — derivable from the chain slot once
    following, but at cold-start it must compute it from **genesis timing** (extra embedded params +
    clock dependence) — and **strict domain separation** of the auth nonce from a block header (else a
    malicious relay could trick the producer into KES-signing a crafted header = a forged block).
    **Recommend (1):** same no-redeploy durability, simpler (plain Ed25519 — no period/clock, no
    cold-start chicken-and-egg), and safer (a dedicated key never signs blocks). Minting/rotating its
    cert reuses bean's existing op-cert tooling (cold key signs pubkey ‖ counter), offline + rare.
    Avoid signing with the cold key online (bad SPO hygiene). Weaker fallbacks if no key auth: a
    source-IP allowlist (`--upstream-allow`) or the sentry's symmetric `PeerHmac` (a shared secret the
    relay must also hold). *Accept: a dial-in that can't produce a valid signature for the configured
    pool/auth key is refused; only the authenticated producer is followed.*
- [x] **W1.3 Config + mode select.** `--upstream-listen <port>` (accept-and-follow) vs the existing
  `--upstream <host:port>` (dial); mutually exclusive in `RelayMain`/`RelayService`. *Accept:
  `parseConfig` rejects setting both; both modes start a working relay.*
- [x] **W1.4 Tests.** End-to-end: a fake producer dials the relay's upstream-listen port and a
  downstream peer then chain-syncs + block-fetches byte-exact from the relay (no relay→producer dial,
  no tunnel). Negative: an unauthenticated dial-in is dropped. *Accept: green.*
- [x] **W1.5 Producer side.** `RelayUpstreamClient` + `RelayAuthKeygen` + `FullNodeMain`
  `startRelayClients` (`--relay`/`--relay-auth-skey`/`--relay-auth-cert`) — done + closed-loop tested.

  > **Multi-pool node ↔ relay credential model.** The relay-auth key is a *dedicated* key — NOT any
  > of a multi-pool node's (BEAN1–10 / JAVA0–9) per-pool block-signing KES keys. The node presents
  > the **same single** relay-auth credential to every relay; it is authorized offline by **one**
  > pool's cold key (operator's choice), and every relay is configured with that pool's cold vkey.
  > "Pinned to pool X" only means "trust the producer X's cold key vouched for" — the relay mirrors
  > the **whole chain** (all pools' blocks; no fork choice/validation), so one pool's authorization
  > suffices for the whole node. **Open option (not needed for the homogeneous case):** to pin
  > *different* relays to *different* pools, extend `--relay` to carry a **per-relay credential**
  > (relay→{skey,cert} map) so the node presents the matching cert per relay.

## W2 — Follow-path dedup  (see [relay-follow-dedup.md](relay-follow-dedup.md))

- [ ] **W2.1 `VersionGate` utility** for the await-change idiom (4 sites: `ChainDb`,
  `WindowedChainReader`, `RelayTxForwarder`, `Mempool`). *Accept: one tested impl; the four call
  sites delegate; suites green.*
- [ ] **W2.2 `TxProvider.entriesFrom` shared default** (dedupes `RelayTxForwarder` vs
  `MempoolTxProvider`). *Accept: both delegate; green.*
- [ ] **W2.3 Extract `N2nFollowClient` (owner-gated).** Hoist connect+handshake+keepalive+
  pipelined-ChainSync+batched-fetch+reconnect into `network-protocols` with a per-block sink
  callback; migrate `NodeFollower`/`RelayFollower`/`SentryFollower`/`FromGenesisSync`. Rewrites the
  consensus-critical `NodeFollower`, so land it behind the replay/soak gate. Absorbs W2.4-keepalive.
  *Accept: the AwaitReply invariant lives once; replay soak shows the identical accept set; all
  follow paths green.*
- [ ] **W2.4 Sentry capture-loop dedup (sentry-scoped).** Retire `SentryFollower` once
  `PeerSelectionOutbound`/`CapturePeerConnection` is proven, or factor a shared `CaptureFollow`.
- [ ] **W2.5 Factor the volatile-ring into `storage`** (deque + 2 indices + eviction + `tipVersion`
  + `recentCheckpoints`), shared by `ChainDb` + `WindowedChainReader`; the body store stays
  relay-specific (different header/body split). Lower priority.

## W3 — Tx diffusion completeness  (depends on W1 for topology (i))

- [ ] **W3.1 Tx-forward over the accept path.** Run the `RelayTxForwarder`'s TxSubmission2 provider on
  the W1 accepted mux (today it runs on the dialed mux). *Accept: an inbound peer tx reaches the
  producer over a producer-dialed link.*
- [ ] **W3.2 PeerSharing responder (optional, good citizen).** `relay.servePeerSharing(...)` so peers
  discover the relay set. *Accept: a peer's ShareRequest is answered.*
- [ ] **W3.3 Relay→peer mempool diffusion (optional).** Provide the producer's mempool to downstream
  peers for full bidirectional tx diffusion (today peers get txs from the wider network). *Accept: a
  peer pulls a producer-mempool tx from the relay.*

## W4 — Observability / KPI

- [ ] **W4.1 Per-peer real-IP diffusion accounting.** Now that peers terminate at the relay (real
  IPs), record per-peer pulls/timing via the `📤` `LoggingChainReader` path + a propagation CDF
  (fraction of peers fetching a forged block within Δt). *Accept: a metrics dump keyed by real IP.*
- [ ] **W4.2 Relay tip-lag-vs-upstream gauge** (the relay must stay glued to the producer's tip).
  *Accept: a logged/exported lag metric.*
- [ ] **W4.3 Orphan-rate before/after harness.** Track the share of the producer's forged blocks that
  land on the canonical chain (Koios), moving from the measured ~58% toward the achievable ceiling —
  the relay's headline KPI (design §7.3). *Accept: a repeatable before/after comparison.*

## W5 — Body-store optimizations (optional)

- [ ] **W5.1 2-tier body cache** — a small RAM LRU in front of `DiskBodyStore` so repeated hot-tip
  fan-out reads don't re-hit the page cache. *Accept: hot reads served from RAM; bench shows fewer
  disk reads.*
- [ ] **W5.2 Literal `MemorySegment` mmap** of sealed segments (the LSM pattern, ADR-0022) — avoids
  the syscall+copy on the read path. *Accept: byte-identical to the FileChannel path; bench.*
- [ ] **W5.3 Upstream-refetch wiring** — wire `WindowedChainReader.BodyFetcher` to a thread-safe
  dedicated upstream BlockFetch, the no-disk way to bound body RAM. *Accept: a small RAM cache +
  cold-body refetch serves a downstream range byte-exact.*

## W6 — Deployment  (OWNER-GATED)

- [ ] **W6.1 Cut over at `x` (owner-gated).** Per-network, during a forge gap, per the deploy runbook:
  spare port → verify a real peer syncs → move to :3001/:3002 → `systemctl stop bean-wg-fwd-*` → socat
  is the rollback. *Accept: real public peers served by the relay; real IPs in logs; producer keeps
  forging.*
- [ ] **W6.2 fly deploy (owner-gated).** `fly apps create` + IP allocate + set UPSTREAM (W1 or WG) +
  `make relay-fly-deploy`. *Accept: a public peer syncs from the fly relay.*
- [ ] **W6.3 Multi-region scale-out (owner-gated).** `make relay-fly-scale RELAY_REGIONS=…`; per-region
  health. *Accept: relays in ≥3 regions, anycast routing peers to the nearest.*
- [ ] **W6.4 Retire socat** once the relay is proven on each network. *Accept: forwarders stopped, no
  regression in adoption.*

## W7 — Integration & housekeeping

- [ ] **W7.1 Rebase + fast-forward to master (owner-gated push/merge).** `git rebase master` →
  re-verify → `merge --ff-only` in the master worktree.
- [ ] **W7.2 Fix the pre-existing `network-mux` `MuxLoopbackTest` flake** — **RCA done (proven):** a
  **test-harness** bug, not a mux bug. `connect()` wires the two muxes over
  `PipedInputStream`/`PipedOutputStream`, but `PipedInputStream` tracks a single `writeSide` thread
  and throws `IOException("Write end dead")` when the buffer is empty and *that* thread has exited —
  while the test drives one pipe from **three concurrent sender virtual threads**. When the fastest
  sender (ChainSync, id 2) finishes and its vthread dies, the pipe's empty-buffer read sees a dead
  `writeSide` and tears muxB's ingress down before the slower senders (BlockFetch id 3 / TxSubmission2
  id 4) write → those channels are closed short-delivered → the next `receive` throws "mux channel N
  closed" (N = the mini-protocol id of whichever sender lagged, not "the Nth channel"). Intermittent
  (~15–25% on this box), deterministic ordering race. The mux itself is correct (egress serialized
  under `egressLock`; no mangling — the test's real subject never fails); the **production bearer is a
  real Socket**, which has no writer-liveness heuristic, so many threads feeding one bearer is the
  normal correct pattern. **Fix (test only):** replace the `PipedInputStream`/`PipedOutputStream` pair
  in `MuxLoopbackTest.connect()` with a `java.nio.channels.Pipe` loopback (EOF on explicit close, no
  single-`writeSide` heuristic — matches the Socket bearer). Pre-existing on master (network-mux is
  byte-identical), independent of the light relay.

## W8 — fly.io diffusion swarm  (multi-machine, multi-region)

A fly app scales to **many machines** (one per region, `make relay-fly-scale`), but the producer's
**public IPv4 is anycast — it reaches only the *nearest* single machine**. That machine is the
**ingress**: it auths the producer (W1) and gets the blocks/headers. The other machines must then
work as a **diffusion swarm** so the ingress's blocks reach every machine, each fanning out to its
own regional public peers.

> **STATUS — W8.1-W8.3 IMPLEMENTED + tested; W8.4/W8.5 remain open.** `SwarmPeers`
> (`<FLY_APP_NAME>.internal` AAAA discovery + re-poll + self-exclude, injectable resolver) ·
> `RelaySwarm` (dynamic per-peer swarm manager) · `SwarmBodyFetcher` (parallel on-demand peer body
> pull with pooled muxes) · `WindowedChainReader.addHeader` / hot-window body retention ·
> `RelayFollower.syncHeadersInto` / `N2nFollowEngine` swarm policy. Wired into `RelayService`/
> `RelayMain` via `--swarm` (additive; a pure-`--swarm` machine has no direct upstream). Tests:
> `SwarmPeersTest` (discovery), `WindowedChainReaderTest` (addHeader + on-demand pull/cache), and
> swarm regression/integration tests. The original "headers-only for every swarm block" wording below
> is superseded by the current hot-window design: recent blocks are fetched/held in full for immediate
> re-serve; the cold tail stays header-only and on-demand. Owner-gated deploy/failure-mode evidence
> remains in W6/W8.5.

- [x] **W8.1 Peer discovery via 6PN DNS.** Resolve `dig AAAA <FLY_APP_NAME>.internal +short` (fly's
  private 6PN IPv6 — `FLY_APP_NAME` is injected into every machine) to **all** the app's machine
  addresses; exclude self (own 6PN addr / `FLY_MACHINE_ID`). *Accept: a machine lists its peers.*
- [x] **W8.2 Periodic re-poll.** Re-resolve every N s to **auto-discover newly-added machines** (start
  following them) and drop departed ones (scale up/down, restarts). *Accept: a machine added after
  start is picked up within one poll.*
- [x] **W8.3 Intra-swarm diffusion — hot-window full bodies + cold-tail on-demand body pull
  (traffic-minimizing).** Intra-swarm bandwidth (machine↔machine over 6PN) is **expensive**, so do
  not flood all history. Current code uses `FollowPolicy.swarm(HOT_WINDOW_BLOCKS)`: recent blocks
  inside `RelaySwarm.HOT_WINDOW_BLOCKS` are BlockFetched in full so a non-ingress relay can re-serve
  the hot tip immediately; the cold tail is header-only and bodies are pulled on request through
  `SwarmBodyFetcher` / `SwarmConnectionPool`, cached by `WindowedChainReader`, and then served
  transitively. The producer→ingress link stays **full-block** ("the blocks we get from our node").
  No fork choice (one pool ⇒ one chain; dedup by linkage). *Accept: machine B follows A, holds/re-serves
  recent bodies, and cold bodies are fetched on demand through the body fetcher/cache.*
- [ ] **W8.4 Trust boundary.** Intra-swarm links ride the **private 6PN** (only the app's machines can
  reach `.internal`), so they need no producer-auth (W1) — only the public producer→ingress link does.
  Document + keep the swarm-follow port 6PN-only (not on the public IP). *Current source note:
  `RelaySwarm` follows peers on the relay fan-out port; `fly.toml` also exposes that port publicly for
  normal downstream peers, so the stricter "separate 6PN-only swarm-follow port" acceptance is **not**
  met yet.*
- [ ] **W8.5 (resilience)** the ingress can be ANY machine (anycast may re-route on failure); the mesh
  must keep diffusing when the ingress changes. Since every machine follows every peer, the new
  ingress's blocks still flood. *Accept: kill the ingress machine → another becomes ingress → diffusion
  continues.* Owner-gated to deploy.

---

## Sequencing

1. **W1** (topology (i) + auth) — answers NAT cleanly, unblocks tunnel-free fly; highest leverage.
2. **W2.1/W2.2** (safe quick dedups) alongside W1.
3. **W3.1** (tx-forward over the accept path) — small, once W1 lands.
4. **W4** (observability/KPI) — independent; needed to *measure* the relay's value.
5. **W6.1/W6.2** (deploy, owner-gated) — once W1/W4 give a measurable, authenticated relay.
6. **W2.3** (`N2nFollowClient`, owner-gated) — deliberate, behind the replay gate; any time.
7. **W5** (body-store opts) and **W3.2/W3.3** — opportunistic.
8. **W7.1** integration at each milestone.
