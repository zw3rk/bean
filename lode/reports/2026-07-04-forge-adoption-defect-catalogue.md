---
type: Report
title: "Forge adoption defect/security catalogue - cardano-bean and relays"
date: 2026-07-04
status: Remediated; operational evidence gates pending
---

# Forge adoption defect/security catalogue - cardano-bean and relays

## Scope and method

This is a static source and LODE-evidence review of the forge/adoption path and relay path. The
first pass was at `5d5b1f56d` on branch `review/relay-forge-adoption`; this version also includes a
follow-up source pass through `89d729dda`. I did not query production hosts or change runtime code.
I used the current codebase, launch scripts, Fly relay config, recent LODE RCAs/audits, and primary
upstream Cardano/Ouroboros references for topology and version context:

- `lode/reports/2026-07-03-relay-sentry-code-security-audit.md`
- `lode/reports/2026-07-03-relay-4002-backhaul-stall-rca.md`
- `lode/reports/2026-07-03-leios-adoption-session.md`
- `lode/plan/adoption-latency.md`
- `lode/plan/relay-outbound-peering.md`
- `lode/research/consensus/forge-on-fork-stall.md`
- Upstream `cardano-node` topology issue #6304: outside testing, block producers should rely on
  trusted local roots rather than ledger peers.
- Upstream `cardano-node` 11.0.1 release notes: PV11 support and experimental PV12 target are live
  concerns, so producer protocol-major handling is an adoption surface, not just metadata.
- Upstream `ouroboros-network` changelog: Cardano-specific peer-selection/churn logic lives in
  `cardano-diffusion`, reinforcing that peer curation is first-class diffusion machinery.

Goal: maximize eligible led slots that become network-adopted blocks. For this report, the useful
pipeline is:

1. led slot known,
2. producer has current eta/sigma/KES and a fresh adopted parent,
3. block bytes are built and appended quickly,
4. relay ingress pulls header/body from producer,
5. swarm converges and public fan-out serves a contiguous, truthful chain,
6. external peers actually pull bodies,
7. the wider network follows the forged hash back.

The 90%+ target should be measured over eligible led slots, not only over forged blocks. That
denominator must exclude inherent VRF/slot tie losses but must include led slots skipped by local
software, stale-tip gates, KES, null eta/sigma, relay outage, or observability gaps.

## Current strengths to preserve

- Darwin producers are not on the old serial follow path: `ops/darwin-2/bean-node.sh` enables
  `--ledger-peers 20 --follow-pipeline-depth 16`, `--peer-rank adoption`, relay dial-out, and
  25 ms boundary spin for preview/preprod.
- The producer forge loop has useful latency controls: leadership schedule, VRF cert cache, KES warm
  checks, per-stage timing, and precise slot-boundary spin.
- Multi-peer follow now has a continuous 200 ms selection ticker, bounded reorg fetch budget, fast
  peer health ticks, wrong-network peer bans, and an opt-in tip-delivery ranking mode.
- Relay operations have improved since the 4002 stall: bounded producer backhaul read timeout,
  relay-side and producer-side aggressive keepalive, public PeerSharing advertisement, outbound
  bootstrap peering, PROXY protocol for external peer attribution, disk body store, and a fixed scale
  script that spreads both Fly process groups.
- Existing telemetry is valuable: forge metrics, diffusion CSV, ready consumer counts, adoption
  verdict logs, tip-delivery p50/p95, relay reach sampling, and LODE runbooks. The open issue is
  completeness and trust boundaries, not absence of signal.

## Top risk register

| ID | Severity | Area | Status | Short name |
|---|---:|---|---|---|
| FAD-01 | Critical | relay/follow | Fixed | Fetched bodies are not bound to ChainSync headers |
| FAD-02 | High | relay/follow | Fixed | Light relay rejects parsed Dijkstra headers |
| FAD-03 | High | relay/window | Fixed | Forward re-anchor can leave a non-contiguous advertised chain |
| FAD-04 | High | relay/BlockFetch | Fixed | BlockFetch can emit a short/non-contiguous successful batch |
| FAD-05 | High | relay/security | Fixed | Producer upstream port exposes full mux pre-auth and lacks admission caps |
| FAD-06 | High | mux/security | Fixed | Mux teardown/scanner/bearer edge cases create DoS surfaces |
| FAD-07 | High | liveness | Fixed | Keepalive failure does not close mux on several follow paths |
| FAD-08 | High | producer/adoption | Partial/gated | Tip-delivery ranking is available but not live; veto remains unrecalibrated |
| FAD-09 | High | producer/telemetry | Fixed | Led-but-skipped outcomes are not first-class |
| FAD-10 | High | relay/topology | Empirical soak pending | Relay external reach is still the adoption ceiling |
| FAD-11 | High | leios/topology | Fixed/gated | Leios relay fans out the public upstream by default, not the bean producer |
| FAD-12 | Medium | auth/security | Fixed | Relay auth certificate has no expiry, revocation, or min-counter policy |
| FAD-13 | Medium | tx/security | Fixed | TxSubmission2 returned bodies are not bound to requested txids/sizes |
| FAD-14 | Medium | relay/resource | Fixed/gated; soak pending | 256 MB relay heap can be stressed by egress buffering and public fan-out |
| FAD-15 | Medium | ops/perf | Operational gate; evidence pending | Three co-hosted spinning producers need CPU/GC SLO gating |
| FAD-16 | Medium | telemetry | Fixed | Diffusion tracker still drops early pulls and caps direct-pull detail |
| FAD-17 | Critical | producer/mempool | Fixed | Forge inlines the whole mempool; no block-packing budget |
| FAD-18 | High | producer/hard-fork | Fixed | Header protocol major is fixed at producer start or manual override |
| FAD-19 | High | bootstrap/security | Fixed/fail-closed | Snapshot trust is bypassed or warn-only in current producer ops |
| FAD-20 | High | producer/mempool | Fixed/fail-closed | Snapshot-less producer paths keep relaxed witness-only mempool validation |
| FAD-21 | High | relay/BlockFetch | Fixed | BlockFetch range validation can scan/serve over unbounded invalid ranges |

