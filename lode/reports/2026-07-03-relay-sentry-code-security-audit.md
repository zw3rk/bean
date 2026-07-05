---
type: Report
title: "Relay and sentry code/security audit - 2026-07-03"
date: 2026-07-03
---

# Relay and sentry code/security audit - 2026-07-03

Scope: static code review of the cardano-bean relay, mux, sentry agent/protocol, sentry
coordinator, Fly deployment config, and Cloudflare Worker API/coordinator surfaces. The review focused
on block adoption and diffusion, relay hotness, body/evidence integrity, network liveness, DoS
surfaces, security boundaries, and maintainability. No live production traffic, secrets, Fly state, or
Cloudflare deployment state was inspected.

The key adoption point is that these relays do not choose chain candidates or validate ledger state.
Their adoption risk is therefore operational and protocol-level: staying connected, re-serving the
exact bodies named by the chain-sync headers, keeping hot peers, bounding unauthenticated surfaces, and
avoiding evidence/control-plane drift that makes operators debug the wrong thing.

Related handoff: [Relay/sentry audit handoff](../handoff/2026-07-03-relay-sentry-audit.md).

## Severity rubric

- Critical: unauthenticated production write/control surface, or a defect that can directly make the
  relay/sentry publish or serve false body data under a valid hash.
- High: likely block-diffusion, connection-liveness, evidence-integrity, or remote-DoS issue with a
  clear code path.
- Medium: security hardening, correctness, or operability issue that is less direct, configuration
  dependent, or mostly affects observability/evidence quality.
- Low: cleanup, test gap, or maintainability issue with limited immediate blast radius.

## Executive summary

Highest priority fixes:

1. Fail closed when the Cloudflare coordinator has no `AUTH_TOKEN`. The JDK coordinator already
   refuses unauthenticated non-loopback starts, but the Worker currently makes claim/bloom public and
   accepts `sig=dev` PUTs when the secret is missing.
2. Verify fetched block bodies against the requested chain-sync header before caching, re-serving, or
   publishing body refs. Relay and sentry paths currently verify only partial body-internal
   consistency, or no consistency at all.
3. Fix forward reanchor continuity in `WindowedChainReader`. A relay can advertise a higher tip while
   retaining a disconnected old tail whose peers then see "no next header" instead of a rollback or
   forced re-intersection.
4. Fix `PeerSelectionOutbound` hot/warm lifecycle. Production sentry enables this path; demotion only
   flips a boolean while responder threads remain blocked on the mux, so later activation can start
   duplicate protocol loops on the same channels.
5. Add producer upstream-listener connection caps and prevent pre-auth heavy mini-protocol use.
   `RelayUpstreamListener` has the relay-auth handshake, but the mux already admits ChainSync,
   BlockFetch, and TxSubmission2 before auth completes.
6. Make body references truthful. The sentry publishes `raw/<network>/<kind>/<hash>` refs before the
   asynchronous coordinator queue has claimed and stored the object, and the queue can drop bodies
   later.
7. Harden mux framing and CBOR item scanning. There are remaining remote-triggerable resource and
   parser robustness issues in `Mux`, `MuxChannel`, and `StreamBearer`.

The code also contains good defensive work worth preserving: `RelayServer` has global and per-IP
connection caps, IPv6 /64 grouping, PROXY protocol support, mux responder supervision, and per-peer
violation attribution. The highest-value changes should reuse those patterns instead of adding new
ad-hoc lifecycle code.

## Findings

### RLY-01: Fetched block bodies are not verified against the requested header before relay cache/store

Severity: Critical.

Evidence:

- `node-app/src/main/java/com/zw3rk/bean/node/follow/N2nFollowEngine.java:327` builds a
  BlockFetch range from buffered ChainSync headers.
- `N2nFollowEngine.java:331` through `N2nFollowEngine.java:344` only checks that the returned block
  count equals the header count.
- `N2nFollowEngine.java:352` through `N2nFollowEngine.java:360` constructs `ChainDb.Block` using the
  ChainSync header's `blockNo`, `slot`, `headerHash`, and `prevHash`, but stores `unwrap(blocks.get(i))`
  as the body without decoding the returned block and comparing its header hash/body hash.
- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockView.java:156`
  and `BlockView.java:166` already provide `headerHash()` and `computedBodyHash()` helpers.

Why it matters:

A peer can return a block body that does not match the ChainSync header. The relay then caches and
re-serves bytes under the header hash it learned from ChainSync. Downstream peers that fetch the block
by that point get bytes that do not correspond to the advertised header. That directly degrades block
diffusion/adoption: a hot relay can become hot but wrong.

Fix direction:

Introduce one pure `VerifiedBlockBody.verify(expectedHeader, rawBlockOrWrappedBlock)` helper and use
it in all fetch paths. It should:

- unwrap tag-24 if needed;
- decode `BlockView`;
- require `view.headerHash()` equals the ChainSync point/header hash;
- require `view.header().prevHash()`, slot, and block number match expected header metadata;
- require `view.computedBodyHash()` equals the header body hash;
- return an immutable value containing verified raw bytes and decoded facts.

Tests:

- Unit test `N2nFollowEngine.flushBatch` with one valid header plus a mismatched returned block.
- Unit test that a mismatched body is not added to `WindowedChainReader`.
- Regression test that a short BlockFetch response still retries, but a count-matching wrong body is
  rejected immediately.

### RLY-02: Sentry block body capture has the same identity-verification gap

Severity: High.

Evidence:

- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/SentryFollower.java:475`
  fetches a body for `Point.at(header.slot(), header.headerHash())`.
- `SentryFollower.java:486` through `SentryFollower.java:490` decodes the fetched block and compares
  `computedBodyHash()` with `view.header().bodyHash()`.
