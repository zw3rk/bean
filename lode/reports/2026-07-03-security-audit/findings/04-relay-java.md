---
type: Report
title: "RELAY findings"
---

# RELAY findings

Deep audit of the crypto-free fan-out relay + swarm (`node-app/.../node/relay/`). Read every `*.java`
in that package: the shared window (`WindowedChainReader`), the follow/serve/upstream paths
(`RelayFollower`, `RelayUpstreamClient`, `RelayUpstreamListener`, `N2nDuplex`, `N2nResponders`,
`RelayBootstrapDialer`), the swarm (`RelaySwarm`, `SwarmPeers`, `SwarmBodyFetcher`,
`PublicPeerFilter`), bidirectional tx (`RelayTxForwarder`, `MempoolTxConsumer`, `MempoolTxProvider`),
lifecycle/CLI (`RelayService`, `MultiNetworkRelay`, `RelayMain`), auth (`RelayAuth`, `RelayAuthCert`,
`RelayAuthKeygen`), body stores (`BodyStore`, `InMemoryBodyStore`, `DiskBodyStore`), the chain-reader
decorators (`LoggingChainReader`, `ChainDbChainReader`, `ParkTrackingChainReader`), and the
observability/ops surfaces (`RelayPeerRegistry`, `RelayHeartbeat`, `RelayDiffusionRecorder`,
`RelayHealthCheck`, `RelayProbeMain`, `RelayFleetHealthMain`). I also read the driving follow engine
(`follow/N2nFollowEngine.java`) and `FullNodeMain.startRelayClients` to establish the actual
producer↔relay↔swarm trust/data flow.

---

### [HIGH] Unauthenticated swarm sibling can push a bogus tip into the fleet-wide served window (#52 boundary)
- **ID:** RELAY-3
- **Location:** WindowedChainReader.java:221-240 (`reanchorAhead`), driven by
  follow/N2nFollowEngine.java:132-138,218-236; swarm follow is unauthenticated
  (RelaySwarm.java:114-155 → FollowSession.followOnce with only `networkMagic`; SwarmPeers trusts
  everything resolving under `<app>.internal`)
- **Category:** auth/trust-boundary
- **Confidence:** medium
- **Description:** Swarm siblings are trusted purely by being reachable on the fly 6PN net — the
  intra-swarm follow does no relay-auth (only the network-magic handshake). `reanchorAhead` takes a
  sibling's *advertised* `notFound.tip()` (a `Tip` the sibling controls) and, if its `blockNo` is
  strictly greater than our tip, re-anchors the SHARED window's tip forward to it WITHOUT the
  prevHash-linkage check every other ingest path enforces (addBlock/addHeader:150,183). The shared
  window is exactly what the public `RelayServer` fans out. So a single compromised/malicious sibling
  (or anything that gets onto the 6PN address space) can advertise an arbitrarily high tip pointing at
  a chain of its choosing and drag the whole fleet's *served* tip onto it.