## Remediation update - 2026-07-05

Implementation branch/worktree:

- branch: `goal/forge-adoption-defects`
- worktree: `/Users/angerman/Projects/iohk/bean-forge-adoption-fixes`

Latest remediation commits:

- `38609b85f` / `3d2d85e26`: FAD-21 range-scan amplification regression and responder cap/preflight fix.
- `0784459f6` / `be58650f1`: public producer protocol-major override regression and guard.
- `8f70faeb2`: FAD-09 denominator edge-case regression coverage.
- `8497967df` / `cf4819145`: relaxed mempool tx diffusion regression and full-validation gate.
- `31503e206`: FAD-11 producer-owned Leios relay health gate, magic-164 dial-in tests, and Fly/Darwin topology wiring.
- `4b9ed74cf`: FAD-14 BlockFetch byte budget, relay tx-buffer byte cap, Fly resource sampler, and ops-gate regression coverage.

Verification evidence added in this continuation:

- `nix develop -c gradle :network-protocols:test --tests ...Regression_FAD14_blockfetch_response_byte_budget --tests ...Regression_FAD21_blockfetch_range_preflight_cap --tests ...BlockFetchServerTest --console=plain --no-build-cache --rerun-tasks`
- `nix develop -c gradle :node-app:test --tests com.zw3rk.bean.node.relay.RelayTxForwarderTest --tests com.zw3rk.bean.node.relay.RelayMainTest --tests com.zw3rk.bean.node.relay.RelayProducerHealthGateTest --tests com.zw3rk.bean.node.NodeConfigTest --console=plain --no-build-cache --rerun-tasks`
- `nix develop -c bash scripts/test/leios-relay-topology-test.sh && nix develop -c bash scripts/test/forge-adoption-ops-gate-test.sh`
- `nix develop -c gradle :network-protocols:test :node-app:test --tests 'com.zw3rk.bean.node.relay.*' --console=plain --no-build-cache --rerun-tasks`

Residual risk: FAD-10/FAD-11/FAD-14/FAD-15 remain operationally gated, not production-proven. The code
now fails closed or exposes gates for the known defects, but the 90%+ adoption claim still requires fresh
relay reach, Leios producer-tip equality, relay RSS/HWM, Darwin CPU/GC, and per-led-slot adoption-ledger
evidence.

## Detailed catalogue

### FAD-01 - fetched bodies are not bound to ChainSync headers

**Severity:** Critical. **Status:** Fixed.

Evidence:

- `N2nFollowEngine.flushBatch` fetches a range, checks only returned count, then constructs
  `ChainDb.Block` using ChainSync header facts and `unwrap(blocks.get(i))` as the body
  (`node-app/.../follow/N2nFollowEngine.java:323-360`).
- `WindowedChainReader.block` caches an on-demand body under the requested point after `refetch.fetch`
  returns, without decoding the body and checking header hash/body hash (`WindowedChainReader.java:391-399`).
- `SwarmBodyFetcher` returns the first fetched block body after only count checking
  (`SwarmBodyFetcher.java:64-68`).
- `LeiosFollowMain` stores the fetched RB block in `ChainDb` before body-hash logging, and a mismatch is
  logged rather than fail-closed (`LeiosFollowMain.java:263-290`).
- The primitives exist: `BlockView.unwrapFetchedBlock`, `BlockView.decode`, `headerHash`, and
  `computedBodyHash` can validate Conway and Dijkstra bodies (`BlockView.java:112-176`).

Impact:

An upstream, swarm sibling, or bootstrap peer can return a body that does not match the ChainSync
header. The relay then serves a header/hash from one block with body bytes from another. Downstream
honest peers will reject or fail to adopt; worse, the relay's disk cache can become poisoned under the
correct hash until eviction/restart. This directly attacks adoption and also makes relay evidence
untrustworthy.

Fix:

Create one shared verifier used by all fetched-block paths:

- unwrap optional tag-24 exactly once,
- decode `BlockView`,
- verify `BlockView.headerHash() == ChainSync header.headerHash()`,
- verify header block number, slot, prev hash, and era,
- verify `BlockView.computedBodyHash() == ChainSync header.bodyHash()`,
- store/cache only after all checks pass.

The Dijkstra/Leios RB path should apply this before `ChainDb.addBlock`, not after. Tests should include
wrong body, wrong header, right header/wrong body hash, short batch, Dijkstra body, and tag-24/bare
forms.

### FAD-02 - light relay rejects parsed Dijkstra headers

**Severity:** High. **Status:** Fixed.

Evidence:

- `N2nFollowEngine` rejects anything that is not `header.isConway()` (`N2nFollowEngine.java:208-215`).
- `BlockHeader` already parses both Conway and Dijkstra via `isParsed()` and `isDijkstra()`
  (`BlockHeader.java:80-93`).
- `BlockView` decodes Conway and Dijkstra blocks (`BlockView.java:120-149`).