- It never compares `view.headerHash()` with `header.headerHash()`, nor the decoded header slot/block
  number with the ChainSync header.
- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/CapturePeerConnection.java:300`
  through `CapturePeerConnection.java:330` repeats the same logic in the production
  `PeerSelectionOutbound` path.

Why it matters:

The body can be internally self-consistent and still be the wrong block for the observed header. The
sentry will publish `block_body_seen` for the requested hash and, under global dedup, submit the raw
bytes to `raw/<network>/block/<requested-header-hash>`. That poisons evidence and public body fetches.

Fix direction:

Use the same `VerifiedBlockBody` helper proposed in RLY-01. Publish `VerifyStatus.OK` only when both
the internal body hash and the requested header identity match. Use a separate status for
`WRONG_POINT` or `HEADER_MISMATCH` so adversarial peers remain visible without pretending the body is
available for the requested hash.

Tests:

- Duplicate the existing block capture tests with a valid block returned for the wrong requested hash.
- Assert no coordinator submit occurs under the requested key when verification fails.

### RLY-03: On-demand swarm body fetch stores unverified bodies

Severity: High.

Evidence:

- `node-app/src/main/java/com/zw3rk/bean/node/relay/SwarmBodyFetcher.java:65` fetches a
  one-point BlockFetch range from a swarm peer.
- `SwarmBodyFetcher.java:66` through `SwarmBodyFetcher.java:68` returns the first unwrapped block
  without verifying it matches `point`.
- `node-app/src/main/java/com/zw3rk/bean/node/relay/WindowedChainReader.java:391` calls
  `refetch.fetch(point)` outside the lock.
- `WindowedChainReader.java:397` through `WindowedChainReader.java:399` caches the fetched body by
  `point.hash()` if the header still exists.

Why it matters:

The hot-window relay path fetches recent bodies eagerly, but the cold/on-demand path can still cache a
wrong body from a swarm peer. A single bad sibling can cause other relays to cache and re-serve a body
under a header hash they never verified.

Fix direction:

Move verification into the `WindowedChainReader.BodyFetcher` contract or return a structured
`VerifiedBody`. The caller that has the header should verify before `bodies.put`. Avoid making
`SwarmBodyFetcher` guess from `Point` alone when the window already has the full header bytes.

Tests:

- Use a fake `BodyFetcher` that returns bytes for a different block and assert `WindowedChainReader`
  does not cache or return them.

### RLY-04: `PeerSelectionOutbound` demotion can create duplicate protocol loops on one mux

Severity: High.

Evidence:

- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/CapturePeerConnection.java:124`
  through `CapturePeerConnection.java:166` starts ChainSync, BlockFetch, KeepAlive, optional
  PeerSharing, keepalive client, and capture-follow threads on every successful `activate()`.
- `CapturePeerConnection.java:168` through `CapturePeerConnection.java:172` implements
  `deactivate()` as `running.set(false)` only. The mux stays open and responder threads blocked in
  `receive()` are not closed.
- `CapturePeerConnection.java:216` through `CapturePeerConnection.java:226` catches and swallows
  `RuntimeException` from those side threads.
- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/PeerSelectionLoop.java:321`
  through `PeerSelectionLoop.java:330` dispatches demotion with `conn.deactivate()`.
- `PeerSelectionLoop.java:392` through `PeerSelectionLoop.java:398` later marks the peer active again
  after `conn.activate()`.

Why it matters:

Production sentry enables `SENTRY_OUTBOUND_PEERSELECTION=true` in
`cloud/sentry-fly/fly.toml:46`. When memory pressure or target changes demote a hot connection to
warm, the old protocol responders remain alive on the mux. If the loop promotes the same connection
again, new responders are started on the same `MuxChannel`s. Multiple readers on one protocol channel
can split messages unpredictably, miss block headers, drop keepalives, or corrupt the connection
lifecycle.

Fix direction:

Make activation a connection-lifetime operation, not a hot-state operation, or make demotion close the
mux and create a fresh connection on re-promotion. A clean model is:

- connection establishment starts always-on minimal responders exactly once;
- hot activation starts one supervised capture task only if absent;
- deactivation cancels/joins that capture task and leaves responders unchanged;
- any responder/capture/keepalive unexpected exit closes the mux and marks the connection dead.

Tests:

- Unit test a promote -> demote -> promote sequence and assert only one ChainSync/BlockFetch/KeepAlive
  loop exists.
- Integration test with a fake mux channel that fails if two consumers receive from one protocol.

### RLY-05: Producer upstream listener admits heavy mini-protocols before relay authentication

Severity: High.

Evidence:

- `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayUpstreamListener.java:59` through
  `RelayUpstreamListener.java:66` defines `UPSTREAM_PROTOCOLS` to include Handshake, ChainSync,
  BlockFetch, TxSubmission2, KeepAlive, and `RELAY_UPSTREAM_AUTH`.
- `RelayUpstreamListener.java:176` through `RelayUpstreamListener.java:189` creates the mux with that
  full allowlist and starts ingress.
- The relay performs handshake at `RelayUpstreamListener.java:192` and relay auth at
  `RelayUpstreamListener.java:199`.

Why it matters:

An unauthenticated dialer can send SDUs for ChainSync, BlockFetch, TxSubmission2, or KeepAlive before
the relay proves it is talking to the producer. Mux caps limit each channel, but this is still a
pre-auth heap/thread/CPU surface on the producer backhaul port. It also muddies the security model:
relay auth protects trust in chain bytes, but the transport has already allocated heavy protocol
state before auth.

Fix direction:

Gate the upstream listener in two phases:

- pre-auth allowlist: Handshake plus `RELAY_UPSTREAM_AUTH` only;
- after successful auth, enable or create a second mux/connection for ChainSync, BlockFetch,
  TxSubmission2, and KeepAlive.

If two-phase muxing is too intrusive, add strict global/per-IP caps, pre-auth byte caps, and close the
bearer immediately on any non-auth protocol before auth completes.

Tests:

- Dial the upstream port as an impostor, send BlockFetch before auth, and assert the connection is
  closed without allocating protocol buffers beyond the auth channel.

### RLY-06: Producer upstream listener has no connection cap

Severity: High.

Evidence:

- `RelayUpstreamListener.java:159` through `RelayUpstreamListener.java:164` accepts every socket and
  starts a new virtual thread.
- `RelayServer` has the stronger pattern: `network-protocols/.../RelayServer.java:398` through
  `RelayServer.java:416` enforces global and per-IP caps before serving.

Why it matters:

The upstream-listen port is not a public peer fan-out port, but it is still a reachable TCP service in
the Fly deployment (`cloud/relay-fly/fly.toml:137` through `fly.toml:157`). Without a cap, a flood of
connections can allocate sockets, muxes, virtual threads, and pre-auth channel buffers. This can make
the relay cold or unavailable when the real producer tries to dial in.

Fix direction:

Reuse the `RelayServer` cap model: global semaphore, per-IP or per-prefix map, and a small pre-auth
cap. Because the genuine producer may come through a forwarder or anycast path, allow a configured cap
waiver for known proxy paths rather than no cap at all.

Tests:

- Open more than the configured cap of pre-auth sockets and assert excess sockets close immediately.

### RLY-07: Dial-side keepalive failure does not close the mux

Severity: High.

Evidence:

- `node-app/src/main/java/com/zw3rk/bean/node/follow/FollowSession.java:72` through
  `FollowSession.java:80` starts periodic keepalive in a side thread.
- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/keepalive/KeepAliveRunner.java:55`
  through `KeepAliveRunner.java:59` catches keepalive failure and returns quietly.