- **Impact:** Not a producer-consensus break: I verified the producer only SERVES to the relay and
  pushes its mempool (FullNodeMain:236 `RelayUpstreamClient.serve`; N2nDuplex/N2nResponders run the
  responder+provider halves only) — it never runs a ChainSync *initiator* against the relay, so it
  cannot adopt the poisoned window as canonical (#52 holds for the producer). But honest PUBLIC peers
  that follow the relay get served a tip/headers for a bogus chain; their validation rejects it, but
  the fleet is now advertising and serving a fork nobody can sync, stalling real forged-block
  diffusion across every machine that re-anchored — a fleet-wide diffusion DoS from one 6PN foothold.
- **Recommendation:** Treat the 6PN swarm as a trust boundary, not a trust root: either authenticate
  swarm siblings (a lightweight shared-secret / relay-auth-style handshake keyed per app) or gate
  `reanchorAhead` on the same relay-auth the producer uses. At minimum, bound how far ahead a single
  sibling may advance the tip in one reconcile and require the re-anchored header to later link
  (drop it if the gap never contiguates within k).

### [HIGH] `RelayAuthCert.counter` is never enforced — no relay-auth key revocation
- **ID:** RELAY-4
- **Location:** RelayAuth.java:139-159 (`verify`/`challengeAndVerify`); RelayAuthCert.java:48-84
  (`counter` signed but never checked); RelayUpstreamListener.java:199 uses only the cold vkey
- **Category:** auth/trust-boundary
- **Confidence:** high
- **Description:** (Corroborates the orchestrator's note, deepened.) The cert carries a cold-signed
  `counter` field (RelayAuthCert:65-72) explicitly modeled on an op-cert counter, but the relay never
  compares it to any stored/minimum value — `verify` only checks the cold signature over the cert and
  the challenge signature under `authVKey`. There is no per-relay persisted "highest counter seen".
- **Impact:** A leaked relay-auth secret can never be revoked. Because the relay holds no state, even
  minting a higher-counter cert does not invalidate the old one — an attacker holding the old
  `authSecret` + old cert still authenticates forever. Since auth gates who may FEED the relay's
  window in topology (i), a leaked key lets an impostor DoS the producer's diffusion (drive the
  window / stall the accept slot). The counter field creates a false sense of revocability.
- **Recommendation:** Persist the highest accepted counter per pool cold vkey (a tiny file on the
  otherwise-ephemeral relay is acceptable, or a config floor `--min-relay-auth-counter`) and reject a
  cert whose counter is below it; document that rotation requires bumping the floor.

### [MEDIUM] `SwarmBodyFetcher` caches an unverified body against the requested hash
- **ID:** RELAY-5
- **Location:** SwarmBodyFetcher.java:57-75 (returns `blocks.get(0)` unwrapped, no hash check);
  cached by WindowedChainReader.java:391-400 keyed by the *requested* `point.hash()`
- **Category:** consensus-correctness / wire-parsing
- **Confidence:** high
- **Description:** (Corroborates + deepens the orchestrator's note.) On a cold-tail body miss the
  window calls `refetch.fetch(point)`; `SwarmBodyFetcher` BlockFetches `[point,point]` from a sibling,
  unwraps the tag-24 wrapper, and returns the bytes with NO check that
  `blake2b256(header-of-returned-block) == point.hash()`. `WindowedChainReader.block()` then stores it
  under the requested hash and serves it verbatim to every future consumer of that point (and it is a
  header-hash-keyed cache, so the wrong body sticks until eviction).
- **Impact:** A malicious/buggy sibling that answers a body request with a *different* block poisons
  the relay's body cache: the relay then serves a body whose bytes don't hash to the header it
  advertised. Honest peers detect the mismatch and reject/re-fetch, but the relay silently amplifies a
  wrong-body answer to all its consumers for that point — degraded diffusion and a correctness
  surprise on a crypto-free node that "re-serves byte-for-byte what it received."
- **Recommendation:** Verify the fetched block's header hash equals `point.hash()` before returning
  (blake2b-256 of the CBOR-in-CBOR-unwrapped header is a hash, not a rolled primitive — allowed).
  Skip a peer that returns a mismatching body and try the next.

### [MEDIUM] PeerSharing-discovered peers are dialed without the public-only filter (internal-scan / 6PN-leak vector)
- **ID:** RELAY-6
- **Location:** RelayBootstrapDialer.java:288-357 (`requestAndExpand` → `reserveNewPeers` →
  `selectNewPeers` → `dialLoop`); `PublicPeerFilter.isPublicDialable` is NOT applied here (it is only
  applied on the *advertise* side, RelayService.java:539-546)
- **Category:** auth/trust-boundary / resource-exhaustion
- **Confidence:** high
- **Description:** When outbound peering is on, the dialer REQUESTs peers over PeerSharing and dials a
  subset of whatever the peer returns. `selectNewPeers` only de-dupes and caps (post-audit #147:
  current default 20); it never runs `PublicPeerFilter`. So a hostile bootstrap/discovered peer can
  hand back addresses like `127.0.0.1:<port>`, RFC1918 `10.x`/`192.168.x`, or the fly-6PN ULA
  `fdaa::/16`, and the relay will `Mux.connectTcp` to them and speak the N2N handshake.
- **Impact:** A remote peer can steer the relay into dialing internal/loopback/6PN addresses — an
  SSRF-flavored internal probe from the relay's network position, and a way to make the relay
  connect to and try to sync from its own private swarm siblings (or other internal services) via a
  path that bypasses the swarm's discovery. Bounded by the relay dial cap (post-audit #147 default:
  20 concurrent dials), but each is attacker-chosen. The advertise side already filters these out;
  the dial side inconsistently does not.
- **Recommendation:** Filter learned peers through `PublicPeerFilter.isPublicDialable` in
  `selectNewPeers`/`reserveNewPeers` before dialing (skip non-public); the filter already exists and
  is the intended gate.

### [MEDIUM] `RelayTxForwarder` bounds tx COUNT but not tx SIZE — inbound-tx memory DoS on the 256 MB relay
- **ID:** RELAY-7
- **Location:** RelayTxForwarder.java:77-98 (`receive` stores full `tx` bytes; only `maxBuffered`
  count cap, default 1024 from RelayMain.java:162/400); no per-tx byte cap; the relay does no ledger
  max-tx-size validation
- **Category:** resource-exhaustion / wire-parsing/DoS
- **Confidence:** medium
- **Description:** Any public peer can submit txs into the relay's TxSubmission2 responder →
  `RelayTxForwarder.receive`, which keeps up to 1024 full tx byte arrays. There is no per-tx size
  bound in the forwarder and the crypto-free relay does NOT enforce the ledger's ~16 KB max-tx-size —
  it only requires the bytes decode as a `[body, …]` CBOR array (txIdOf). A single tx's size is capped
  only by the mux frame/reassembly limit, so an attacker can fill the buffer with 1024 large
  well-formed-envelope blobs.
- **Impact:** Sustained memory pressure / OOM on the 256 MB microVM that runs N co-resident networks
  (MultiNetworkRelay), each with its own 1024-entry buffer. FIFO eviction bounds count but not the
  peak resident bytes = 1024 × (max frame). Cheap for an attacker (no valid signatures needed — the
  relay validates nothing).
- **Recommendation:** Add a per-tx byte cap (reject anything above the network max-tx-size, e.g. 16
  KB) in `receive`, and/or bound the buffer by total bytes rather than count. Make `--tx-buffer`
  bound bytes on the constrained box.

### [LOW] `MempoolTxProvider.announced` set grows unbounded per long-lived connection
- **ID:** RELAY-8
- **Location:** MempoolTxProvider.java:52,70-83 (`announced` `LinkedHashSet` only ever `add`ed)
- **Category:** resource-exhaustion
- **Confidence:** medium
- **Description:** The provider tracks every txid it has ever announced to a peer in `announced` and
  never prunes it (by design, to survive mempool re-indexing). Instance state is per connection, but
  the producer↔relay and bootstrap links are long-lived and reconnect rarely, so on a busy network
  the set accumulates one 32-byte-key String per distinct tx for the connection's lifetime.
- **Impact:** Slow heap growth on a long-lived diffusing connection; on the 256 MB box, over days of
  high tx volume this is a real (if slow) leak. Not attacker-amplifiable beyond normal tx flow.
- **Recommendation:** Prune `announced` of entries no longer in the mempool snapshot on each
  `entriesFrom` pass (a tx that has drained can never be re-served), or cap it (LRU) — the mempool is
  the source of truth so a re-announce of a still-present tx is harmless.

### [LOW] `RelayPeerRegistry.isInternal` classifies by `fdaa:` substring, not by CIDR
- **ID:** RELAY-9
- **Location:** RelayPeerRegistry.java:217-219 (`toLowerCase().contains("fdaa:")`); reused by
  RelayDiffusionRecorder.java:156,167 and the heartbeat gauges
- **Category:** logic-bug
- **Confidence:** high
- **Description:** Internal-vs-external classification is a case-insensitive substring test for
  `fdaa:` anywhere in the peer label. A genuinely public IPv6 peer whose address contains an `fdaa`
  hextet not at the leading position (e.g. `2001:db8::fdaa:1`) is misclassified as an internal swarm
  sibling. (The actual PeerSharing gossip is still correctly filtered by the byte-level
  `PublicPeerFilter`, so this is not an address-leak — only the counts/CSV split.)
- **Impact:** Corrupted observability: an external peer counted as internal understates the
  retire-socat "external peers" signal and the diffusion ext/int split; misleads operational
  decisions. No consensus/security impact.
- **Recommendation:** Classify from the parsed `InetAddress` bytes (the `fc00::/7` / `fdaa::/16`
  check `PublicPeerFilter.isUniqueLocalIpv6` already does), not a string substring.

### [LOW] `reanchorAhead` leaves the window non-contiguous; a peer parked in the stale tail is not rolled forward
- **ID:** RELAY-10
- **Location:** WindowedChainReader.java:221-240 (`reanchorAhead`) vs nextHeader:353-371
  (`byNumber.get(current.blockNo()+1)`), tip:325-329, rollbackPoint:404-424
- **Category:** logic-bug (diffusion-liveness)
- **Confidence:** medium
- **Description:** After a forward re-anchor the window has a gap: the retained tail top is at blockNo
  T, the re-anchored entry at blockNo > T+1, so `byNumber.get(T+1)` is absent. A downstream peer whose
  ChainSync cursor sits at the old tail top calls `nextHeader` → empty and parks, even though `tip()`
  now advertises the far-ahead re-anchored block. Its cursor is still in `byHash`, so `rollbackPoint`
  returns empty too — it is neither rolled forward nor rolled back until the stale tail evicts past
  `maxHeaders`. The class doc claims the peer "re-intersects forward on the next reconcile," but
  nothing in the served ChainSync forces that while its cursor remains resolvable.
- **Impact:** A consumer can stall at a stale tip for up to a full window's worth of eviction after a
  swarm re-anchor — delayed diffusion, not a correctness break. Advertised tip diverges from what the
  server can actually stream.
- **Recommendation:** When a cursor resolves but has no `blockNo+1` successor yet the tip is strictly
  ahead (a gap), emit a RollBackward to the current window anchor so the peer re-syncs the new suffix;
  or drop the pre-gap tail on re-anchor so `nextHeader`/`rollbackPoint` behave monotonically.

### [LOW] `DiskBodyStore` dead-byte amplification on re-put; blocking file I/O under the window monitor
- **ID:** RELAY-11
- **Location:** DiskBodyStore.java:107-129 (`put` re-put leaves old bytes as dead space in a segment;
  active-segment re-put still leaves dead bytes); get:131-148 reads under the caller's monitor
- **Category:** resource-exhaustion / concurrency
- **Confidence:** medium
- **Description:** (Corroborates the orchestrator's re-put note.) A re-put of an existing hash appends
  a fresh copy and `releaseFrom(prior.segId())` only decrements the prior segment's live count — the
  old bytes stay as dead space. A sealed all-dead segment is unlinked, but the *active* segment's dead
  bytes are never reclaimed, and a re-put whose prior copy is in the still-active segment can never
  free them. Separately, `get` does its `FileChannel.read` while the single caller holds the
  `WindowedChainReader` monitor (BodyStore contract), so a slow disk read on a cold-tail body serve
  blocks `addBlock`/tip growth and every other window operation for that duration.
- **Impact:** On-disk footprint can exceed the retained window under refetch/reorg churn (bounded
  overall by the window count but with segment-level amplification); and a slow disk stalls the
  diffusion-critical follow path since the read is not moved outside the lock the way the *network*
  refetch in `block()` is.
- **Recommendation:** Track per-segment dead bytes and roll/compact when amplification passes a
  threshold; skip the append when re-putting identical bytes for the same hash. Consider mmap /
  moving the disk read outside the monitor (the class doc already flags this as future work).

### [INFO] `RelayAuthKeygen` prints the relay-auth SECRET to stdout
- **ID:** RELAY-12
- **Location:** RelayAuthKeygen.java:113 (`println("relay-auth-secret-hex " + hex...authSecret())`)
- **Category:** crypto / auth
- **Confidence:** high
- **Description:** The offline keygen ceremony emits the fresh relay-auth Ed25519 secret in hex to
  stdout (intended to be redirected to a file). If run in a shared shell / CI / captured logs, the
  online signing secret lands in scrollback/history/log aggregation.
- **Impact:** A leaked relay-auth secret + cert authenticates as the producer to a relay
  indefinitely (see RELAY-4 — no revocation). Low because the tool is explicitly an offline,
  redirect-to-file ceremony.
- **Recommendation:** Write the secret directly to a `0600` file argument instead of stdout (keep
  only the public cert/vkey on stdout), matching how the cold key is read from a file to stay off the
  command line.

---

## Notes / things that looked OK

- **#52 for the producer holds.** Confirmed the producer→relay link (`RelayUpstreamClient.serve` +
  `N2nDuplex`/`N2nResponders`, wired at FullNodeMain:236) is serve-only + mempool-push; the producer
  runs no ChainSync initiator against the relay, so it never adopts the (potentially swarm-poisoned)
  relay window as canonical. The relay itself has no fork choice (`WindowedChainReader` mirrors one
  input, no candidate comparison). RELAY-3 is about the *public* fan-out of a poisoned window, not the
  producer adopting it.
- **Producer does not learn the fleet.** The producer dials/serves one opaque relay endpoint; swarm
  discovery (`SwarmPeers.<app>.internal`, 6PN) and per-machine addressing live entirely inside the
  relay process — no per-machine address is exposed back over the producer link. `PublicPeerFilter`
  correctly keeps `fdaa::/16` (and loopback/RFC1918) out of PeerSharing *gossip* (the leak concern is
  only the dial-side gap, RELAY-6).
- **Topology (i) upstream auth is sound in shape:** fresh 256-bit nonce per connection, domain-tagged
  challenge (`bean-relay-auth-challenge-v1`) and cert (`bean-relay-auth-cert-v1`) separated so a
  cold-key signature can't be cross-replayed as an op-cert; Ed25519 from the sanctioned `crypto`
  module; handshake+auth on a slow-loris `setSoTimeout` bound; a bounded steady-state read timeout +
  1 s keepalive prober reap a silently-dead backhaul. The only auth gap is the missing counter check
  (RELAY-4).
- **`WindowedChainReader` concurrency looks correct:** every mutator/reader is `synchronized`;
  `awaitNextHeader` reads `tipVersion()` before the `nextHeader` check and `awaitTipChange` re-checks
  the version under the lock before `wait()` (no lost wakeup); `close()` sets `closed` + `notifyAll()`
  so parked peers release; the network refetch in `block()` is correctly done OUTSIDE the monitor with
  a post-fetch re-check that the header still exists before caching. `maxHeaders>=1` validated.
- **`ChainDbChainReader` relayBackfill relaxation** is correctly confined to the authenticated
  relay-follow reader (constructed `relayBackfill=true` only at FullNodeMain:211); public/N2C readers
  stay ADR-0020-strict (refuse origin unless holding genesis), so the backfill does not leak a
  broken-prevHash origin to untrusted peers.
- **Bounds that ARE present:** `RelayBootstrapDialer` caps total dials (post-audit #147 update:
  `DEFAULT_MAX_DIALLED_PEERS` now defaults to 20, not the earlier 10) and
  reserves under a lock (no race past the cap); `RelayTxForwarder` de-dupes + FIFO-evicts by count;
  `RelayDiffusionRecorder` self-bounds tracked entries at `MAX_TRACKED=512` with oldest-eviction and
  flush timers; `RelayPeerRegistry` never underflows its counts; `MultiNetworkRelay` enforces unique
  ports and rolls back partial construction; `RelayMain`/`parseNetSpec` reject mixing legacy and
  `--net` flags and validate the cold-vkey length.
- **`InMemoryBodyStore`** uses insertion-order (not access-order) eviction so a serving `get` cannot
  drop a body whose header is still in the window; body cache defaults to the full window
  (`bodyCache = window`), so no silent body loss unless an operator sets `--body-cache-blocks` below
  the window (a documented tradeoff that falls back to refetch).
- The ops mains (`RelayProbeMain`, `RelayFleetHealthMain`, `RelayHealthCheck`) are read-only probes
  over the standard N2N handshake + one `findIntersect`; TSV parsing is defensive (drops malformed /
  non-`ROW` lines), `clean()` strips tab/newline injection into the TSV wire. No injection/SSRF beyond
  operator-supplied targets.