Impact:

The light relay will loudly fail at a Dijkstra hard fork even though the codec surface can parse the
headers and bodies. For Leios/magic-164, the separate EB-capable process group exists, but the shared
relay-follow engine still has a Conway-only gate. Any adoption objective that depends on the same relay
machinery across era transition must remove this mismatch.

Fix:

Replace the Conway-only gate with `isParsed()` and route body-hash validation through the shared
verifier from FAD-01. Add tests for Conway and Dijkstra headers; keep unknown-era behavior fail-closed.

### FAD-03 - forward re-anchor can leave a non-contiguous advertised chain

**Severity:** High. **Status:** Fixed.

Evidence:

- `WindowedChainReader.reanchorAhead` appends an ahead header without checking linkage and explicitly
  keeps the old tail, allowing a non-contiguous window (`WindowedChainReader.java:201-239`).
- `nextHeader` finds the successor by `current.blockNo() + 1`, so a cursor in the retained tail sees no
  successor at the gap even while `tip()` advertises the higher re-anchored tip
  (`WindowedChainReader.java:354-370`).
- `rollbackPoint` returns empty for any retained cursor because it is considered on-chain
  (`WindowedChainReader.java:405-423`).

Impact:

The swarm catch-up fix avoids the prior full-window wipe, but it creates a different liveness hazard:
downstream peers sitting in the retained tail can be stranded at a false local tip. They are neither
rolled back nor advanced, while the relay advertises a higher tip. That reduces real parked-at-tip
consumers and can suppress body pulls exactly when a producer needs fast diffusion.

Fix:

Make the window representation contiguous from the advertised anchor to tip. Practical options:

- on re-anchor, drop the retained tail below the new anchor and force old cursors to re-intersect,
- or introduce an explicit gap boundary so `nextHeader`/`rollbackPoint` force a reconnect/intersect for
  cursors below the gap,
- never advertise a tip that cannot be reached by repeated `nextHeader` from any retained point.

Tests should simulate a tail cursor, a re-anchor ahead by >1 block, then assert the peer either gets a
valid rollback/intersection path or can roll forward contiguously.

### FAD-04 - BlockFetch can emit a short/non-contiguous successful batch

**Severity:** High. **Status:** Fixed.

Evidence:

- `BlockFetchServer.serveRange` starts a batch after the first block exists, then walks headers and sends
  a block only if `reader.block(cursor)` is present. Missing middle bodies are silently skipped and the
  server still emits `BatchDone` (`BlockFetchServer.java:81-102`).

Impact:

BlockFetch range replies are treated by follow code as ordinally aligned with the requested header
range. A missing middle body can shift later bodies left in the returned list. With FAD-01, that can
bind wrong bodies to headers; even after FAD-01, it causes repeated refetch/disconnect churn. This is an
adoption and resource issue under relay cache misses, non-contiguous re-anchor windows, and malicious
peers.

Fix:

A successful batch must be contiguous for the requested range. If any interior body is unavailable,
fail the range (`NoBlocks`) or terminate the batch before any partial success that a client can
misinterpret. Add a regression where `from` and `to` exist but the middle body is absent.

Status update:

- Fixed before this continuation by the contiguous range preflight in `BlockFetchServer` plus
  `ChainReader.blockRange` sparse-range tests. FAD-21 below extends the same responder preflight to
  invalid-range scan caps and byte budgets.

### FAD-21 - BlockFetch range validation can scan/serve over unbounded invalid ranges

**Severity:** High. **Status:** Fixed.

Evidence:

- Invalid ranges with a local `from` and detached or over-distant `to` could force the responder to walk
  forward until tip or until body availability failed.
- A range that was valid by count could still assemble a large byte response and multiply relay heap/egress
  pressure across public peers.

Impact:

Malformed or adversarial BlockFetch requests can consume relay CPU, disk reads, and egress capacity even
when no useful batch should be served. On a 256 MB public relay this is an adoption risk because restarts
drop parked consumers and erase the low-latency pull set for freshly forged blocks.

Fix:

- `BlockFetchServer` validates both endpoints before `StartBatch`, rejects non-descendant and over-limit
  ranges, enforces `DEFAULT_MAX_RANGE_BLOCKS`, and now also enforces `DEFAULT_MAX_RANGE_BYTES` before
  sending a successful batch.
- Regression coverage: `Regression_FAD21_blockfetch_range_preflight_cap` and
  `Regression_FAD14_blockfetch_response_byte_budget`.

### FAD-05 - producer upstream port exposes full mux pre-auth and lacks admission caps

**Severity:** High. **Status:** Fixed.

Evidence:

- `RelayUpstreamListener.UPSTREAM_PROTOCOLS` enables Handshake, ChainSync, BlockFetch, TxSubmission2,
  KeepAlive, and relay-auth on the bearer (`RelayUpstreamListener.java:60-67`).
- The accept loop starts an unbounded virtual thread per accepted socket (`RelayUpstreamListener.java:160-165`).
- The full mux is started before handshake/auth completes (`RelayUpstreamListener.java:171-201`).

Impact:

The public producer dial-in ports `4001/4002` are app-layer-authenticated, but the mux admits all
protocol ids before that authentication completes. An unauthenticated client can consume connection
slots, mux channels, buffers, parser CPU, and TxSubmission/BlockFetch work before being dropped. There
is also no global/per-IP cap like the public `RelayServer` has.

Fix:

Use a two-stage accept:

1. start a restricted bearer that admits only Handshake, KeepAlive if needed, and relay-auth;
2. after successful auth, start the full ChainSync/BlockFetch/TxSubmission responder/follower surface.

Also add a global cap, per-source cap, auth timeout, violation counters, and an explicit close-on-auth
failure. Reuse the `RelayServer` cap pattern where possible.

### FAD-06 - mux teardown/scanner/bearer edge cases create DoS surfaces

**Severity:** High. **Status:** Fixed.

Evidence:

- `Mux.ingressLoop` marks the mux closed and closes channels, but does not close the underlying bearer
  in `finally` (`Mux.java:513-517`).
- `MuxChannel` has a recursive lenient CBOR scanner with unchecked depth and dangerous large-length
  arithmetic/casts (`MuxChannel.java:322-412`).
- `StreamBearer.readFully` handles EOF but not `InputStream.read(...) == 0`, so a non-standard stream can
  spin (`StreamBearer.java:39-50`).
- `Mux.writeSdu` frames the entire message into one `ByteArrayOutputStream` while holding the egress lock
  (`Mux.java:570-593`).

Impact:

The mux is exposed to public peers on relays and producers. Malformed CBOR, huge declared lengths,
deeply nested structures, slow/non-draining peers, and zombie sockets can burn CPU/heap or keep file
descriptors alive. Under high adoption pressure this turns directly into missed diffusion: honest peers
wait behind bad peers and the 160 MB relay heap has little margin.

Fix:

- close the bearer/socket in mux ingress `finally`,
- make the CBOR scanner iterative with depth and length caps, rejecting overflow before casts,
- treat zero-byte reads as a bounded retry or violation,
- stream SDU frames in bounded chunks under the egress lock instead of materializing the full message,
- add adversarial mux tests for deep CBOR, 64-bit lengths, zero-read streams, and slow writes.

### FAD-07 - keepalive failure does not close mux on several follow paths

**Severity:** High. **Status:** Fixed.

Evidence:

- `RelayUpstreamClient.startBackhaulProber` correctly closes the mux in `finally`
  (`RelayUpstreamClient.java:216-230`), and `RelayUpstreamListener` has the matching post-R fix.
- `FollowSession.followOnce` starts `KeepAliveRunner.runPeriodic` without a `finally { mux.close(); }`
  (`FollowSession.java:72-80`).
- `MultiPeerFollower.tcpFactory` keepalive catches runtime failure and returns without closing the mux
  (`MultiPeerFollower.java:253-272`).
- `LeiosFollowMain.keepAliveLoop` swallows keepalive failure without closing the mux
  (`LeiosFollowMain.java:503-513`).

Impact:

The 4002 RCA proved that a keepalive prober that detects failure but does not close the mux is not a
liveness mechanism. The fixed producer-relay backhaul path should be copied to all follow shells.
Otherwise generic peer sessions, swarm follows, and Leios follows can remain parked until longer read
timeouts or external reconnects, keeping bad peers selected and slowing adoption.

Fix:

Every keepalive prober should own the mux or receive a close callback and close it in `finally` on any
exit. Add a common helper so this invariant is not hand-coded differently in each shell.

### FAD-08 - tip-delivery ranking is available but not live; veto remains unrecalibrated

**Severity:** High for adoption. **Status:** Partial/gated.

Evidence:

- The live Darwin wrapper uses `--follow-pipeline-depth 16` but still `--peer-rank adoption`
  (`ops/darwin-2/bean-node.sh:43-48`, `:55-61`).
- `NodeConfig` defaults `followPipelineDepth` to 1 and `peerRank` to `ADOPTION`
  (`NodeConfig.java:293-311`).
- The adoption latency plan says the historical live Preview run had 53/159 fixable propagation losses
  and an achievable ceiling near 89% if stale-tip losses are removed
  (`lode/plan/adoption-latency.md:24-41`).
- The same plan states tip-delivery ranking shipped behind `--peer-rank tip-delivery`, defaulting to
  adoption, and that veto recalibration remains Increment 4 (`lode/plan/adoption-latency.md:224-297`).

Impact:

Pipelining fixes recovery drain; it does not remove the steady-state problem of staying attached to
peers that are on-chain but consistently late. The 90% target depends on both pipeline and choosing the
fastest tip deliverers. The current `--forge-veto monitor` also uses wall-clock tip gap, which the plan
shows is dominated by normal block sparsity and cannot safely be flipped to enforce as-is.

Fix:

Flip one producer to `--peer-rank tip-delivery`, watch tip-delivery p95, churn, and forge outcomes for
at least one epoch, then roll to the other producers if it tightens. Recalibrate forge veto using the
tip-delivery signal rather than wall-clock gap before enforcing.

### FAD-09 - led-but-skipped outcomes are not first-class

**Severity:** High for a 90% KPI. **Status:** Fixed.

Evidence:

- `ProducerService` emits leadership/forge telemetry only for returned `PoolForge` outcomes
  (`ProducerService.java:592-617`).
- A chain-level veto returns an empty list, losing per-pool led/skip attribution
  (`ProducerService.java:663-667`, `:690-693`).
- Scheduled elected pools that return `Optional.empty()` are emitted as `forged=false`, which conflates
  KES, eta, sigma, forgeable gate, tip moved, and exceptions (`ProducerService.java:704-712`).
- `BlockProducer.produce` silently returns empty when live eta is unavailable (`BlockProducer.java:147-153`)
  and does not guard/report null sigma before `forge.forge(...)` (`BlockProducer.java:164-166`).