- `RelayUpstreamListener.java:234` through `RelayUpstreamListener.java:247` already uses the stronger
  pattern: the keepalive thread closes the mux in `finally`.

Why it matters:

If keepalive detects a stalled peer, the dial-side follow connection can remain open until the
foreground ChainSync or mux read timeout notices. For relay hotness, that delay matters: a relay can
sit parked on a dead upstream/sibling instead of reconnecting promptly.

Fix direction:

Change `FollowSession.followOnce` to capture `liveMux` and run keepalive with `finally
{ liveMux.close(); }`, matching `RelayUpstreamListener`. Consider making this a shared
`ConnectionSupervisor` helper so sentry and relay paths cannot drift.

Tests:

- Fake a keepalive timeout while ChainSync is parked at tip and assert `followOnce` exits promptly.

### RLY-08: BlockFetch server can emit non-contiguous batches when a middle body is missing

Severity: Medium.

Evidence:

- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java:91`
  sends `StartBatch` after the first block exists.
- `BlockFetchServer.java:94` through `BlockFetchServer.java:101` advances headers toward `to`, but
  sends a block only via `reader.block(cursor).ifPresent(...)`.
- It still sends `BatchDone` at `BlockFetchServer.java:102`.

Why it matters:

If a relay has a header but cannot fetch/cache a body for a middle point, it skips that block and may
continue sending later blocks. Some clients will reject the count mismatch, but the server side has
already emitted an ambiguous batch. In a relay fleet this can trigger avoidable retries during the
critical hot path.

Fix direction:

Once `StartBatch` has been sent, treat the first missing middle body as a connection/protocol-serving
failure for that request: stop the range deterministically and do not skip ahead. Better, preflight
the body availability for short ranges or return `NoBlocks` only when the start is missing. For
header-only windows, use verified on-demand fetch and send a shorter prefix only if the client code is
explicitly tested to accept it.

Tests:

- ChainReader fixture with bodies for A and C but not B. Assert the server does not send A,C as if the
  requested A..C range were contiguous.

### RLY-09: Mux ingress failure closes channels but not the bearer

Severity: High.

Evidence:

- `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:413` catches ingress
  `RuntimeException`.
- `Mux.java:445` through `Mux.java:449` sets `running=false`, `closed=true`, and closes channels.
- There is no `bearer.close()` in this failure path; `Mux.close()` does close the bearer at
  `Mux.java:563` through `Mux.java:575`.

Why it matters:

On fatal framing errors, malformed SDUs, read failures, or reassembly overruns, the mux marks itself
closed but may leave the underlying transport open until an outer owner closes it. Several owners do
close in `finally`, but `Mux` as a primitive should actively tear down the bearer on fatal ingress
termination. Otherwise a generic caller can retain half-dead sockets and peer-side resources.

Fix direction:

In `ingressLoop` `finally`, close the bearer directly or call an internal close path that does not
re-enter logging. Preserve `closedLocally` semantics so diagnostics still distinguish local shutdown
from peer failure.

Tests:

- Bearer test that throws a malformed SDU and asserts `close()` is called on the bearer.

### RLY-10: `StreamBearer.readFully` spins if a custom stream returns zero bytes

Severity: Medium.

Evidence:

- `network-mux/src/main/java/com/zw3rk/bean/network/mux/StreamBearer.java:42` loops while
  `read < len`.
- `StreamBearer.java:43` reads into the target buffer.
- `StreamBearer.java:44` through `StreamBearer.java:50` handles only `n < 0`; `n == 0` repeats the
  loop without progress.

Why it matters:

Plain blocking socket streams should not normally return zero for positive-length reads, but custom
or test bearers can. Treating zero as progress creates a CPU spin and can hide nonblocking stream
misuse.

Fix direction:

Reject `n == 0` with `MuxException`, or add a bounded retry/backoff only for a bearer type that
explicitly documents zero-length reads.

Tests:

- InputStream fixture that returns zero repeatedly; assert `readFully` fails instead of spinning.

### RLY-11: Lenient CBOR item scanner has overflow and recursion DoS risks

Severity: High.

Evidence:

- `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:329` starts the
  recursive `scanItem`.
- `MuxChannel.java:363` through `MuxChannel.java:366` reads 64-bit additional-info into a signed
  `long`.
- `MuxChannel.java:373` through `MuxChannel.java:374` computes `long e = p + arg` and casts to int.
- `MuxChannel.java:378` through `MuxChannel.java:389` recursively scans arrays/maps for `arg` items.
- `MuxChannel.java:392` recursively scans tagged items.

Why it matters:

Malformed CBOR with huge 64-bit lengths can overflow signed arithmetic and produce wrong item
boundaries. Deeply nested definite or indefinite containers can exhaust the Java stack. Both are
remote-triggerable because mux channels reassemble CBOR items from peer-provided bytes.

Fix direction:

Replace the scanner with an iterative bounded scanner, or add strict depth and length checks:

- reject `ai=27` values above `Integer.MAX_VALUE` and above remaining bytes;
- use checked addition for `p + arg`;
- cap nesting depth;
- cap map/array item counts before looping.

Tests:

- Fuzz/fixture tests for ai=27 maximum length, negative signed long, deeply nested arrays, and
  unterminated indefinite containers.

### RLY-12: Outbound mux frames materialize whole messages under the global egress lock

Severity: Medium.

Evidence:

- `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:501` through `Mux.java:525`
  frames an entire outbound message into `ByteArrayOutputStream`, converts it to a single byte array,
  then writes it.
- The work happens under `egressLock` at `Mux.java:503`.

Why it matters:

Large BlockFetch replies can allocate large contiguous arrays and hold the single egress lock while
framing. A slow or malicious downstream peer can turn a large response into heap pressure and block
other mini-protocol egress on that connection.

Fix direction:

Add outbound message caps that mirror ingress caps and stream SDU chunks through a bounded scratch
buffer. Keep egress serialization but avoid full-message materialization.

Tests:

- BlockFetch response near the cap should not allocate more than a bounded chunk buffer.

### RLY-13: Swarm manager does not terminate live followers for peers removed from discovery

Severity: Medium.

Evidence:

- `node-app/src/main/java/com/zw3rk/bean/node/relay/RelaySwarm.java:93` through
  `RelaySwarm.java:103` starts missing followers and removes only dead threads.
- `RelaySwarm.java:122` checks `peers.peers().contains(host)` only at the top of the follower
  reconnect loop.
- A live `FollowSession.followOnce` connection can remain active even after the host disappears from
  discovery.

Why it matters:

If a Fly machine is removed, replaced, or reclassified, an existing socket to it can continue
co-writing the shared `WindowedChainReader` until that connection drops. That weakens the operator's
ability to remove a bad/stale swarm member quickly and can waste hot-window resources.

Fix direction:

Track per-host connection handles and close the mux when a host is no longer in the discovered set.
This is another place where a shared connection supervisor would simplify lifecycle reasoning.

Tests:

- Fake `SwarmPeers` changes from `[A]` to `[]`; assert the active follower connection is closed rather
  than waiting for reconnect.

### RLY-14: Relay auth certificates have no expiry, revocation, or minimum counter policy

Severity: Medium.

Evidence:

- `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayAuthCert.java:65` through
  `RelayAuthCert.java:83` signs `DOMAIN || authVKey || counter`.
- `node-app/src/main/java/com/zw3rk/bean/node/relay/RelayAuth.java:139` through
  `RelayAuth.java:145` verifies only the cert signature and challenge signature.
- No not-before/not-after, key id, revocation list, or minimum counter is checked by the relay.

Why it matters:

The nonce prevents replay of a connection challenge, but it does not revoke an old relay-auth key. If
an auth secret leaks, or an obsolete cert is copied, it remains valid as long as the relay trusts the
pool cold vkey.

Fix direction:

Add validity bounds to the cert and a relay config value for `minRelayAuthCounter` or an allowlist of
current auth key IDs. Log the cert counter/key id on accepted auth so rotation evidence is visible.

Tests:

- Expired cert and lower-than-min-counter cert must fail auth.

### RLY-15: Relay Fly scaling script can clone the wrong process group

Severity: High.

Evidence:

- `cloud/relay-fly/fly.toml:24` through `fly.toml:26` defines two process groups: `relays` and
  `leios`.
- `cloud/relay-fly/scale.sh:15` through `scale.sh:17` picks `.[0].id` as the template machine.
- `scale.sh:22` through `scale.sh:30` treats any machine in a region as satisfying the relay
  presence check and clones the unfiltered template into missing regions.

Why it matters:

An operator trying to spread relay coverage can accidentally clone a Leios machine instead of a light
relay, or think a region has relay coverage because it has only a Leios process. This looks like a
diffusion/block-adoption problem while the actual bug is fleet composition.

Fix direction:

Filter `fly machines list --json` by process group before selecting the template and before computing
present regions. Require an explicit `--process=relays|leios` or split scripts per process group.

Tests:

- Add a shell/jq test fixture with one `leios` first and one `relays` second; assert the selected
  template and region coverage are for `relays` only.

### RLY-16: Forward reanchor can strand retained downstream cursors across a block-number gap

Severity: High.

Evidence:

- `node-app/src/main/java/com/zw3rk/bean/node/relay/WindowedChainReader.java:221` through
  `WindowedChainReader.java:240` implements `reanchorAhead` by appending the ahead header while
  retaining the old tail. The method comment explicitly allows a momentarily non-contiguous window.
- `WindowedChainReader.java:362` through `WindowedChainReader.java:367` serves the next header by
  looking up `current.blockNo() + 1` in `byNumber`.
- `WindowedChainReader.java:405` through `WindowedChainReader.java:407` returns no rollback point
  when the cursor hash is still retained in `byHash`.

Why it matters:

If the relay jumps forward and keeps an old disconnected tail, a downstream peer whose cursor is in
that retained tail can be served up to the tail's last contiguous block. At the gap, `nextHeader`
returns empty because `current.blockNo() + 1` is missing, and `rollbackPoint` also returns empty
because the cursor hash is still retained. The relay can therefore advertise a higher tip while
stranding existing peers as if they are caught up. This is directly relevant to block adoption: hot
public peers can stop moving through this relay until they reconnect or independently re-intersect.

Fix direction:

Represent gap anchors explicitly, or do not retain disconnected tails after a forward reanchor. A
serving reader should have one of two clear states for any downstream cursor:

- contiguous successor available;
- cursor must roll back or re-intersect because the retained chain segment is disconnected from the
  advertised tip.

The simplest safe fix is to evict the old tail when `reanchorAhead` jumps over a missing block-number
range. If preserving the tail is required, add a `gapAfter` marker and make `nextHeader`/`rollbackPoint`
force re-intersection for cursors at the gap boundary.

Tests:

- Build a window with blocks 100 and 101, call `reanchorAhead(110, ...)`, and assert a peer at block
  101 does not receive "no next header and no rollback" while the reader advertises tip 110.
- Add a responder-level ChainSync test that verifies a disconnected retained cursor is forced to
  re-intersect.

### RLY-17: Relay follow path hard-codes Conway and can wedge at parsed-era hard forks

Severity: Medium.

Evidence:

- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java:70`
  through `BlockHeader.java:91` models both Conway and Dijkstra as parsed Praos-shaped headers and
  exposes `isParsed()`.
- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockView.java:54`
  through `BlockView.java:72` likewise treats Conway and Dijkstra blocks as parsed body views.
- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/era/Era.java:159` through
  `Era.java:171` keeps era capability in the shared registry.
- `node-app/src/main/java/com/zw3rk/bean/node/follow/N2nFollowEngine.java:207` through
  `N2nFollowEngine.java:215` still throws on every non-Conway ChainSync header.

Why it matters:

The relay adoption path is stricter than the shared parsed-header/body model. At a Conway-to-Dijkstra
style hard fork, the producer path may be able to forge or the protocol layer may parse the new
Praos-shaped header, but `N2nFollowEngine` will stop following as soon as it sees a non-Conway
header. That makes relay hotness depend on a duplicated era gate instead of the central capability
registry.

Fix direction:

Replace the direct `header.isConway()` gate with a shared "relay can verify and serve this era"
predicate. The predicate should require all parts needed for safe relay service: ChainSync header
parse, BlockFetch body parse, body-hash verification, and any era-specific body wrapping rules. Until
an era is fully safe, fail with an actionable unsupported-era error; once it is safe, the relay should
not need a separate code change in `N2nFollowEngine`.

Tests:

- Add a Dijkstra/Praos-shaped header fixture and assert the relay follow gate follows the shared
  capability decision rather than a hard-coded Conway check.