- `ForgeLoop` logs some led skip reasons locally, but they are not normalized into the adoption
  denominator (`ForgeLoop.java:317-340`, `:482-487`).
- `ForgeAdoptionTracker` verdicts are hash-based after a block is forged; they do not cover led slots
  that never produced a block (`ForgeAdoptionTracker.java:117-193`).

Impact:

The operator cannot compute "adopted / eligible led slots" or determine whether missed adoption comes
from no eta, null sigma, KES, stale-tip veto, append race, local exception, relay failure, or actual
network tiebreak. This is a control-plane defect: without a reliable denominator and reason taxonomy,
the 90% target is not auditable.

Fix:

Introduce a led-slot outcome event/CSV keyed by `(network, pool, slot, expected leader)` with reason:
`not_led`, `forged`, `no_eta`, `no_sigma`, `kes_expired`, `forge_veto`, `tip_moved`, `append_failed`,
`exception`, `schedule_unavailable`, `adopted`, `orphaned`, `unknown_external`. Join it with
forge-diffusion and external oracle results.

### FAD-10 - relay external reach is still the adoption ceiling

**Severity:** High for adoption. **Status:** Empirical soak pending.

Evidence:

- `RelayBootstrapDialer` is implemented and Fly config sets official preview/preprod bootstraps, public
  advertisement, and PROXY protocol (`cloud/relay-fly/entrypoint.sh:62-100`,
  `cloud/relay-fly/fly.toml:51-73`, `:87-89`, `:104-157`).
- The outbound peering plan records deployment working but says the remaining question is whether gossip
  yields external inbound dials and pulls (`lode/plan/relay-outbound-peering.md:144-152`).
- Earlier live diffusion notes showed real external pulls, but still reach as the ceiling: forged blocks
  could be pulled by a few peers and still lose because too little of the network saw them
  (`lode/plan/n2n-multipeer-diffusion.md:283-303`).
- `scripts/relay-reach-sample.sh` exists to trend external pulls/parked peers fleet-wide
  (`scripts/relay-reach-sample.sh:1-18`, `:62-85`).

Impact:

Fast forging is useless if too few well-connected peers are parked and pulling from the relay at the
moment of forge. A single anycast ingress is by design, but external pull reach must be empirically
high enough. If PeerSharing gossip is weak, adoption will remain below the target despite correct code.

Fix:

Make relay reach a release gate:

- report external parked peers, external pulls per forged block, and blocks with zero external pulls,
- run the reach sampler on a schedule and link it to forge outcomes,
- add deterministic downstreams/cooperating relays if gossip is insufficient,
- keep the producer's one opaque relay endpoint contract; do not leak Fly topology into producer ops.

### FAD-11 - Leios relay fans out the public upstream by default, not the bean producer

**Severity:** High for Leios adoption/topology. **Status:** Fixed/gated; live topology evidence pending.

Evidence:

- Fly `leios` process group defaults to `LEIOS_UPSTREAM_HOST=leios-node.play.dev.cardano.org`,
  `LEIOS_UPSTREAM_PORT=3001`, and no producer dial-in `4003` service
  (`cloud/relay-fly/fly.toml:75-85`, `:159-174`).
- `entrypoint-leios.sh` documents dial-mode only and uses that upstream by default
  (`cloud/relay-fly/entrypoint-leios.sh:25-33`, `:64-69`).
- Darwin leios launcher listens locally but does not dial the Fly relay and currently does not pass
  `--leios-produce` (`ops/darwin-2/bean-node.sh:63-72`).
- The Leios session RCA says adoption residual was topology: 13 consumers parked at bean tip, header in
  153 ms, zero body fetches, and the network fork-choice never picked bean's chain
  (`lode/reports/2026-07-03-leios-adoption-session.md:34-44`).

Impact:

The public `bean-relays:3003` Leios process is an EB-capable fan-out of the public IOG testnet chain by
default, not a fan-out of bean's own forged chain. That is useful for following, but it does not solve
bean's Leios adoption. A 90% target on Leios needs a producer-owned diffusion route and a second
independent topology path, not only local listening.

Fix:

Add an explicit producer-relay mode for Leios: either producer dial-in/auth on `4003` or an operator
override that points the Leios process at the bean producer. Add startup health that prints and checks
whether the relay tip hash matches the producer's tip when in producer-fan-out mode. Keep the current
public-upstream mode named as such to avoid false confidence.

Status update:

- Fixed in `31503e206`: Darwin Leios producers dial the relay on `:4003`, the relay fans out on `:3003`,
  and producer forging is held by `RelayProducerHealthGate` until the public fan-out proves it carries the
  producer tip.
- Regression coverage includes `RelayProducerHealthGateTest`, `RelayMainTest`, magic-164
  `RelayUpstreamListenerTest`, and `scripts/test/leios-relay-topology-test.sh`.
- Residual risk: live Fly evidence still must show `:3003` carrying the current producer tip before Leios
  blocks are counted toward the 90%+ adoption target.

### FAD-12 - relay auth certificate has no expiry, revocation, or min-counter policy

**Severity:** Medium. **Status:** Fixed.

Evidence:

- `RelayAuthCert` signs only `DOMAIN || authVKey || counter` and verifies only that signature
  (`RelayAuthCert.java:65-83`).
- `RelayAuth.verify` checks certificate signature and a fresh challenge signature, but no expiry,
  network binding, revocation, or minimum counter (`RelayAuth.java:139-158`).

Impact:

A stolen relay-auth key remains useful until the relay config changes. Old certificates can be replayed
if a newer cert/key is rotated but no minimum counter is enforced. Because preview/preprod currently use
the same cold key, the certificate format also lacks explicit network intent.

Fix:

Version the certificate to include network magic, not-before/not-after slots or wall-clock time,
certificate counter, and optional key id. Relay config should accept a minimum counter and revocation
list. Logs should expose counter/key id on auth success/failure.

### FAD-13 - TxSubmission2 returned bodies are not bound to requested txids/sizes

**Severity:** Medium. **Status:** Fixed.

Evidence:

- `TxSubmission2Server` tracks requested txids and caps counts, but passes each returned tx body to the
  consumer without checking that its computed txid and size match the requested entry
  (`TxSubmission2Server.java:126-151`).

Impact:

This can poison mempool evidence, waste validation work, and let a malicious peer claim one txid and
send a different body. The mempool may reject invalid bodies later, but the protocol consumer should
enforce the request/response binding at the boundary.

Fix:

Preserve requested `(txid,size)` order and verify each returned body before `consumer.receive`. Reject
wrong count, wrong id, wrong size, or wrong era form as protocol violations.

### FAD-14 - 256 MB relay heap can be stressed by egress buffering and public fan-out

**Severity:** Medium. **Status:** Fixed/gated; 256 MB production soak pending.

Evidence:

- Relay Fly config and entrypoints intentionally run a 160 MB heap in 256 MB machines
  (`cloud/relay-fly/entrypoint.sh:137-149`, `cloud/relay-fly/fly.toml:176-183`).
- Bodies are on disk, but `Mux.writeSdu` buffers a whole outbound message before write
  (`Mux.java:570-593`).
- Relay bootstrap capped outbound dialed peers at 10 in this catalogue snapshot because each
  connection costs threads and buffers (`RelayBootstrapDialer.java:84-90` at the time). Post-catalogue
  #147 raised the current default to 20 and made it tunable via `-Dbean.relay.maxDialledPeers`; the
  256 MB fan-out soak remains the production resource gate.

Impact:

The memory budget is carefully tuned for honest traffic, but public BlockFetch fan-out and slow readers
can still multiply buffered messages. OOM restarts during a leader slot erase parked consumers and
reduce adoption.

Fix:

Run adversarial memory soaks with many public peers requesting large ranges, slow consumers, and mixed
preview/preprod traffic. Add egress high-water marks and per-peer outstanding response caps. Consider
512 MB only if the soak proves 256 MB cannot meet adoption SLOs.

Status update:

- Fixed in code by prior mux SDU streaming plus `4b9ed74cf`: BlockFetch batches are capped by body bytes,
  `RelayTxForwarder` has count and byte high-water marks, Fly specs pass explicit tx-buffer byte budgets,
  and `scripts/relay-resource-sample.sh` feeds RSS/HWM evidence into `scripts/forge-adoption-ops-gate.sh`.
- Regression coverage includes over-byte-budget BlockFetch rejection, oversized relay tx drop,
  byte-pressure oldest-first eviction, CLI/spec parsing, and ops-gate pass/fail cases for missing/high
  relay resource evidence.
- Residual risk: the adversarial 256 MB fan-out soak must still run before raising public peer pressure or
  claiming the resource side of 90%+ adoption is production-proven.

### FAD-15 - three co-hosted spinning producers need CPU/GC SLO gating

**Severity:** Medium. **Status:** Operational gate; evidence pending.

Evidence:

- The Darwin wrapper runs preview, preprod, and leios JVMs with `-Xmx3g` each and slot-boundary spinning
  (`ops/darwin-2/bean-node.sh:18-28`, `:43-49`, `:55-62`, `:68-72`).
- `ProducerService` busy-spins to the boundary when enabled (`ProducerService.java:620-640`).

Impact:

The 25 ms spin is justified by forge wake latency, but three co-hosted JVMs can contend for CPU near
slot boundaries, DNS/follow work, GC, and disk. A 90% adoption target needs host-level evidence that
spin, GC, and follow threads do not steal time from led slots.

Fix:

Add per-process CPU, GC pause, load, wake_ms, and slot-leap gates to the forge report. If contention is
seen, pin producers, separate Leios, reduce non-producing workloads, or tune spin windows per network.

### FAD-16 - diffusion tracker still drops early pulls and caps direct-pull detail

**Severity:** Medium. **Status:** Fixed.

Evidence:

- `DiffusionTracker` stashes announces that race before `register`, but `recordPull` returns if the block
  is not registered yet (`DiffusionTracker.java:232-260`).
- Direct pull detail is capped at 10 pull timestamps in the CSV header and row format
  (`DiffusionTracker.java:83-87`, `:256-269`).
- `LoggingChainReader.blockRange` notes block counts but does not call `diffusion.onPull` per block if
  an optimized range path is used in the future (`LoggingChainReader.java:228-235`).

Impact:

The current path likely records normal pulls because `BlockFetchServer` calls `block(point)`, but racing
early pulls and future `blockRange` optimizations can undercount reach. Under-counting is safer than
over-counting, but it can mislead RCA work if a block lands with missing pull detail.

Fix:

Mirror the pending-announce stash for pulls, store aggregate counts even beyond the first 10 timestamps,
and make `blockRange` emit per-block pull events or explicitly deprecate it from diffusion-visible
paths.

### FAD-17 - forge inlines the whole mempool; no block-packing budget

**Severity:** Critical for busy-chain adoption. **Status:** Fixed.

Evidence:

- The live producer body supplier snapshots the entire accepted mempool and returns every raw tx to the
  forge (`ProducerWiring.java:649-656`).