- Add a negative fixture for an unparsed era and assert it fails loudly with the era name.

### RLY-18: Cold swarm body refetch can pin a public BlockFetch responder on slow peers

Severity: Medium.

Evidence:

- `node-app/src/main/java/com/zw3rk/bean/node/relay/SwarmBodyFetcher.java:58` iterates through
  all current peer hosts sequentially.
- `SwarmBodyFetcher.java:59` uses a 5 second connect timeout but calls `Mux.connectTcp(host, port,
  CONNECT_TIMEOUT_MILLIS)` with the mux default steady-state read timeout.
- `SwarmBodyFetcher.java:64` through `SwarmBodyFetcher.java:68` then waits for a one-block
  BlockFetch range from each peer before trying the next host.
- `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:231` through `Mux.java:240`
  shows that the three-argument `connectTcp` uses the default read timeout.

Why it matters:

A downstream public peer can request a cold body that the relay only has as a header. The relay's
BlockFetch responder then calls `WindowedChainReader.block`, which can synchronously walk slow or
non-responsive swarm peers before deciding the body is unavailable. Multiplied by peer count and
public requests, this can keep responder threads and mux resources busy during exactly the period
where the relay should remain hot.

Fix direction:

Use a short per-body swarm read deadline distinct from normal ChainSync read timeouts, cap the number
of peers tried per public request, and add negative/backoff state for peers that just failed to serve
the body. A bounded race across two or three peers is also safer than walking the whole list
serially, provided returned bodies are verified per RLY-03.

Tests:

- Fake three swarm peers that accept but never answer BlockFetch; assert the public request returns
  within the configured short cold-fetch budget.
- Assert a recently timed-out peer is skipped until its backoff expires.

### SEN-01: Cloudflare coordinator is fail-open when `AUTH_TOKEN` is missing

Severity: Critical.

Current status (2026-07-05): **FIXED/SUPERSEDED** by the coordinator fail-closed `authGate` and
`cloud/coordinator-cf/test/auth-bounds.test.ts`. The content-address verification note in this section
remains covered by open `COORD-1`/D3 follow-up.

Evidence:

- `cloud/coordinator-cf/src/worker.ts:50` through `worker.ts:58` protects `/v1/bodies/claim` only
  when `env.AUTH_TOKEN` is truthy.
- `worker.ts:65` through `worker.ts:72` protects `/v1/known.bloom` only when `env.AUTH_TOKEN` is
  truthy.
- `worker.ts:123` through `worker.ts:133` validates PUT signatures only when `env.AUTH_TOKEN` is
  truthy.