- `ForgeLoop.forgeSlot` assembles a `BlockBody`, computes `bodySize`, signs the header, and appends the
  block, but has no guard against `maxBlockBodySize` or block-level Plutus execution-unit budgets
  (`ForgeLoop.java:354-428`, `:482-487`).
- `ProtocolParams` carries `maxTxSize` and per-tx ex-units, but no `maxBlockBodySize` or
  `maxBlockExUnits` fields (`ProtocolParams.java:40-56`).
- `SnapshotLoader.decodePParamsArray` explicitly skips `maxBlockBodySize` and `maxBlockExUnits`
  (`SnapshotLoader.java:228-267`).
- The default mempool is 4 MiB (`FullNodeMain.java:120-121`), far above the deployed Conway
  `maxBlockBodySize` value represented in served pparams/defaults (`ConwayDefaults.java:52`, `:70`).
- Existing performance notes already call out the same gap and cite a concrete over-stuffing class
  (`lode/research/performance/forge-path.md:201-208`).

Impact:

On a quiet testnet this may be masked by pruning and low transaction volume. On a busy network, or
under deliberate TxSubmission pressure, a led slot can produce a block that is structurally well-signed
but non-adoptable because its body exceeds the block body size or aggregate execution budget. Worse,
the producer drains the captured body on local append, so local telemetry can look like a successful
forge while honest peers reject the block.

Fix:

Add a forge-time block packer that takes the live pparams and produces a prefix/subset satisfying:

- encoded block body size <= `maxBlockBodySize` with a safety margin,
- aggregate redeemer ex-units <= `maxBlockExUnits`,
- per-tx validity, fee, size, and ex-units already enforced by mempool remain preserved,
- deterministic ordering with no starvation for large-but-valid txs,
- explicit `packed_tx_count`, `dropped_for_size`, `dropped_for_exunits`, and `body_size` telemetry.

`ProtocolParams` or a new `BlockPackingLimits` should retain the skipped pparams. A regression should
fill a mempool above `maxBlockBodySize` and assert the forged body stays within the budget.

### FAD-18 - header protocol major is fixed at producer start or manual override

**Severity:** High at hard-fork boundaries. **Status:** Fixed.

Evidence:

- `ProducerWiring.startBlockProducer` chooses `protocolMajor` once from `--protocol-major`, the
  snapshot's enacted pparams, or a devnet default (`ProducerWiring.java:203-235`).
- The same comment documents the limitation: a mid-run hard-fork enactment is not tracked; future work
  is to read the major live per forge and refuse once unsupported (`ProducerWiring.java:211-221`).
- `ForgeLoop` stores that major in a final field and stamps it into every header; it only uses that
  value to choose Conway vs Dijkstra block format (`ForgeLoop.java:203-219`, `:365-427`).
- There is a live refuse gate for enacted majors beyond the highest forgeable era, but it does not
  update the major stamped into headers within the forgeable range (`ProducerWiring.java:372-390`).
- Current ops deliberately pin preview to `--protocol-major 11`; preprod leaves it unset; Leios
  snapshots captured `--protocol-major 11` and no `--leios-produce` (`ops/darwin-2/bean-node.sh:42-49`,
  `:55-62`, `lode/handoff/2026-07-04-forge-provenance-snapshot.md:15-36`).

Impact:

If governance enacts a supported major while the producer keeps running, bean can continue stamping the
old major. If an operator manually pins the wrong major, bean can stamp a signalled/future or stale
major intentionally. Either case can make otherwise fast blocks non-adoptable or make era selection
wrong at the precise boundary where adoption evidence matters most.

Fix:

Resolve the enacted major from live served pparams on every led slot, immediately before block
assembly. Use that live major for both header stamping and era-specific block assembly, unless an
explicit devnet-only override is present. Add startup and per-forge telemetry fields:
`protocol_major_source`, `header_protocol_major`, `enacted_protocol_major`, `era_for_forge`, and
`override_active`. Convert the existing hard-fork refuse gate from "too high only" to:

- refuse if enacted major is not forge-implemented,
- use the enacted major if forge-implemented,
- loudly warn on any manual override that differs from enacted pparams on a public network.

### FAD-19 - snapshot trust is bypassed or warn-only in current producer ops

**Severity:** High security / correctness risk for production; medium for controlled testnets.
**Status:** Fixed/fail-closed.

Evidence:

- `NodeBootstrap.loadSnapshotBundle` calls `MithrilSnapshotVerification.verifyOrWarn` before loading a
  snapshot (`NodeBootstrap.java:55-68`).
- `MithrilSnapshotVerification` skips all checks under `--insecure-snapshot`, and if no manifest is
  found it warns and continues rather than failing closed (`MithrilSnapshotVerification.java:58-78`).
  Missing certificate chain/digests also produce informational warnings rather than a hard failure
  (`MithrilSnapshotVerification.java:113-188`).
- The tracked Darwin preview and preprod producer launchers pass `--insecure-snapshot`
  (`ops/darwin-2/bean-node.sh:42-43`, `:55-56`).
- CLAUDE/ADR guidance says Mithril snapshots are fallback/bootstrap trust and genesis sync is the
  preferred direction, so an unverified snapshot cannot be promoted into a production trust claim.

Impact:

A forged block is only as valid as the ledger state it was built from. A tampered or mismatched
snapshot can poison UTxO, pparams, pool distribution, nonces, or opcert counters. The node may then
forge quickly and diffuse quickly, but honest peers reject because bean is producing on a false local
state. This is also a security issue: a production operator should never have to infer from logs
whether the loaded ledger state was stake-certified and ancillary-signed.