- `worker.ts:205` through `worker.ts:206` returns constant signature `"dev"` when no token exists.
- The local smoke test documents this dev behavior at `cloud/coordinator-cf/test/do-smoke.sh:20`
  through `do-smoke.sh:22` and uses `sig=dev` at `do-smoke.sh:36` through `do-smoke.sh:37`.
- The JDK coordinator has the safer production pattern: it refuses unauthenticated non-loopback
  starts at `sentry-coordinator/src/main/java/com/zw3rk/bean/sentry/coordinator/CoordinatorServer.java:70`
  through `CoordinatorServer.java:78`.

Why it matters:

If the Cloudflare secret is absent after deploy, anyone can claim body IDs, PUT raw objects under
valid-looking keys, and poison the per-network bloom. Because body keys are content-addressed by
convention rather than verified on the Worker, this can corrupt downstream evidence and public body
lookups.

Fix direction:

Fail closed by default:

- require `AUTH_TOKEN` for claim, bloom, and PUT signing;
- move insecure local dev behavior behind an explicit `ALLOW_INSECURE_DEV=1` flag that refuses custom
  domains/routes;
- add a smoke/deploy check that verifies unauthenticated claim/bloom/put return 401/403 in production
  config;
- consider verifying body/key consistency before storing, at least for block bodies where the Worker
  can decode the header hash or delegate verification to a trusted store path.

Tests:

- Worker tests for missing `AUTH_TOKEN` on claim, known.bloom, and put.
- Wrangler deploy preflight that fails if production route has no secret.

### SEN-02: Body refs are published before asynchronous coordinator storage succeeds

Severity: High.

Evidence:

- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/CapturingTxConsumer.java:126`
  through `CapturingTxConsumer.java:139` calls `bodyCoordinator.submit(...)`, immediately sets
  `ref = raw/<network>/tx/<txId>`, and publishes `TxBodySeen`.
- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/SentryFollower.java:496`
  through `SentryFollower.java:515` does the same for block bodies.
- `CapturePeerConnection.java:321` through `CapturePeerConnection.java:330` repeats it in the
  production peer-selection path.
- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/BodyCaptureCoordinator.java:116`
  through `BodyCaptureCoordinator.java:128` can drop queued bodies under backpressure.
- `BodyCaptureCoordinator.java:166` through `BodyCaptureCoordinator.java:176` drops a batch when the
  coordinator claim fails.
- `BodyCaptureCoordinator.java:221` through `BodyCaptureCoordinator.java:240` drops after PUT retries
  fail.
- `BodyCaptureCoordinator.java:318` through `BodyCaptureCoordinator.java:325` interrupts the worker
  and shuts down uploads without draining the queue.
- `sentry-agent/src/main/java/com/zw3rk/bean/sentry/agent/SentryAgent.java:485` through
  `SentryAgent.java:494` closes the body coordinator before the final event sink flush/uploader drain.

Why it matters:

The event stream can claim that `raw/<network>/<kind>/<id>` exists even when the body was dropped
later. Public APIs, validators, and operator runbooks then chase missing R2 objects and may interpret
them as external failures instead of local capture drops.

Fix direction:

Make body capture state explicit:

- publish `body_seen` with no durable ref until storage succeeds, or mark it `body_ref_status=pending`;
- publish a separate `body_stored` event after claim+PUT succeeds;
- publish a `body_dropped` event with reason (`backpressure`, `coordinator`, `put_failed`,
  `shutdown`) when it does not;
- on shutdown, stop accepting new bodies, drain the queue for a bounded grace period, then flush
  events.

Tests:

- Force coordinator failure and assert no event with a durable `raw/...` ref is published as available.
- Force shutdown with queued bodies and assert either drained refs or explicit drop events.

### SEN-03: Global dedup skips bodies based only on a Bloom filter hit

Severity: High.

Evidence:

- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/CapturePolicy.java:87` through
  `CapturePolicy.java:88` fetches in `GLOBAL_DEDUP` only when the ID is new locally and
  `!known.mightContain(network, id)`.
- The Cloudflare coordinator comments say R2 `.head()` is the authority, but the agent-side policy
  can skip before it calls claim.

Why it matters:

Bloom filters have false positives. A false positive means the sentry skips fetching a body that the
fleet may not actually have. For best-effort observability this may be acceptable at a quantified low
rate, but for evidence pipelines and public body availability it creates silent data loss.

Fix direction:

Treat the Bloom filter as a prefilter, not final authority, for evidence-critical modes. Options:

- call `claim` on local-new bodies even on Bloom hits, letting R2 HEAD be authoritative;
- add exact lookup for a sample of Bloom hits and alarm if false positives appear;
- separate `GLOBAL_DEDUP_FAST` from `GLOBAL_DEDUP_EVIDENCE` so operators choose the tradeoff
  explicitly.

Tests:

- KnownSet fixture with a forced Bloom false positive should still lead to claim/fetch in evidence
  mode.

### SEN-04: Raw spool returns refs even when raw append failed

Severity: Medium.

Evidence:

- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/SpoolingEventSink.java:92`
  through `SpoolingEventSink.java:103` catches `SpoolFullException`, increments `dropped`, but still
  returns `object.localRef()`.

Why it matters:

On the non-global-dedup path, event metadata can point to a local raw object that was not spooled.
This is the local-disk analogue of SEN-02.

Fix direction:

Return `Optional<String>` or a structured result from `publishRawObject`. Force callers to publish
either an available ref or a dropped-body status.

Tests:

- Fill raw spool, call `publishRawObject`, and assert callers publish no successful raw ref.

### SEN-05: TxSubmission2 consumer does not verify returned tx bodies match requested tx IDs

Severity: Medium.

Evidence:

- `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Server.java:126`
  through `TxSubmission2Server.java:131` builds `toRequest` from announced tx IDs.
- `TxSubmission2Server.java:133` through `TxSubmission2Server.java:151` accepts `ReplyTxs` when the
  count is not larger than requested and calls `consumer.receive(tx)` for each returned body.
- It does not compute each returned tx ID or compare declared sizes.

Why it matters:

A malicious provider can announce one tx ID and return a different body. The sentry will still record
the announced `tx_id_seen` and a separate `tx_body_seen` for whatever body was returned. The relay
mempool path may validate before admission, but the protocol server still acknowledges the announced
IDs next round.

Fix direction:

Track requested IDs and declared sizes. For each returned tx:

- compute the Cardano tx ID;
- require it is in the requested set and not duplicated;
- check encoded size against the announced size where the protocol provides it;
- record a peer protocol violation on mismatch.

Tests:

- Fake provider announces A and returns body B; assert violation and no successful receive for B under
  A's request.

### SEN-06: Sentry HMAC peer identity has a hard-coded default secret

Severity: Medium.

Evidence:

- `sentry-agent/src/main/java/com/zw3rk/bean/sentry/agent/SentryConfig.java:162` through
  `SentryConfig.java:164` defaults `hmac.secret` to `"bean-sentry-default-secret"`.

Why it matters:

Peer IDs are intended to be privacy-preserving HMACs. With a public default, independent deployments
that omit the secret produce linkable peer IDs, and anyone can dictionary likely peers for the default
deployment.

Fix direction:

Require a non-default secret for any mode that uploads, serves public API data, or binds externally.
Allow default only under an explicit local/dev flag. Emit a startup error rather than a warning for
production profiles.

Tests:

- Config test: default secret plus collector/coordinator/inbound enabled fails.

### SEN-07: Sentry exits successfully when no peers are configured

Severity: Medium.

Evidence:

- `sentry-agent/src/main/java/com/zw3rk/bean/sentry/agent/SentryMain.java:50` through
  `SentryMain.java:56` logs missing peers and returns from `main`.

Why it matters:

In container/orchestrator deployments, exit 0 can look like a clean completion rather than a broken
capture service. A sentry fleet can silently stop capturing because an env var changed.

Fix direction:

Exit non-zero when no peers are configured unless an explicit `--dry-run` or `allow.empty.peers=true`
setting is present.

Tests:

- Main/config integration test asserts missing peers returns non-zero status.

### SEN-08: Legacy `SentryFollower` side threads are not supervised

Severity: Medium.

Evidence:

- `sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/SentryFollower.java:320`
  through `SentryFollower.java:374` starts TxSubmission2, ChainSync, BlockFetch, KeepAlive, optional
  PeerSharing, and keepalive threads, then runs `followChain` in the foreground.
- `SentryFollower.java:522` through `SentryFollower.java:534` catches keepalive failures and returns.
- Side-thread exits do not close the mux or force reconnect.

Why it matters:

If the tx capture thread dies but chain following remains alive, the connection looks healthy while
mempool capture is gone. Production currently enables `PeerSelectionOutbound` for outbound, but this
legacy path remains available and the same lifecycle pattern appears in several places.

Fix direction:

Use one shared supervisor policy: any required protocol thread exiting unexpectedly closes the mux and
marks the peer dead; optional PeerSharing failures can be isolated.

Tests:

- Force TxSubmission2 responder violation and assert the connection closes/reconnects.

### SEN-09: Secrets are passed to the JVM as command-line `-D` flags

Severity: Medium.

Evidence:

- `cloud/sentry-fly/entrypoint.sh:86` through `entrypoint.sh:97` builds `SENTRY_AGENT_OPTS` with
  `-Dsentry.coordinator.token=${SENTRY_COORDINATOR_TOKEN:-}` and
  `-Dsentry.collector.token=${SENTRY_COLLECTOR_TOKEN}`.

Why it matters:

Command-line arguments are often visible through process listings, crash diagnostics, runtime
metadata, and support bundles. Fly secrets are protected at rest, but this script re-exposes them as
process arguments.

Fix direction:

Read secrets from environment inside Java without copying them to args, or pass a path to a secret
file with restricted permissions. Make diagnostic dumps redact these values.

Tests:

- Start script test that checks generated JVM args do not contain token values.

### SEN-10: Public API coordinator URL is hard-coded and coordinator fetches have no timeout

Severity: Medium.

Current status (2026-07-05): **PARTIAL.** Public coordinator fetch timeout handling landed in `rest.ts`
via `fetchWithTimeout` and `http-timeout.test.ts`; `COORDINATOR_URL` is still a hard-coded production
constant.

Evidence:

- `cloud/sentry-api-cf/src/rest.ts:37` hard-codes `COORDINATOR_URL =
  "https://coordinator.kalxas.com"`.
- `rest.ts:249` through `rest.ts:252` fetches block contents without `AbortSignal.timeout`.
- `rest.ts:284` through `rest.ts:287` fetches tx detail without `AbortSignal.timeout`.
- `cloud/sentry-api-cf/src/worker.ts:201` through `worker.ts:204` uses the same unbounded pattern in
  scheduled script-registry population.

Why it matters:

Environment drift is likely: sentry agents use `SENTRY_COORDINATOR_URL`, while the API Worker always
reads Kalxas production. A staging or blue/green deployment can silently read the wrong body store.
Also, a stalled coordinator can hang interactive API requests and the scheduled registry path.

Fix direction:

Move coordinator base URL into Worker env with validation. Wrap all coordinator reads in a shared
client helper that uses `AbortSignal.timeout`, returns explicit 502/504, and keeps cron failures
isolated from public request latency.

Tests:

- Worker tests with a never-resolving coordinator fetch assert timeout response.
- Config test asserts non-production Worker can override coordinator URL.

### SEN-11: Multi-network sentry default exceeds the documented 256 MB safety envelope

Severity: Medium.

Evidence:

- `cloud/sentry-fly/fly.toml:24` defaults `SENTRY_NETWORKS` to
  `preview,preprod,mainnet,leios`.
- `cloud/sentry-fly/entrypoint.sh:81` through `entrypoint.sh:84` fixes `-Xmx64m` and native limits for
  a 256 MB VM.
- `cloud/sentry-fly/fly.toml:82` through `fly.toml:86` documents a 256 MB VM and says to bump to 512
  if inbound plus three networks runs into memory.

Why it matters:

The runtime is configured for four networks by default while comments warn multi-network memory is
tight. Memory pressure can trigger peer shedding or OOM restarts, reducing capture coverage and
making block/mempool observability look like a network problem.

Fix direction:

Validate network count against VM memory on startup. Require an explicit override for four-network
256 MB operation, or calculate targets/heap/queue budgets per network.

Tests:

- Entrypoint/config test: four networks on 256 MB without override fails with an actionable message.

### SEN-12: ClickHouse ingest flush holds a global sink lock during network I/O

Severity: Medium.

Evidence:

- `sentry-ingest/src/main/java/com/zw3rk/bean/sentry/ingest/ClickHouseSink.java:114` through
  `ClickHouseSink.java:146` synchronizes on `lock`, builds the HTTP request, sends it to ClickHouse,
  and clears the buffer only after success.
- `sentry-ingest/src/main/java/com/zw3rk/bean/sentry/ingest/IngestServer.java:150` through
  `IngestServer.java:170` calls `metadata.accept` for request events and then `metadata.flush`.

Why it matters:

The retained-buffer behavior is correct for durability, but the synchronized network call serializes
all ingest request handlers behind a slow ClickHouse insert. Under ClickHouse stalls, the HTTP server
can accumulate blocked virtual threads and backpressure all sensors at once.

Fix direction:

Use an actor/queue: request handlers append immutable batches to a durable local queue, return after
durable accept, and one writer task flushes to ClickHouse. Keep retry semantics, but move network I/O
out of the request critical section.

Tests:

- Fake slow ClickHouse and assert multiple ingest requests do not all block on one monitor.

## Maintainability and design observations

### M-01: Block body verification is duplicated and incomplete

`SentryFollower` and `CapturePeerConnection` contain near-identical body fetch/verify/publish code.
Relay fetch logic has a separate, less verified implementation. A small pure helper would improve
DRY and make it harder for one path to verify body hash while another forgets header identity.

Recommended shape:

- `BlockBodyVerifier.verify(HeaderFacts expected, byte[] blockFetchBytes) -> VerifiedBlockBody`
- no side effects;
- returns a value object with raw bytes, header hash, body hash status, slot, block number, tx count
  if cheap;
- every relay/sentry fetch path consumes that value.

### M-02: Connection lifecycle policy is hand-coded in too many places

The repo has several variants of "start protocol side threads, close mux on any required failure":
`RelayServer` does this well, `RelayUpstreamListener` does it for keepalive, `FollowSession` and
legacy `SentryFollower` do not, and `CapturePeerConnection` has hot/warm complications.

Recommended shape:

- shared `MuxConnectionSupervisor` with required and optional tasks;
- required task exit closes mux;
- optional task exit records status only;
- activation/deactivation represented as explicit events, not boolean flags scattered across
  threads.

### M-03: Body capture should be event-sourced

Current code publishes `*_body_seen` and separately tries to store raw bytes. For a distributed sentry
fleet this is easier to reason about as events:

- `BodyObserved(id, sha256, peer, status=verified|mismatch|undecodable)`
- `BodyClaimed(id, decision=upload|skip)`
- `BodyStored(id, ref)`
- `BodyDropped(id, reason)`

Then the public API can compute `have_body` from `BodyStored`, not from an optimistic ref string.

### M-04: `WindowedChainReader` is a mutable shared window with multiple writers

`WindowedChainReader` is carefully synchronized, but the invariants are complex: producer feed,
swarm followers, reanchor-ahead, rollback, header-only bodies, and on-demand refetch all mutate shared
state. A pure reducer plus immutable snapshots would make adoption bugs easier to audit:

- events: `HeaderArrived`, `BodyVerified`, `Rollback`, `ReanchorAhead`, `Evict`;
- reducer returns a new bounded window snapshot plus body-cache commands;
- serving peers read snapshots, not mutable maps.

This is a refactor direction, not a prerequisite for the immediate fixes above.

## Prioritized fix plan

1. Patch Cloudflare coordinator fail-closed behavior and add production tests for missing token.
2. Add the shared block body verifier and wire it into relay follow, swarm refetch, and sentry body
   capture.
3. Fix `WindowedChainReader` forward-reanchor gap handling so retained cursors cannot be stranded
   behind an advertised higher tip.
4. Fix `PeerSelectionOutbound` activation/demotion lifecycle, with regression tests for
   promote/demote/promote.
5. Add upstream-listener connection caps and pre-auth protocol gating.
6. Make body refs truthfully represent durable storage, including shutdown drain/drop events.
7. Harden mux scanner/transport edge cases and outbound framing allocation.
8. Fix relay Fly scaling script process-group filtering.
9. Move relay era support to the shared capability gate and bound cold swarm body refetch latency.
10. Add cert expiry/min-counter for relay auth.

## Verification status

This report is a static audit artifact. At the time it was written, no production commands were run
and no code fixes were applied. Recommended local checks after any fix batch:

```sh
nix develop -c gradle :network-mux:test :network-protocols:test :node-app:test :sentry-protocol:test :sentry-agent:test
nix develop -c make coordinator-cf-test
nix develop -c make sentry-api-cf-test
bash scripts/lode-index.sh --check
```