Fix:

For public-network producer mode, make snapshot verification fail closed unless a dev/test explicit
override is present and recorded in the forge provenance. Require:

- ancillary manifest signature verified,
- certificate chain verified to the pinned Mithril genesis vkey,
- beacon binding checked against the loaded snapshot,
- digests root recomputed when the digests file is present, and a deliberate policy decision on whether
  absence is allowed.

Remove `--insecure-snapshot` from Darwin public-network launch scripts once the local snapshot artifacts
include the required manifest/chain files. The forge report should display `snapshot_verified=true/false`
and the certificate/beacon id.

### FAD-20 - snapshot-less producer paths keep relaxed witness-only mempool validation

**Severity:** High for Leios/from-genesis production. **Status:** Fixed/fail-closed.

Evidence:

- `FullNodeMain` always creates the shared mempool as `Mempool.witnessesValid(DEFAULT_MEMPOOL_BYTES)`
  (`FullNodeMain.java:361-364`).
- Snapshot-backed paths upgrade the mempool to full validation only inside
  `if (snapshotStateBytes != null && snapshotUtxo != null && rawUtxo != null)` (`FullNodeMain.java:499-505`).
- Snapshot-less Shelley-genesis paths build a raw/off-heap live UTxO from genesis (`FullNodeMain.java:431-481`)
  and reconcile/persist it, but no matching `mempool.setFullValidation(...)` call appears on that
  path.
- The same mempool is used by inbound N2N TxSubmission and N2C, then snapshot-fed directly into the
  forge (`FullNodeMain.java:837-849`, `ProducerWiring.java:649-656`).
- `Mempool` documents relaxed mode as decode + vkey witness validation only, with no ledger state
  loaded (`Mempool.java:41-52`, `:381-388`).

Impact:

On snapshot-less networks such as magic-164 Leios, a non-Plutus transaction with valid vkey witnesses
but bad inputs, underfee, wrong network, invalid interval, or bad value conservation can be admitted
and later included in a forged block. Honest peers then reject the block. This is exactly the kind of
"forge fast, adopt never" defect that a 90% KPI must eliminate. Plutus txs are refused without full
validation, but key/native-script transactions still need full phase-1 admission before the mempool can
be a forge source.

Fix:

When `snapshotUtxo` is available from a Shelley-genesis/from-genesis path, wire the same
`mempool.setFullValidation(snapshotUtxo.liveView(), pparams, networkId, SlotTime...)` posture used by
snapshot-backed networks. If pparams are not available, run producer mempool in "empty-block only" or
"local trusted tx only" mode until pparams are derived from genesis/governance. Add a regression that a
snapshot-less producer refuses a signed tx spending a nonexistent input before it can be forged.

## Work packages to reach 90%+

### WP1 - correctness/security before speed

1. Implement shared fetched-block verification and wire it into `N2nFollowEngine`, `SwarmBodyFetcher`,
   `WindowedChainReader`, and `LeiosFollowMain`.
2. Fix `BlockFetchServer` contiguous range semantics.
3. Fix `WindowedChainReader` gap/re-anchor semantics.
4. Gate producer upstream mux pre-auth and add admission caps.
5. Close bearers/muxes on keepalive and ingress failure; bound mux CBOR scanner.
6. Add forge-time block packing against `maxBlockBodySize` and `maxBlockExUnits`.
7. Make public-network snapshot verification fail closed in producer mode.
8. Upgrade snapshot-less producer mempools to full validation before they can feed the forge.

### WP2 - adoption controls on the producer

1. Flip one Darwin producer to `--peer-rank tip-delivery`; measure one epoch; then roll forward or
   revert.
2. Recalibrate `--forge-veto` to the tip-delivery signal before any enforce flip.
3. Add led-slot reason telemetry so the 90% denominator is provable.
4. Keep `--follow-pipeline-depth 16`; make depth and peer-rank visible in the forge PDF/report.
5. Resolve the enacted protocol major live at forge time and record the source in metrics.

### WP3 - relay reach and topology

1. Make relay external parked/pull counts a deployment gate.
2. Add deterministic downstreams or cooperating topology if PeerSharing gossip does not produce enough
   external pulls.
3. Keep the producer's opaque relay endpoint model; improve only relay-side swarm/reach.
4. For Leios, add a producer-owned relay mode and a second independent topology path.

### WP4 - KPI and evidence

Create a single per-led-slot adoption ledger:

`network, pool, slot, led, skip_reason, forged_hash, forge_ms, relay_ingress_pull_ms, relay_external_pulls, direct_pulls, adopted_local, adopted_external, final_verdict`.

External adoption should be reconciled against Koios/Kupo/Kleioscan or another independent oracle where
available. Local `ForgeAdoptionTracker` is useful but not sufficient as the final KPI source.

## Immediate next safe move

Do WP1/FAD-01 and WP1/FAD-17 first. FAD-01 makes relay/follow evidence trustworthy; FAD-17 prevents the
producer from signing locally-successful but network-invalid blocks under mempool pressure. The
smallest safe patch set is:

1. shared fetched-block verifier plus unit tests for wrong-body and Dijkstra/Conway happy paths, wired
   before any body is cached or served;
2. a minimal forge block-packer that reads `maxBlockBodySize` from live pparams and leaves
   `maxBlockExUnits` as an explicit TODO only if no Plutus txs are packed.
