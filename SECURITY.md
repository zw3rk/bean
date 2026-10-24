# Security

Checklist from the defensive security audit of `cardano-bean` at `master @ 09a64622c67de188a2a16bdffce2bbdd97058059` across three subsystems: Network (`NET-1`–`NET-16`), Consensus and Chain Storage (`CON-1`–`CON-23`), and Plutus/UPLC and Ledger Phase-1/Phase-2 (`PLT-1`–`PLT-8`).

A confirmed item was checked against the cited source by an independent reader. Every critical and high confirmed item was checked by two readers. Tick a confirmed box only after the fix and both tests are done. Refuted items are closed: do not change the code to match those claims.

## Counts

- Confirmed, closed (Round 1): 47 (NET-1–NET-16, CON-1–CON-23, PLT-1–PLT-8)
- Confirmed, open (Round 2): 9 (PLT2-1, CBOR2-1, CON2-1–CON2-3, NET2-1–NET2-2, STO2-1–STO2-2)
- Disputed: 0
- Refuted: 0
- Severe findings with only one confirming reader: 0
- Unverified after a reader ran: 0
- Held back by the agent budget: 0
- Hunters that failed: 0

## Index

| Id | Status | Severity | Finding | Location |
|---|---|---|---|---|
| NET-1 | confirmed | high | No node-wide mux ingress byte budget — per-bearer 32 MiB × connection cap exceeds the 3 GiB heap | `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:683-696` |
| NET-2 | confirmed | medium | Unbounded `OfferQueue` growth from a hostile Leios upstream | `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosFollow.java:156-203` |
| NET-3 | confirmed | medium | Inbound N2N slot exhaustion by long-parked synced peers | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSyncResponder.java:275-308` |
| NET-4 | confirmed | medium | Unaggregated per-violation log emission | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/ProtocolViolationLog.java:129-131` |
| NET-5 | confirmed | medium | Malformed relay IP in `Relay.decodeOne` crashes the unguarded ledger-peer follow loop | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Relay.java:170-177` |
| NET-6 | confirmed | low | N2C server sets no `servedRole` and no steady-state idle timeout | `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:79,229-274` |
| NET-7 | confirmed | low | LOW-priority egress has no whole-message drain budget | `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:1013-1029` |
| NET-8 | confirmed | low | TxSubmission2 inner items skip the exact-arity check | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2.java:185,205,221` |
| NET-9 | confirmed | low | TxSubmission2 provider silently ends on agency-violating messages | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java:169-181` |
| NET-10 | confirmed | low | ChainSync point hashes from the wire are never length-checked | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSync.java:238-251` |
| NET-11 | confirmed | low | LocalTxSubmission duplicate resubmission pays full decode before idempotency check | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:3122` |
| NET-12 | confirmed | low | LocalTxMonitor linear `HasTx` scan, unthrottled `Acquire` warning, and pre-dispatch `ReplyGetMeasures` allocation | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorServer.java:109-111` |
| NET-13 | confirmed | low | N2C Unix domain socket bind-to-chmod TOCTOU window and pre-bind `deleteIfExists` | `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:137-141` |
| NET-14 | confirmed | low | `CachingDnsResolver` never evicts expired entries | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/CachingDnsResolver.java:47,83` |
| NET-15 | confirmed | low | N2C accept loop busy-spins without backoff on persistent accept failure | `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:196-202` |
| NET-16 | confirmed | low | BlockFetch responder has no per-peer rate or bandwidth limit across repeated batches | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java:48-57,194-250` |
| CON-1 | confirmed | high | Settle race: two-step structural rollback durably settles a non-selected block into ImmutableDb | `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:860-900` |
| CON-2 | confirmed | high | No wall-clock ceiling on header slots — pre-mined future chain wins selection | `consensus/src/main/java/com/zw3rk/bean/consensus/HeaderSlotBound.java:84-113` |
| CON-3 | confirmed | high | Leios junk-vote CPU DoS: full BLS cost per junk vote, no negative cache, dedup off by default | `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:216-321` |
| CON-4 | confirmed | high | Invalid/unverifiable Leios certificates are adopted by default; certified closures fold regardless of verdicts | `node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:963-1016` |
| CON-5 | confirmed | high | Mithril genesis certificate AVK and protocol parameters are unauthenticated — same-epoch link forges the entire chain | `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilCertificateChain.java:53-121` |
| CON-6 | confirmed | medium | Slot monotonicity is owner-gated OFF by default at candidate admission; admitted slot-regressing headers skip the nonce fold | `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:204-211` |
| CON-7 | confirmed | medium | First header off a hash-only anchor carries an unverified `blockNo` into fork-choice clause 1 | `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:195-211` |
| CON-8 | confirmed | medium | `HeaderMonitor` enforces the leadership-σ threshold against a not-yet-settled `mark` | `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:971-1010` |
| CON-9 | confirmed | medium | Mithril boot-time CPU-DoS: no bound on chain length or per-cert lottery work in `verifyChain`/`parseChain` | `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilCertificateChain.java:139-193` |
| CON-10 | confirmed | medium | Mithril STRICT policy without pinned roots is self-authenticating TOFU | `node-app/src/main/java/com/zw3rk/bean/node/NodeBootstrap.java:90-130` |
| CON-11 | confirmed | low | Known-reject headers still pay the full crypto chain in `PeerHeaderValidator` | `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:662-663,715,721-728,754` |
| CON-12 | confirmed | low | CONS-5 counter comparison uses signed `long` arithmetic over Word64 and overflows `m + 1` at `Long.MAX_VALUE` | `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:663` |
| CON-13 | confirmed | low | Multi-epoch empty-epoch gaps iterate boundary transitions per skipped epoch number | `consensus/src/main/java/com/zw3rk/bean/consensus/GenesisVrfReplay.java:322-329` |
| CON-14 | confirmed | low | Producer σ memoizer caches `poolDistributionForEpoch` answers without consulting the settlement frontier | `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:2565-2578` |
| CON-15 | confirmed | low | `settledEpoch` derives the rollback horizon as `3/10 · epochLength`, assuming `epochLength = 10k/f` | `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:1608-1620` |
| CON-16 | confirmed | low | `FromGenesisEpochNonce` idempotency guard is slot-only without a same-slot block-hash check | `node-app/src/main/java/com/zw3rk/bean/node/FromGenesisEpochNonce.java:206-208` |
| CON-17 | confirmed | low | Residual forge-vs-commit TOCTOU after the FOLLOW-5 guard | `node-app/src/main/java/com/zw3rk/bean/node/ChainDbReorgExecutor.java:721-786,845-861` |
| CON-18 | confirmed | low | Tautological `election_id` check in the production arity-5 Leios certificate path | `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosCertVerifier.java:84-94,117-121` |
| CON-19 | confirmed | low | Mithril SSRF DNS-rebinding TOCTOU between `MithrilFetchPolicy.checkUri` and `HttpClient.send` | `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilFetchPolicy.java:76-94` |
| CON-20 | confirmed | low | Mithril ratio-guard multiplication can overflow with an operator override | `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:297-300` |
| CON-21 | confirmed | low | Mithril unbounded archive-body streaming time and 64 MiB per-certificate size cap | `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilAggregatorClient.java:110-113,180-215` |
| CON-22 | confirmed | low | Async settle backlog widens the effective multi-step rollback depth to `k + backlog` | `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:64-69,1202-1207` |
| CON-23 | confirmed | low | Leios dead drift-tolerance code in signer resolution | `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:307-317,350-357` |
| PLT-1 | confirmed | high | Block-level `maxBlockExUnits` not enforced in any default posture | `node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java:2754-2773` |
| PLT-2 | confirmed | medium | Mempool evaluates full CEK phase-2 scripts before phase-1 structural, witness, and UTxO checks | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:6770-6889` |
| PLT-3 | confirmed | medium | Guarded Dijkstra transactions disable `ScriptPurposePlan` enforcement and drop phase-1 redeemer/datum set checks | `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:2837-2846` |
| PLT-4 | confirmed | low | Lone-witness-script fallback can mis-resolve CERT/REWARD/VOTE redeemers | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Phase2Validator.java:1146-1158` |
| PLT-5 | confirmed | low | Quadratic copying per `Constr` field evaluation in the CEK machine | `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:488-496,587-601` |
| PLT-6 | confirmed | low | Unbudgeted and non-`DeepStack` CEK evaluation entry points are `public` | `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:261-299` |
| PLT-7 | confirmed | low | `skipCborValue` casts 64-bit string lengths to `int` without bounds check and tolerates truncated definite containers | `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:879-942` |
| PLT-8 | confirmed | low | `decodeCborByteString` indefinite form accepts missing break and recurses into nested indefinite chunks without a depth guard | `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:397-423` |
| PLT2-1 | confirmed | medium | `ConwayTx.decodeBody` drops `invalid_hereafter >= 2^63` to `OptionalLong.empty()`, bypassing `ForecastHorizon` on Plutus txs and breaking `NativeScript.InvalidHereafter` | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:599,645,794-803` |
| CBOR2-1 | confirmed | low | `TxEnvelope.read` wraps `CborUnderflowException` at the `auxiliary_data` slot into `Malformed(Defect.AUX_NOT_DATA)` | `cbor/src/main/java/com/zw3rk/bean/cbor/TxEnvelope.java:203-211` |
| CON2-1 | confirmed | low | `FromGenesisEpochNonce.nextEpochNonce()` returns an unfrozen or hole-vetoed η to the `--leadership-ical` emitter | `node-app/src/main/java/com/zw3rk/bean/node/FromGenesisEpochNonce.java:690-692` |
| CON2-2 | confirmed | low | `LeiosProducerService.demoClosureCountedSlots` and `selfForgedAnnounceSlots` grow without bound over process lifetime | `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java:585,592,2218` |
| CON2-3 | confirmed | low | `LeiosProducerStore.ebs` retains every forged Endorser Block and its cloned transaction bodies without eviction | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosProducerStore.java:64,91-106` |
| NET2-1 | confirmed | low | `PeerSharingDiscovery.recordFailure` is never wired in production, causing the discovery pool to saturate at `maxPool` and halt new peer discovery | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/PeerSharingDiscovery.java:95,129,182-186` |
| NET2-2 | confirmed | low | `MultiPeerFollower.failOpenOrBan` unbans earlier rejectors on any 3-peer agreement without requiring a trusted seed | `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java:4606-4659` |
| STO2-1 | confirmed | low | `MithrilArchive.extractTarZst` does not charge tar/PAX header metadata bytes against `ExtractLimits` and retains all entry names in heap | `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:131-175` |
| STO2-2 | confirmed | low | `MithrilCdnClient.fetch` uses the 16 GiB default `maxEntryBytes` limit before calling `Files.readAllBytes` | `node-app/src/main/java/com/zw3rk/bean/node/mithril/history/MithrilCdnClient.java:73-75,111-115,184` |

## Confirmed

- [x] **NET-1. [high] [security] No node-wide mux ingress byte budget — per-bearer 32 MiB × connection cap exceeds the 3 GiB heap**
  - Status: Confirmed
  - Shard: `network-mux`
  - Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:683-696`
  - Symbol: `ingressLoop`
  - Confirming reads: 2
  - Failure: `Mux` bounds unread reassembly bytes only per bearer (`DEFAULT_MAX_INGRESS_BUFFERED_BYTES = 32L << 20`, 32 MiB at `Mux.java:134`, enforced in `ingressLoop` at `:683-696` via `bufferedIngressBytes()` over that mux's own `channels.values()`), with no process-wide ingress byte budget across active connections. `RelayServer` admits up to `MAX_CONNECTIONS = 256` inbound peers (`RelayServer.java:156`) — or `Math.max(256, poolCount * 32)` when scaled (`FullNodeMain.java:533-534`) — at `MAX_CONNECTIONS_PER_IP = 32` per IPv4 or IPv6 `/64` (`RelayServer.java:165,1803`), waived in `--inbound-forwarded` mode when `-Dcardano.bean.relay.proxyPerIpCap` is not enabled (`:1782-1797`), while `FullNodeMain` never wires `RelayServer.setEffectiveMaxConnections` / `shedExcess`.
  - Impact: Two to eight remote source IPs (or a single source IP behind a trusted forwarder) can park `256 × 32 MiB = 8 GiB` (or `640 × 32 MiB = 20 GiB` at 20 pools) of incomplete CBOR reassembly buffers while trickling 1 SDU per 300 s window to defeat `STEADY_READ_TIMEOUT_MS` (`RelayServer.java:1444`), crashing a `-Xmx3g` node with `OutOfMemoryError`.
  - Hunter evidence: The only aggregate reassembly bound is per bearer (`DEFAULT_MAX_INGRESS_BUFFERED_BYTES = 32L << 20` at `Mux.java:134`, checked at `Mux.java:683-696`). With `MAX_CONNECTIONS = 256` (`RelayServer.java:156`) or `poolCount × 32` (`FullNodeMain.java:533-534`) and no RSS governor wired in `FullNodeMain`, worst-case parked ingress is 8–20 GiB against a 3 GiB heap.
  - Verifier `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:683-696`: `Mux.DEFAULT_MAX_INGRESS_BUFFERED_BYTES` is `32L << 20` (`Mux.java:134`), stored into the per-instance field `maxIngressBufferedBytes` (`:192,226`) and checked in `ingressLoop()` (`:683-696`) against `bufferedIngressBytes()` (`:649-656`), which sums `ch.bufferedBytes()` across only `this.channels.values()`. There is no static or shared counter across `Mux` instances. `RelayServer` sets `MAX_CONNECTIONS = 256` (`RelayServer.java:156`) and `MAX_CONNECTIONS_PER_IP = 32` (`:165`, IPv6 `/64` prefix in `perIpKey` at `:1800-1823`, bypassed when `trustedForwarders != null && !enforceProxiedPerIpCap` at `:1782-1797`) and constructs each inbound bearer with `new Mux(bearer)` (`:1357`) and `STEADY_READ_TIMEOUT_MS = 300_000` (`:179,1444`). `FullNodeMain.java:533-534` scales the relay limit to `RelayServer.maxConnectionsForPools(config.leiosPoolCount())` and never calls `setEffectiveMaxConnections` (`RelayServer.java:1239`), which is only called from `InboundN2nListener.java:829`.
  - Reason: Because each bearer independently allows up to 32 MiB of parked incomplete CBOR frames across its protocol channels (sum of N2N responder caps is `462_000 + 2_097_152 + 721_128 + 65_536 + 5_760 + 2 * 16_777_216` > 32 MiB, `MuxChannel.java:71-81`) and no cross-bearer memory cap or active RSS shedding is wired in `FullNodeMain`, a small number of remote peers can exhaust a 3 GiB heap.
  - Second reader `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/relay/RelayServer.java:156-179,1239-1255,1357-1444,1782-1823`: Confirmed in `Mux.java:134,649-656,683-696`, `RelayServer.java:156,165,179,1239-1255,1357,1444,1782-1823`, and `FullNodeMain.java:527-552`. Each accepted N2N connection gets its own `Mux` with the 32 MiB per-bearer budget, kept alive by any SDU arriving within the 30 s per-SDU deadline (`Mux.java:149,759-782`) and 300 s socket read timeout (`RelayServer.java:179,1444`). `FullNodeMain` instantiates `RelayServer` directly without the `InboundN2nListener` memory governor (`InboundN2nListener.java:822-834`).
  - Reason: Multiplying the 32 MiB per-bearer cap by 256 (or `32 * poolCount`) concurrent inbound connections exceeds the 3 GiB heap before any per-bearer limit trips.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-2. [medium] [security] Unbounded `OfferQueue` growth from a hostile Leios upstream**
  - Status: Confirmed
  - Shard: `node-leios`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosFollow.java:156-203`
  - Symbol: `OfferQueue`
  - Confirming reads: 2
  - Failure: `LeiosFollow.OfferQueue` stores announced endorsement-block offers in an unbounded `HashMap<String, Offer> byHash = new HashMap<>()` (`LeiosFollow.java:157`) with no entry cap, byte budget, or eviction policy. Both `LeiosAnnounceClient` (`:81`) and the credit-regranting `LeiosBlockNotifyClient` callback (`:92-103`) insert distinct offers via `offers.offer(...)` at wire speed while `fetchLoop` (`:114-149`) drains only one EB per `LeiosFetchClient.fetchEb` round-trip.
  - Impact: On the single-peer CIP-0164 Leios follow path (`FullNodeMain.shouldOpenCipLeios`, `FullNodeMain.java:1287-1289`), a single remote peer announcing distinct 32-byte EB hashes faster than fetch RTT grows `OfferQueue.byHash` without bound until the node runs out of heap.
  - Hunter evidence: `OfferQueue.byHash` (`LeiosFollow.java:156-203`) is an unbounded `HashMap<String,Offer>` fed at line rate by `LeiosAnnounce` (`:81`) and credit-regranting `LeiosBlockNotify` (`:92-103`), while `fetchLoop` drains one EB per fetch RTT.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosFollow.java:78-149,156-203`: `OfferQueue` (`LeiosFollow.java:156-203`) backs `offer(byte[] ebHash, long slot)` (`:165-177`) with `private final Map<String, Offer> byHash = new HashMap<>()` (`:157`). `LeiosBlockNotifyClient` is constructed with `initialCredit` (`:92-103`) and immediately re-grants credit after each notification batch, allowing an upstream peer to stream unlimited `Offer` entries into `byHash` while `fetchLoop` (`:114-149`) blocks on `fetchClient.fetchEb(offer.ebHash())` one item at a time.
  - Reason: Because `LeiosBlockNotifyClient` continuously replenishes notification credit and `OfferQueue.byHash` has no maximum size or eviction, a single upstream Leios peer can force unbounded heap growth.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-3. [medium] [security] Inbound N2N slot exhaustion by long-parked synced peers**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSyncResponder.java:275-308`
  - Symbol: `awaitNextHeader`
  - Confirming reads: 2
  - Failure: `RelayServer` limits inbound N2N connections to `MAX_CONNECTIONS = 256` globally and `MAX_CONNECTIONS_PER_IP = 32` per IPv4 or IPv6 `/64` (`RelayServer.java:156,165`), and once an inbound peer catches up to the local tip, `ChainSyncResponder.awaitNextHeader` (`ChainSyncResponder.java:275-308`) parks indefinitely on `chain.awaitChange(knownChangeSeq, 1_000L)` while ` mux.isOpen()`. Periodic client `KeepAlive` messages reset `STEADY_READ_TIMEOUT_MS = 300_000` (`RelayServer.java:179,1444`), and there is no inbound connection aging, idle-at-tip quota, or LRU eviction when the connection semaphore is full.
  - Impact: Eight distinct source IPs (32 connections each, or one source IP behind a trusted forwarder when `proxyPerIpCap` is not in enforce mode) can hold all 256 inbound relay slots indefinitely, eclipsing legitimate downstream peers from connecting.
  - Hunter evidence: `ChainSyncResponder.awaitNextHeader` (`ChainSyncResponder.java:275-308`) parks at tip with a 1 s liveness recheck while the peer's own keepalives satisfy the 300 s `SO_TIMEOUT`, allowing ~8 source IPs to hold all 256 inbound slots in `RelayServer` forever.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSyncResponder.java:275-308`: In `ChainSyncResponder.awaitNextHeader` (`:275-308`), when `chain.nextHeader(cursor)` returns `null`, the responder sends `MsgAwaitReply` once (`:282`) and loops on `chain.awaitChange(knownChangeSeq, 1_000L)` (`:287-307`) for as long as `mux.isOpen()` is true. In `RelayServer.java:156,165,179,1444,1738-1748`, `connectionSlots` is a fixed semaphore of `maxConnections` (default 256) with `maxConnectionsPerIp = 32` and no eviction of long-lived connections when `connectionSlots.tryAcquire()` fails.
  - Reason: Because synced inbound peers answering KeepAlive never trip the socket read timeout and `RelayServer` never preempts old connections when `connectionSlots` is full, 8 `/32` or `/64` prefixes can permanently exhaust all 256 inbound slots.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-4. [medium] [security] Unaggregated per-violation log emission**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/ProtocolViolationLog.java:129-131`
  - Symbol: `Shared.INSTANCE`
  - Confirming reads: 2
  - Failure: While pre-handshake connection refusals in `RelayServer` are rate-limited and aggregated per source via `noteRefusal` (`RelayServer.java:1857-1910`), post-handshake mini-protocol violations routed through `Responders.endOnViolation` (`Responders.java:63-88`) into `ProtocolViolationLog.Shared.INSTANCE` (`ProtocolViolationLog.java:129-131`) call `LOG.warning(entry.formatLine())` on every violation with no token bucket, per-peer suppression, or periodic summary aggregation.
  - Impact: A remote peer repeatedly handshaking and sending a 1-byte malformed mini-protocol frame triggers an unthrottled `WARNING` log line on every connection cycle, enabling remote log/disk flooding and I/O degradation.
  - Hunter evidence: `ProtocolViolationLog.java:129-131` emits one full `WARNING` line per post-handshake violation via `Responders.endOnViolation`, with no aggregation or rate limit across reconnect cycles.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/ProtocolViolationLog.java:118-133`: `ProtocolViolationLog.Shared.INSTANCE` (`ProtocolViolationLog.java:129-131`) is `entry -> LOG.warning(entry.formatLine())`, and `ProtocolViolationLog.record` (`:138-159`) invokes `sink.accept(entry)` unconditionally. Every N2N responder (`ChainSyncResponder.java:163-168`, `BlockFetchServer.java:155-160`, `KeepAliveServer.java:92-97`, `PeerSharingServer.java:108-113`) routes `ProtocolException` and `CborException` to `Responders.endOnViolation` (`Responders.java:63-88`), which always calls `ProtocolViolationLog.record`.
  - Reason: Unlike pre-handshake refusals (`RelayServer.java:1857-1910`), post-handshake protocol violations have no rate limit or per-source aggregation, so rapid connect-handshake-violate loops produce unbounded `WARNING` log output.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-5. [medium] [security] Malformed relay IP in `Relay.decodeOne` crashes the unguarded ledger-peer follow loop**
  - Status: Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Relay.java:170-177`
  - Symbol: `readOptBytes`
  - Confirming reads: 2
  - Failure: `Relay.decodeOne` (`Relay.java:119-132`) decodes `single_host_addr` `ipv4` and `ipv6` fields through `readOptBytes` (`:170-177`), which calls `r.readBytes()` without enforcing the CDDL `.size 4` / `.size 16` constraints documented at `Relay.java:33`, and `Relay.SingleHostAddr` (`:55-68`) does not validate array length in its constructor. While live block/tx decoding in `ConwayTx.decodeRelay` (`ConwayTx.java:1205,1650-1651`) checks 4/16-byte lengths before `StakeDelegationCerts.fromTxBody` runs, `SnapshotLoader.stakePoolStateRelays` (`SnapshotLoader.java:1253`) and `SnapshotLoader.readFutureStakePool` (`:1463`) call `Relay.decodeOne` directly. If a non-4/16-byte relay IP enters `LedgerState`, `LedgerPeerSource.peerAddress` (`LedgerPeerSource.java:115-122`) throws `IllegalStateException("relay IP is not 4 or 16 bytes")`, which is uncaught in `PeerSelectionStage.java:179` (`supplier.get()` during boot seeding) and `MultiPeerFollower.java:2161` (`peerSupplier.get()` inside the reconcile loop).
  - Impact: A malformed relay IP loaded via `Relay.decodeOne` (such as from a snapshot or any caller of `Relay.decodeList`/`Relay.decodeOne`) deterministically throws an uncaught `IllegalStateException` that aborts initial peer seeding (`PeerSelectionStage.java:179`) and kills the `MultiPeerFollower` reconcile/follow loop (`MultiPeerFollower.java:2161`).
  - Hunter evidence: `Relay.java:170-177` omits `.size 4`/`.size 16` enforcement in `readOptBytes`, while `LedgerPeerSource.java:115-122` throws `IllegalStateException("relay IP is not 4 or 16 bytes")` and `PeerSelectionStage.java:142-179` / `MultiPeerFollower.java:2161` invoke `peerSupplier.get()` without a catch guard.
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Relay.java:119-132,170-177`: `Relay.decodeOne` (`Relay.java:119-132`) reads `byte[] ipv4 = readOptBytes(r)` (`:124`) and `byte[] ipv6 = readOptBytes(r)` (`:125`), where `readOptBytes` (`:170-177`) returns `r.readBytes()` with no length check (unlike `ConwayTx.decodeRelay` at `ConwayTx.java:1205,1650-1651`). `SnapshotLoader.java:1253,1463` calls `Relay.decodeOne` directly when loading `mark`/`set`/`go` and future pool parameters. Downstream, `LedgerPeerSource.peerAddress` (`LedgerPeerSource.java:115-122`) throws `new IllegalStateException("relay IP is not 4 or 16 bytes: " + ip.length)`, which propagates through `GovernorPeerProvider.governorPeers` (`GovernorPeerProvider.java:113`) into unguarded `supplier.get()` at `PeerSelectionStage.java:179` and unguarded `peerSupplier.get()` at `MultiPeerFollower.java:2161`.
  - Reason: `Relay.decodeOne` and `Relay.SingleHostAddr` permit arbitrary-length `ipv4`/`ipv6` byte arrays that `LedgerPeerSource.peerAddress` rejects with an unchecked `IllegalStateException`, and neither `PeerSelectionStage` nor `MultiPeerFollower` guards `peerSupplier.get()`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-6. [low] [security] N2C server sets no `servedRole` and no steady-state idle timeout**
  - Status: Confirmed
  - Shard: `node-localclient`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:79,229-274`
  - Symbol: `serve`
  - Confirming reads: 2
  - Failure: `NodeToClientServer.serve` constructs `new Mux(SocketBearer.fromChannel(ch), Mux.N2C_PROTOCOLS)` (`NodeToClientServer.java:234-235`) without calling `mux.servedRole(Mux.ServedRole.RESPONDER)` (unlike `RelayServer.java:1359`), and cancels the 10 s handshake watchdog at `:270-274` without arming any steady-state idle timeout (`SocketChannel` streams do not honor `SO_TIMEOUT`, noted at `:85`). A local client can send M=1 initiator-direction SDUs into unread initiator channels up to the 32 MiB per-bearer cap (`Mux.java:134`) or sit silent forever while holding one of `MAX_CONNECTIONS = 64` slots (`:79`).
  - Impact: Local processes with access to the `0600` N2C Unix socket can permanently occupy all 64 local-client slots and park up to `64 × 32 MiB = 2 GiB` of unread initiator-channel buffers, starving `cardano-cli` and other local tools.
  - Hunter evidence: `NodeToClientServer.java:79,229-274` never calls `mux.servedRole(Mux.ServedRole.RESPONDER)` and has no post-handshake read/idle timeout across its 64 connection slots.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:79-88,229-274`: At `NodeToClientServer.java:234-235`, `Mux` is created with `Mux.N2C_PROTOCOLS` but `mux.servedRole(...)` remains `ServedRole.BOTH` (`Mux.java:193`), so `ingressLoop` (`Mux.java:797-815`) accepts frames with `header.isFromInitiator() == true` and buffers them in nobody-reads `fromInitiator=true` channels up to 32 MiB per connection. Once `handshakeTimer.cancel(false)` runs at `:270`, no steady-state timeout exists on the `SocketChannel` bearer.
  - Reason: Omitting `servedRole(ServedRole.RESPONDER)` and post-handshake idle eviction on N2C bearers lets local socket clients hold all 64 slots and buffer up to 2 GiB in unread channels.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-7. [low] [security] LOW-priority egress has no whole-message drain budget**
  - Status: Confirmed
  - Shard: `network-mux`
  - Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:1013-1029`
  - Symbol: `writeChunksYielding`
  - Confirming reads: 2
  - Failure: While `writeChunksAtomic` (`Mux.java:967-1005`, used for `EgressPriority.HIGH`) enforces a whole-message drain deadline `totalBudgetMillis = writeTimeoutMillis + (chunks * perChunkShare)` (`:973-975`), `writeChunksYielding` (`:1013-1029`, used for `EgressPriority.LOW`) only arms the per-chunk 60 s watchdog inside `writeOneChunk` (`:1032-1042`). A slow-reading peer that drains each 12,288-byte SDU chunk (`MAX_SDU_PAYLOAD = 12_288`, `:122`) just under 60 s can stretch a multi-megabyte LOW-priority reply across `60 s × chunkCount` without tripping a timeout.
  - Impact: A remote peer can pin the responder virtual thread and the already-allocated outbound message buffer for a large `TxSubmission2` `ReplyTxs` or Leios closure reply for tens of minutes per connection.
  - Hunter evidence: `Mux.java:1013-1029` (`writeChunksYielding`) omits the whole-message drain deadline present in `writeChunksAtomic` (`:967-1005`), arming only the per-chunk 60 s write watchdog.
  - Verifier `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:967-1042`: `writeChunksAtomic` (`Mux.java:967-1005`) computes `deadlineNanos` over the entire message and throws `SocketTimeoutException("mux HIGH message drain exceeded " + totalBudgetMillis + " ms")` (`:986-991`), whereas `writeChunksYielding` (`:1013-1029`) loops over `MAX_SDU_PAYLOAD` chunks calling `writeOneChunk` (`:1032-1042`) with a fresh `writeTimeoutMillis` (default 60,000 ms, `:143`) per chunk and no cumulative message deadline.
  - Reason: Because each 12 KiB chunk gets its own full 60 s write budget in `writeChunksYielding`, a TCP window-dribbling peer can hold a LOW-priority responder thread and payload buffer for ~60 s per chunk.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-8. [low] [security] TxSubmission2 inner items skip the exact-arity check**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2.java:185,205,221`
  - Symbol: `decode`
  - Confirming reads: 2
  - Failure: In `TxSubmission2.decode` (`TxSubmission2.java:162-223`), three inner CBOR array decodes call `rr.readArrayHeader()` and discard the returned arity instead of requiring `== 2`: `ReplyTxIds` `[txId, size]` entries at `:185`, `ReplyTxs` `[era, txBytes]` entries at `:205` (`EraTaggedTx`), and era-tagged `txId` `[eraTag, hash32]` pairs in `readTxId` at `:221`.
  - Impact: An inner item with arity `< 2` or `> 2` is not rejected at its array header, causing subsequent bytes in the same bounded `TxSubmission2` frame to be misparsed as adjacent fields or items before failing or mis-decoding within the 721,128-byte channel cap.
  - Hunter evidence: `TxSubmission2.java:185,205,221` calls `rr.readArrayHeader()` and ignores the return value when decoding `ReplyTxIds` entries, `ReplyTxs` era-tagged txs, and era-tagged `txId`s.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2.java:180-228`: Line 185 (`rr.readArrayHeader(); // [txId, size]`), line 205 (`rr.readArrayHeader(); // [era, tag24(txBytes)]`), and line 221 (`rr.readArrayHeader(); // [eraTag, hash32]`) all discard the return value of `readArrayHeader()` without checking `arity == 2`, unlike outer message decoding (`:164`) and other mini-protocol codecs (`KeepAlive.java:61-64`).
  - Reason: Discarding `readArrayHeader()` at lines 185, 205, and 221 violates the CDDL 2-tuple grammar for `TxIdAndSize`, era-tagged transactions, and era-tagged txids.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-9. [low] [security] TxSubmission2 provider silently ends on agency-violating messages**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java:169-181`
  - Symbol: `run`
  - Confirming reads: 2
  - Failure: In `TxSubmission2Client.run` (`TxSubmission2Client.java:137-189`), after sending `Init`, the provider loop receives via `TxSubmission2.decode` (`:167`, not `decodeServerAgency`) and handles `Init`, `ReplyTxIds`, `ReplyTxs`, and `Done` in the same branch (`:177-180`) by quietly executing `return;`, without throwing `ProtocolException` or recording a violation in `ProtocolViolationLog`.
  - Impact: A remote peer acting as `TxSubmission2` consumer can send agency-violating `Init`, `ReplyTxIds`, or `ReplyTxs` messages to terminate transaction diffusion from our node without being logged or penalized as a protocol violator.
  - Hunter evidence: `TxSubmission2Client.java:169-181` treats `Init`, `ReplyTxIds`, `ReplyTxs`, and `Done` identically as a clean `return` with no `ProtocolException` or `ProtocolViolationLog` attribution.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java:165-185`: `TxSubmission2Client.run` decodes incoming messages with `TxSubmission2.decode(channel.receive())` (`:167`) rather than `TxSubmission2.decodeServerAgency` (`TxSubmission2.java:136-148`) and switches on `msg` (`:169-181`), where `case TxSubmission2.Init _, TxSubmission2.ReplyTxIds _, TxSubmission2.ReplyTxs _, TxSubmission2.Done _ -> { return; }` exits cleanly without throwing `ProtocolException`.
  - Reason: Treating client-agency messages (`Init`, `ReplyTxIds`, `ReplyTxs`) received by the provider as a normal `Done` exit suppresses protocol-violation detection and peer attribution.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-10. [low] [security] ChainSync point hashes from the wire are never length-checked**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSync.java:238-251`
  - Symbol: `readPoint`
  - Confirming reads: 2
  - Failure: `ChainSync.readPoint` (`ChainSync.java:238-251`) decodes a non-origin point as `new Point(slot, r.readBytes())` (`:249-250`) without checking that the block header hash is 32 bytes (or 28/32 bytes if era-specific), and `Point`'s compact constructor (`Point.java:33-38`) only normalizes `null` to `new byte[0]`.
  - Impact: Peers can send arbitrary-length byte strings (from 0 bytes up to the 462,000-byte `ChainSync` frame cap) as point hashes in `FindIntersect`, `RollBackward`, and `IntersectFound` instead of being rejected at the codec boundary.
  - Hunter evidence: `ChainSync.java:238-251` (`readPoint`) and `Point.java:33-38` accept any byte-string length as a point hash, unlike `TxSubmission2.readTxId` (`TxSubmission2.java:225-228`) which enforces 32 bytes.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSync.java:238-251`: In `ChainSync.readPoint` (`:238-251`), when `len == 2` (`:245`), `byte[] hash = r.readBytes()` (`:249`) is passed directly to `new Point(slot, hash)` (`:250`) with no check that `hash.length == 32`, and `Point.java:33-38` performs no length validation.
  - Reason: Any byte string that fits in the `ChainSync` mux frame is accepted as a block hash by `ChainSync.readPoint`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-11. [low] [security] LocalTxSubmission duplicate resubmission pays full decode before idempotency check**
  - Status: Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:3122`
  - Symbol: `admitInternal`
  - Confirming reads: 2
  - Failure: On the N2C `LocalTxSubmission` path (`MempoolTxSink.submit` -> `Mempool.admitWithReason` -> `Mempool.admitInternal`, `Mempool.java:3013-3129`), `admitInternal` runs `Tx.decode(rawTx, ...)` (`:3025-3027`) and `Witnessing.preverify` (`:3054-3081`, when `preverifyVoices` is enabled) before checking `hasTx(tx.txId())` at `:3122`.
  - Impact: A local N2C client resubmitting the same up-to-1 MiB transaction in a tight loop forces repeated full CBOR transaction decoding (and optional witness pre-verification) on every message without a rate limit before hitting the duplicate `txId` short-circuit.
  - Hunter evidence: `Mempool.java:3122` checks `hasTx(tx.txId())` only after `Tx.decode` at `:3025`, so duplicate local submissions pay full decode CPU per message.
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:3013-3129`: In `Mempool.admitInternal` (`Mempool.java:3013-3129`), after the `maxTxSize` byte-length check (`:3016-3022`), the method immediately decodes the full transaction via `Tx.decode` (`:3025-3027`) and only checks `if (hasTx(tx.txId()))` at `:3122` after acquiring the monitor at `:3105`.
  - Reason: Because the transaction ID is derived during `Tx.decode` and no raw-payload hash cache or N2C submission rate limit precedes `Tx.decode`, duplicate local submissions pay full decode cost on every call.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-12. [low] [security] LocalTxMonitor linear `HasTx` scan, unthrottled `Acquire` warning, and pre-dispatch `ReplyGetMeasures` allocation**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorServer.java:109-111`
  - Symbol: `contains`
  - Confirming reads: 2
  - Failure: Three per-message costs exist on the N2C `LocalTxMonitor` path: (1) `LocalTxMonitorServer.contains` (`LocalTxMonitorServer.java:109-111`) scans `current.txs()` linearly with `Arrays.equals(tx.txId(), txId)` on every `MsgHasTx`; (2) `MempoolTxMonitor.snapshot` (`MempoolTxMonitor.java:78-84`) logs an unthrottled `LOG.log(Level.WARNING, ...)` on every `MsgAcquire`/`MsgAwaitAcquire` if `entriesSnapshot` throws; and (3) `LocalTxMonitorServer.serve` (`LocalTxMonitorServer.java:60,83`) calls `LocalTxMonitor.decode(channel.receive())`, where `case 12` (`LocalTxMonitor.java:173-185`) allocates an unbounded `ArrayList<Measure>` from a client-sent `MsgReplyGetMeasures` frame (up to the 16 MiB N2C mux cap) before the server's `switch` rejects `ReplyGetMeasures` in its `default` branch.
  - Impact: A local client on the `0600` N2C socket can trigger O(n) mempool scans per `MsgHasTx`, ~8× temporary heap amplification (up to ~128 MiB per 16 MiB frame) via client-sent tag-12 frames before agency rejection, or unthrottled warning logs on snapshot failure.
  - Hunter evidence: `LocalTxMonitorServer.java:109-111` performs an O(n) linear `Arrays.equals` scan per `HasTx`, `MempoolTxMonitor.java:78-84` logs an unthrottled `WARNING` on `Acquire` errors, and `LocalTxMonitor.java:173-185` decodes an unbounded `ArrayList<Measure>` on case 12 before dispatch rejects it.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorServer.java:58-115`: Confirmed across `LocalTxMonitorServer.java:60,83,109-111`, `LocalTxMonitor.java:173-185`, and `MempoolTxMonitor.java:78-84`. `LocalTxMonitorServer.contains` (`:109-111`) iterates `for ( TxEntry tx : current.txs())` calling `Arrays.equals(tx.txId(), txId)`; `LocalTxMonitor.decode` (`:134-189`) has no `decodeClientAgency` split and decodes server-agency `case 12` (`ReplyGetMeasures`, `:173-185`) into `new ArrayList<>()` of `Measure` records before `LocalTxMonitorServer.serve` rejects it at `:69-70` or `:102-104`; and `MempoolTxMonitor.snapshot` (`:78-84`) logs a `WARNING` on every `RuntimeException`.
  - Reason: Decoding server-agency `ReplyGetMeasures` before checking client agency lets a local client force `ArrayList<Measure>` allocation up to the 16 MiB N2C channel cap, while `contains` does a linear scan of the snapshot list.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-13. [low] [security] N2C Unix domain socket bind-to-chmod TOCTOU window and pre-bind `deleteIfExists`**
  - Status: Confirmed
  - Shard: `node-localclient`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:137-141`
  - Symbol: `NodeToClientServer`
  - Confirming reads: 2
  - Failure: `NodeToClientServer`'s constructor (`NodeToClientServer.java:135-156`) calls `Files.deleteIfExists(socketPath)` (`:137`), binds the `ServerSocketChannel` at `socketPath` (`:139`) with the process default umask permissions, and only restricts permissions to `rw-------` (`0600`) afterward in `Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------"))` (`:141`).
  - Impact: If `socketPath` is configured inside a directory writable or traversable by other local users, a brief race window exists between `bind` (`:139`) and `setPosixFilePermissions` (`:141`) where the socket has default umask permissions, and `Files.deleteIfExists(socketPath)` unlinks whatever regular file or symlink was at `socketPath`.
  - Hunter evidence: `NodeToClientServer.java:137-141` runs `Files.deleteIfExists(socketPath)` -> `server.bind(...)` -> `Files.setPosixFilePermissions(..., "rw-------")`, leaving a brief umask window between `bind` and `chmod` and unlinking any existing file at `socketPath`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:135-156`: Lines 137–141 execute `Files.deleteIfExists(socketPath)`, `this.server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)`, `this.server.bind(UnixDomainSocketAddress.of(socketPath))`, and then `Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------"))` in a `try` block that closes and deletes the socket if `setPosixFilePermissions` fails (`:142-151`).
  - Reason: Because Java NIO's `ServerSocketChannel.bind` creates the Unix socket inode using the process umask before `setPosixFilePermissions` runs, the socket is briefly accessible under default umask permissions unless placed in a `0700` parent directory.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-14. [low] [security] `CachingDnsResolver` never evicts expired entries**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/CachingDnsResolver.java:47,83`
  - Symbol: `resolve`
  - Confirming reads: 2
  - Failure: `CachingDnsResolver` stores DNS lookup results in an unbounded `ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>()` (`CachingDnsResolver.java:47`). When `resolve(String host)` (`:64-85`) misses or sees `now >= cached.expiresAtNanos` (`:67`), it inserts or overwrites the key via `cache.put(host, new CacheEntry(resolved, now + ttlNanos))` (`:83`), but never removes expired keys that are not queried again and enforces no maximum map size.
  - Impact: Over long uptimes, historical on-chain relay DNS names that are no longer queried remain in `CachingDnsResolver.cache` indefinitely, causing slow, monotonically growing heap retention proportional to unique historical relay hostnames.
  - Hunter evidence: `CachingDnsResolver.java:47,83` uses an unbounded `ConcurrentHashMap` whose expired entries are only overwritten on re-lookup and never evicted.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/CachingDnsResolver.java:45-90`: `cache` (`:47`) is a `ConcurrentHashMap<String, CacheEntry>` with only `get` (`:66`), `put` (`:83`), and `clear` (`:88`). There is no size bound or sweep of expired `CacheEntry` records.
  - Reason: Any hostname resolved once stays in `cache` for the lifetime of the `CachingDnsResolver` instance unless `clear()` is called.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-15. [low] [security] N2C accept loop busy-spins without backoff on persistent accept failure**
  - Status: Confirmed
  - Shard: `node-localclient`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:196-202`
  - Symbol: `acceptLoop`
  - Confirming reads: 2
  - Failure: In `NodeToClientServer.acceptLoop` (`NodeToClientServer.java:191-227`), when `server.accept()` throws an `IOException` while `running` is still true (for example `EMFILE` / `ENFILE` descriptor exhaustion), the `catch (IOException e)` block (`:196-202`) logs `LOG.log(Level.FINE, "N2C accept failed", e)` and immediately executes `continue;` with no sleep or backoff (unlike `RelayServer.java:1320-1328`, which sleeps 100 ms on accept failure).
  - Impact: Under persistent `accept()` failure conditions such as file-descriptor exhaustion, the N2C accept virtual thread spins at 100% of a carrier core in a tight `accept()` -> `IOException` loop until descriptors recover or the server stops.
  - Hunter evidence: `NodeToClientServer.java:196-202` catches `IOException` from `server.accept()`, logs at `FINE`, and immediately `continue`s without any sleep backoff.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:191-204`: In `acceptLoop()` (`:191-204`), `catch (IOException e)` checks `if (!running) { break; }`, logs at `Level.FINE` (`:200`), and executes `continue;` (`:201`) with no `Thread.sleep` backoff.
  - Reason: A non-closing `IOException` on `server.accept()` immediately re-enters `server.accept()` on the next loop iteration without yielding or sleeping.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET-16. [low] [security] BlockFetch responder has no per-peer rate or bandwidth limit across repeated batches**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java:48-57,194-250`
  - Symbol: `serveRange`
  - Confirming reads: 2
  - Failure: `BlockFetchServer` bounds each single `MsgRequestRange` batch to `DEFAULT_MAX_BATCH_BLOCKS = 4_096` blocks (`BlockFetchServer.java:48`) and `DEFAULT_MAX_BATCH_BYTES = 8L * 1024 * 1024` (8 MiB, `:57`), verified via a header-only preflight walk (`:194-250`), but enforces no per-peer or global outbound byte rate limit across back-to-back `RequestRange` requests on the same connection.
  - Impact: An unauthenticated inbound N2N peer can repeatedly send ~70-byte `MsgRequestRange` frames in a loop to elicit 8 MiB block-batch responses and disk reads at full line rate across up to 256 inbound connections.
  - Hunter evidence: `BlockFetchServer.java:48-57,194-250` caps individual batches at 4,096 blocks / 8 MiB with a preflight header walk, but imposes no per-peer rate or bandwidth limit across consecutive `RequestRange` requests.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java:48-57,125-162,194-250`: `BlockFetchServer.run` (`:125-162`) loops on `channel.receive()` and calls `serveRange(req, channel)` (`:148`) immediately after each `BatchDone` is sent (`:249`), with no per-peer token bucket or inter-batch throttle.
  - Reason: Bounding each batch to 8 MiB prevents single-request memory spikes, but back-to-back requests allow continuous ~115,000× bandwidth and disk-read amplification per inbound peer.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-1. [high] [security] Settle race: two-step structural rollback durably settles a non-selected block into ImmutableDb**
  - Status: Confirmed
  - Shard: `storage`
  - Location: `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:860-900`
  - Symbol: `settleOldestBeyondK`
  - Confirming reads: 2
  - Failure: `ChainDb.settleOldestBeyondK` (`ChainDb.java:850-900`) peeks `oldest = fragment.peekOldestBeyondK(k)` under `synchronized (this)` (`:860-869`), sets `settleInFlight = true`, releases the monitor while calling `settleAppender.append(oldest)` (`:874`), and then re-acquires `synchronized (this)` to call `fragment.removeSettledFront(oldest.hash)` (`:880`). Structural rollbacks in `rollbackToLocked` (`:1151-1179`) and the `ancestorIsSettledTip` branch of `switchToForkBody` (`:1330-1338,1395-1402`) do not check `settleInFlight` or call `awaitSettleQuiescent()`, relying on `rollbackDepthExceedsK` (`:1202-1207`), which checks `currentTip.getAsLong() - targetBlockNo > k` against the *current* mutable tip. While `settleAppender.append(block_6)` is in flight off-monitor (with `k = 4`, settled tip `5`, fragment `6..10`), a first legal rollback `rollbackTo(hash(6))` (depth `10 - 6 = 4 <= k`) truncates the fragment to `[6]`, and a second legal rollback `rollbackTo(hash(5))` (depth `6 - 5 = 1 <= k`, matching `settledTip`) executes `fragment.clear()` (`:1172`). The in-flight `settleAppender.append(block_6)` then finishes and durably appends orphaned `block_6` into `ImmutableDb` (`5 + 1 == 6`), while `fragment.removeSettledFront` (`VolatileFragment.java:198-208`) silently returns `false`.
  - Impact: Remotely reachable via two `RollBackward` messages (`NodeFollower.java:2188`) or two `switchToFork` calls (`ChainDbReorgExecutor`), this race durably writes a rolled-back block into `ImmutableDb`, violating the prefix invariant between `ImmutableDb` and `VolatileFragment` and permanently wedging `ChainDb.addBlockLocked` (`:568-583`) against the honest chain's next block at height 6.
  - Hunter evidence: `ChainDb.java:860-900,1151-1179` runs `settleAppender.append(oldest)` outside `synchronized (this)` while `settleInFlight` only fences deep re-anchors. Two sequential ≤k structural rollbacks (`10 -> 6`, then `6 -> 5`) clear the volatile fragment while block 6 is mid-append, so block 6 is durably settled into `ImmutableDb` after being rolled back.
  - Verifier `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:860-900,1151-1207,1330-1402`: In `settleOldestBeyondK()` (`ChainDb.java:850-900`), `oldest` is peeked while `fragment.count() > k` (`:861`), the monitor is released across `settleAppender.append(oldest)` (`:874`), and on re-entry `fragment.removeSettledFront(oldest.hash)` (`:880`) ignores its boolean return value (`VolatileFragment.java:198-208`). Neither `rollbackToLocked` (`:1151-1179`) nor `switchToForkBody` (`:1330-1402`) waits on `settleInFlight`. Because `rollbackDepthExceedsK` (`:1202-1207`) compares `targetBlockNo` against `tipBlockNumber()` (which drops from 10 to 6 after the first rollback), a second rollback to the settled tip 5 has depth `6 - 5 = 1 <= k` and runs `fragment.clear()` (`:1172`) while `oldest` (block 6) is still being appended to `ImmutableDb`.
  - Reason: Measuring rollback depth from the post-trim `tipBlockNumber()` allows a two-step rollback to clear the volatile fragment's oldest entry while `settleOldestBeyondK` is appending that entry to `ImmutableDb` off-monitor.
  - Second reader `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:568-583,841-900,1151-1179`: Confirmed in `ChainDb.java:841-900`, `1151-1179`, `1202-1207`, `1330-1402`, and `VolatileFragment.java:185-208`. The comment at `ChainDb.java:841-849` assumes a ≤k rollback can never reach the oldest entry of a `> k` fragment, overlooking that a first ≤k rollback shrinks `fragment.count()` to `<= k` and updates `tipBlockNumber()`, enabling a second ≤k rollback to hit the `settledTip` branch (`:1168-1177`) and call `fragment.clear()` before `settleAppender.append(oldest)` completes. Once `oldest` lands in `ImmutableDb`, `immutable.tip()` advances to block 6 while `fragment` is empty, so the honest chain's block 6 (linking to block 5) is permanently rejected by `addBlockLocked` (`:568-583`).
  - Reason: The absence of a `settleInFlight` fence on `fragment.clear()` / `truncateAfter` when `fragment.count() <= k` lets an in-flight settle append commit an already-retracted block to `ImmutableDb`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-2. [high] [security] No wall-clock ceiling on header slots — pre-mined future chain wins selection**
  - Status: Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/HeaderSlotBound.java:84-113`
  - Symbol: `plausible`
  - Confirming reads: 2
  - Failure: `HeaderSlotBound.plausible` (`HeaderSlotBound.java:99-113`) bounds an incoming header's slot only relative to the previous header/anchor slot (`MAX_SLOT_ADVANCE = 4_320_000L`, 50 days per hop, `:84,112`) and never compares `headerSlot` against wall-clock time or the ledger forecast horizon (`3k/f`). Neither `CandidateFragment.extend` (`CandidateFragment.java:195-213`), `PeerHeaderValidator.verify` (`PeerHeaderValidator.java:572-579`), `HeaderMonitor.check` (`HeaderMonitor.java:723-728`), nor `MultiPeerSelection.bestPeer` (`MultiPeerSelection.java:91-125`) applies a wall-clock slot ceiling. Because `GenesisVrfReplay.tickTo` (`GenesisVrfReplay.java:322-329`) and `PeerHeaderValidator.tickTo` (`:1030-1035`) willingly tick the candidate nonce across future epochs (`candidate ⭒ lastEpochBlock`), any registered pool with `σ > 0` can offline-compute future slots it wins over the next 50 days per hop, sign valid KES/OpCert headers, and present a longer future-dated chain that wins `ChainOrder.preferCandidate` clause 1 (`ChainOrder.java:72-73`).
  - Impact: A pool with even 1% stake (~2,160 won slots per 50-day hop) can pre-mine a crypto-valid future chain that exceeds `k` blocks, wins fork choice over the real-time canonical chain, and wedges the node on an unrecoverable `> k` future fork rejected by all upstream `cardano-node` peers.
  - Hunter evidence: `HeaderSlotBound.java:84` enforces only `MAX_SLOT_ADVANCE = 4_320_000` (50 days) per hop relative to the parent slot, with no wall-clock or forecast-horizon check anywhere in `CandidateFragment`, `PeerHeaderValidator`, `HeaderMonitor`, or `MultiPeerSelection`.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/HeaderSlotBound.java:84-113`: `HeaderSlotBound.MAX_SLOT_ADVANCE` is `4_320_000L` (`HeaderSlotBound.java:84`), and `plausible(long headerSlot, long referenceSlot)` (`:99-113`) checks only `headerSlot >= 0` and `(headerSlot - referenceSlot) <= maxAdvance` against the previous header's slot (`CandidateFragment.java:200`, `PeerHeaderValidator.java:573`, `HeaderMonitor.java:724`). `PeerHeaderValidator.verify` (`:700`) sets `leadershipApplicable = distributionInForce && currentEpoch <= settledFrontier`; once the attacker's future headers advance `currentEpoch > settledFrontier`, `PeerHeaderValidator` falls back to crypto-only VRF/KES verification without checking `LeaderElection.isSlotLeader` against a stake distribution, making it even easier for any registered pool VRF key to rapid-mine future epochs.
  - Reason: Without a wall-clock ceiling or ledger forecast horizon (`3k/f`) on header slots—and with `PeerHeaderValidator` dropping the σ-leadership check once `currentEpoch > settledFrontier`—an attacker can construct a high-`blockNo` future chain that wins `ChainOrder.preferCandidate` and commits `> k` blocks into `ChainDb`.
  - Second reader `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:572-579,683-716,1022-1036`: Confirmed across `HeaderSlotBound.java:84-113`, `CandidateFragment.java:195-213`, `PeerHeaderValidator.java:572-579,683-716,1022-1036`, `MultiPeerSelection.java:91-125`, and `ChainOrder.java:70-92`. No wall-clock slot check gates candidate header admission, header validation, or fork selection; furthermore, advancing `currentEpoch` past `settledFrontier` disables the `LeaderElection.isSlotLeader` stake-threshold check in `PeerHeaderValidator.verify` (`:700-716`) while `tickTo` (`:1022-1036`) allows up to `MAX_EPOCH_ADVANCE = 100_000` epochs.
  - Reason: Both within the current epoch (by pre-mining legitimate future leader slots) and across future epochs beyond `settledFrontier`, the absence of a wall-clock / forecast-horizon slot bound allows a future-dated fork to outgrow the honest chain by `> k` blocks and permanently poison selection.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-3. [high] [security] Leios junk-vote CPU DoS: full BLS cost per junk vote, no negative cache, dedup off by default**
  - Status: Confirmed
  - Shard: `consensus-leios`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:216-321`
  - Symbol: `offer`
  - Confirming reads: 2
  - Failure: In `LeiosVoteTally.offer` (`LeiosVoteTally.java:216-257`), duplicate suppression checks only already-*accepted* votes (`if (signatures.containsKey(voterId))` at `:224`). Every rejected vote calls `resolveSignerSeat` (`:232,292-321`), which runs `BlsVote.verifyDemoVote` (`BlsVote.java:264-281` -> `SodiumBlsVote.verifyUnderDst`, `SodiumBlsVote.java:197-208`), performing a full G2 subgroup check `validG2(mvkCompressed)` on the locally derived committee key (`:198`), `validG1(sigCompressed)` (`:201`), hash-to-G1, two Miller loops, and a final exponentiation; on failure and first trigger per tally (`!driftScanDone`, `LeiosVoteTally.java:301-320`), it also runs `BlsVote.recoverDemoVoteSigner` (`BlsVote.java:300-352`), scanning the entire `committeeKeyring` (`validG2` + pairing per seat). `LeiosResourceLimits.MAX_VOTES_PER_MESSAGE` allows `65_536` votes per message (`LeiosResourceLimits.java:54`), and `LeiosVoteDedupGate` is disabled by default (`DEFAULT_ENABLED = false` at `LeiosVoteDedupGate.java:56`, `LeiosEbFollower.java:248`, `LeiosBootWiring.java:321-328`) and keys on `(rbHash, voterId, signature)` so random-signature junk bypasses it even when enabled.
  - Impact: An unauthenticated Leios peer sending 65,536-vote batches with invalid signatures for a live RB hash forces tens of thousands of BLS pairings and G1/G2 subgroup checks on the single-threaded `voteDrainExec` (`LeiosProducerService.java:700,3056-3093`), starving honest vote tallying across the ~4–8 slot certification window.
  - Hunter evidence: `LeiosVoteTally.java:216-257,292-321` caches only accepted votes (`signatures.containsKey(voterId)`), re-runs `validG2` on the trusted committee key plus full BLS pairing on every rejected vote (`SodiumBlsVote.java:197-208`), accepts up to 65,536 votes per message (`LeiosResourceLimits.java:54`), and leaves `LeiosVoteDedupGate` off by default (`LeiosVoteDedupGate.java:56`).
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:216-321`: `LeiosVoteTally.offer` (`:216-257`) checks `signatures.containsKey(voterId)` (`:224`), which is populated only after verification succeeds at `:245`. When `resolveSignerSeat` (`:292-321`) is called with a junk signature, `BlsVote.verifyDemoVote` -> `SodiumBlsVote.verifyUnderDst` (`SodiumBlsVote.java:197-208`) runs `validG2(mvkCompressed)` (`:198`) even before checking `sigCompressed.length != G1_COMPRESSED_BYTES` (`:201`), followed by `validG1` and `pairingVerify`. The first invalid vote on each tally also sets `driftScanDone = true` (`:302`) and invokes `BlsVote.recoverDemoVoteSigner` (`:303`), which loops over all `committeeKeyring` seats doing `pairingVerify` (`BlsVote.java:328-349`). `LeiosVoteDedupGate.DEFAULT_ENABLED` is `false` (`LeiosVoteDedupGate.java:56`), and `LeiosResourceLimits.MAX_VOTES_PER_MESSAGE` is `65_536` (`LeiosResourceLimits.java:54`).
  - Reason: With no negative cache, no per-peer invalid-vote budget, per-call `validG2` re-validation of trusted committee keys, and 65,536 votes allowed per message onto the single-threaded `voteDrainExec`, a peer can saturate vote verification CPU and prevent EB certification.
  - Second reader `crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/sodium/SodiumBlsVote.java:197-208`: Confirmed across `LeiosVoteTally.java:216-321`, `SodiumBlsVote.java:197-208`, `BlsVote.java:264-352`, `LeiosResourceLimits.java:54`, `LeiosVoteDedupGate.java:56,81-105`, `LeiosEbFollower.java:248,2092-2094`, and `LeiosProducerService.java:700,3056-3093`. Rejected votes are never recorded in `signatures`, `LeiosVoteDedupGate` is off unless `-Dcardano.bean.leios.voteDedup.enable=true`, and each random-signature vote for an active RB reaches `SodiumBlsVote.verifyUnderDst` on `voteDrainExec`.
  - Reason: Every invalid vote pays full BLS subgroup and pairing checks without negative caching or per-peer throttling, enabling trivial CPU starvation of the Leios certification loop.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-4. [high] [security] Invalid/unverifiable Leios certificates are adopted by default; certified closures fold regardless of verdicts**
  - Status: Confirmed
  - Shard: `node-leios`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:963-1016`
  - Symbol: `observeCertificate`
  - Confirming reads: 2
  - Failure: `EbFoldingBlockSink.CERT_ENFORCE_DEFAULT` is `Boolean.getBoolean("cardano.bean.leios.cert.enforce")` (`EbFoldingBlockSink.java:562-563`, default `false`), and `LeiosEbValidatingGate.ENFORCE_DEFAULT` is `Boolean.getBoolean("cardano.bean.leios.eb.enforce")` (`LeiosEbValidatingGate.java:87-98`, default `false`). In `EbFoldingBlockSink.applyBlock` (`:680-740`), `observeCertificate` (`:963-1016`) checks the Leios certificate via `certVerifier.verify(...)` (`:976`), increments `certsInvalid` (`:991`) or `certsUnverifiable` (`:1012`) on failure, and only returns `false` to skip folding when `certEnforce` is `true` (`:999,1013`). Likewise, when `ebGate` returns a non-`FOLD` verdict (`:717-736`), `applyBlock` still folds the EB closure unless `ebGate.enforce()` is `true` (`:721`).
  - Impact: Under default configuration (`certEnforce == false` and `ebGate.enforce() == false`), a ranking block carrying a cryptographically invalid or quorum-failing Leios certificate—or an invalid EB closure—still has its certified EB closure folded into the node's UTxO and stake-distribution state.
  - Hunter evidence: `EbFoldingBlockSink.java:562-563,963-1016` and `LeiosEbValidatingGate.java:87-98` leave `cardano.bean.leios.cert.enforce` and `cardano.bean.leios.eb.enforce` off by default, so `observeCertificate` and Gate B log/count `INVALID` and `UNVERIFIABLE` verdicts and still fold the EB closure into ledger state.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:562-563,680-740,963-1016`: `CERT_ENFORCE_DEFAULT` (`EbFoldingBlockSink.java:562-563`) defaults to `false`. In `observeCertificate` (`:963-1016`), when `certVerifier.verify` returns `Verdict.INVALID` (`:990-1002`) or `Verdict.UNVERIFIABLE` (`:1003-1015`), the method returns `!certEnforce` (`true` by default). In `applyBlock` (`:693-740`), because `observeCertificate` returned `true` and `ebGate.enforce()` (`LeiosEbValidatingGate.java:87-98`) also defaults to `false`, execution proceeds to `foldClosure(...)` (`:738`), applying the EB transactions to the UTxO and accounting sinks.
  - Reason: Both Gate A (`certEnforce`) and Gate B (`ebGate.enforce()`) default to monitor-only (`false`), so invalid Leios certificates and invalid EB closures are applied to the ledger state by default.
  - Second reader `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosEbValidatingGate.java:87-98`: Confirmed in `EbFoldingBlockSink.java:63-67,562-563,693-740,963-1016`, `LeiosLedgerCertVerifier.java:73-77`, and `LeiosEbValidatingGate.java:87-98`. Unless `-Dcardano.bean.leios.cert.enforce=true` and `-Dcardano.bean.leios.eb.enforce=true` are explicitly passed on the JVM command line, neither certificate verification failure nor EB transaction validation failure prevents `foldClosure` from mutating the ledger state.
  - Reason: By default, Leios certificate and EB validation verdicts are observational only and do not block state mutation in `EbFoldingBlockSink`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-5. [high] [security] Mithril genesis certificate AVK and protocol parameters are unauthenticated — same-epoch link forges the entire chain**
  - Status: Confirmed
  - Shard: `node-mithril`
  - Location: `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilCertificateChain.java:53-121`
  - Symbol: `verifyGenesis`
  - Confirming reads: 2
  - Failure: `MithrilCertificateChain.verifyGenesis` (`MithrilCertificateChain.java:53-73`) authenticates the terminal genesis certificate solely by checking the Ed25519 `genesis_signature` over `signed_message` (`:67-68`) and `signed_message == protocol_message.computeHash()` (`:63-65`). In a Mithril genesis certificate (verified in `node-app/src/test/resources/mithril/f4-count/genesis-certificates/*.json`), `protocol_message` binds only `current_epoch`, `next_aggregate_verification_key`, and `next_protocol_parameters`; the genesis certificate's own `aggregate_verification_key`, `metadata.parameters` (`k`, `m`, `phi_f`), and certificate `hash` are outside `protocol_message` and are never checked against a pinned genesis certificate hash. Meanwhile, `MithrilCertificateChain.linksTo` (`:82-121`) allows a child certificate with `sameEpoch == true` (`cert.epoch() == prev.epoch()`, `:106`) even when `prev.isGenesis()`, checking `cert.aggregateVerificationKeyHex().equals(prev.aggregateVerificationKeyHex())` (`:108`) and `cert.parameters().equals(prev.parameters())` (`:111`) against those unauthenticated genesis fields.
  - Impact: An attacker or hostile aggregator holding only the public genesis certificate can keep its valid `genesis_signature` and `signed_message` intact, replace the genesis certificate's `aggregate_verification_key` with an attacker BLS key and `metadata.parameters` with `k=1, m=1, phi_f=1.0`, and append a same-epoch certificate (`epoch == genesis.epoch`) whose STM signature trivially verifies (`MithrilLottery.isWon` returns `true` unconditionally when `phiF == 1.0`, `MithrilLottery.java:52-54`), forging a `Confirmed` `MithrilCertificateChain` and bypassing `CertifiedRoots.requireDigestListCertified` (`CertifiedDigestsSource.java:57-72`).
  - Hunter evidence: `MithrilCertificateChain.java:53-73` verifies only the Ed25519 signature over `signed_message` (which covers `next_aggregate_verification_key` and `next_protocol_parameters`, not the genesis cert's own AVK or parameters), while `linksTo` (`:106-120`) allows a `sameEpoch` certificate to chain against `prev.aggregateVerificationKeyHex()` and `prev.parameters()` on the genesis cert.
  - Verifier `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilCertificateChain.java:53-121`: In `verifyGenesis` (`MithrilCertificateChain.java:53-73`), only `cert.signedMessage().equals(cert.protocolMessage().computeHash())` (`:63-65`) and `Ed25519.verify(msg, sig, genesisVerificationKey)` (`:68`) are checked. Inspecting `MithrilCertificate.fromJson` (`MithrilCertificate.java:149-227`) and the real genesis certificates in `node-app/src/test/resources/mithril/f4-count/genesis-certificates/mainnet.json`, `protocol_message.message_parts` contains only `current_epoch` and `next_aggregate_verification_key` (and `next_protocol_parameters` on newer certs); the top-level `aggregate_verification_key` and `metadata.parameters` of the genesis cert are not part of `protocol_message.computeHash()`. In `linksTo` (`MithrilCertificateChain.java:106-114`), when `cert.epoch() == prev.epoch()` (`sameEpoch == true`), `avkChains` checks `cert.aggregateVerificationKeyHex().equals(prev.aggregateVerificationKeyHex())` and `paramsChain` checks `cert.parameters().equals(prev.parameters())` without forbidding `prev.isGenesis()`. With `phi_f = 1.0` and `k = 1`, `MithrilLottery.isWon` (`MithrilLottery.java:52-54`) returns `true` immediately, so the attacker's 1-signer STM certificate passes `MithrilStmVerifier.verify` (`MithrilStmVerifier.java:108-215`).
  - Reason: Because a genesis certificate's own `aggregate_verification_key` and `metadata.parameters` are not covered by `genesis_signature` and `linksTo` permits `sameEpoch` chaining directly off a genesis certificate, tampering with those unsigned fields lets an attacker forge a valid-verifying certificate chain rooted at the real `genesis.vkey`.
  - Second reader `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilLottery.java:52-54`: Confirmed across `MithrilCertificateChain.java:53-121,183-214`, `MithrilCertificate.java:149-227`, `MithrilStmVerifier.java:108-215`, `MithrilLottery.java:52-54`, and `CertifiedDigestsSource.java:57-72`. A genesis certificate only authenticates the *next* epoch's AVK (`next_aggregate_verification_key` in `protocol_message`), so any child certificate chaining onto a genesis certificate *must* be at `cert.epoch() == prev.epoch() + 1` (`!sameEpoch`); allowing `sameEpoch` when `prev.isGenesis()` chains onto the genesis cert's unsigned `aggregate_verification_key` and `metadata.parameters`.
  - Reason: Allowing `sameEpoch` in `linksTo` when `prev.isGenesis()` turns the unauthenticated `aggregate_verification_key` and `metadata.parameters` fields of a valid genesis certificate into an attacker-controlled root of trust.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-6. [medium] [security] Slot monotonicity is owner-gated OFF by default at candidate admission; admitted slot-regressing headers skip the nonce fold**
  - Status: Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:204-211`
  - Symbol: `extend`
  - Confirming reads: 2
  - Failure: `CandidateFragment.extend` (`CandidateFragment.java:195-213`) passes `enforceExactBlockNo` as both `requireExactBlockNo` and `requireLaterSlot` into `ChainExtension.accepts(..., enforceExactBlockNo, enforceExactBlockNo)` (`:204-211`). In `EnforcementPosture.resolveExactChainExtensions` (`EnforcementPosture.java:79-81`), that flag defaults to `false` unless both `enforce` and `-Dcardano.bean.chain-extension.enforce=true` are set. When a peer sends a header linking to the fragment tip with `blockNo = tip + 1` but `slot <= tipSlot` in the same epoch, `CandidateFragment.extend` admits it, and `PeerHeaderValidator.verify` (`PeerHeaderValidator.java:603,1045-1047`) treats `slot <= s.lastFoldedSlot` as `redelivered = true`, skipping `foldBlock` so the header's VRF nonce contribution is never folded into `s.nonceState` while the header still extends the candidate fragment and wins selection—only to fail later at `ChainDb.addBlockLocked` (`ChainDb.java:575-582`, which hard-codes `requireLaterSlot = true`).
  - Impact: Any staked pool that led a prior slot in the current epoch can emit a slot-regressing or same-slot header with `blockNo = tip + 1` that passes `CandidateFragment.extend` and `PeerHeaderValidator.verify` (corrupting the candidate's nonce state by skipping `foldBlock`), wins selection, and triggers repeated fetch/adopt failure churn at `ChainDb.addBlockLocked`.
  - Hunter evidence: `CandidateFragment.java:204-211` gates `requireLaterSlot` on `enforceExactBlockNo` (default `false` at `EnforcementPosture.java:79-81`), and `PeerHeaderValidator.java:603,1045-1047` treats `slot <= lastFoldedSlot` as a redelivery that skips `foldBlock`.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:195-213`: In `CandidateFragment.extend` (`:195-213`), when `parent.positioned()` is true, `ChainExtension.accepts` (`:204-211`) is called with `requireLaterSlot = enforceExactBlockNo`, which is `false` by default (`EnforcementPosture.java:79-81`). In `PeerHeaderValidator.verify` (`PeerHeaderValidator.java:603`), `boolean redelivered = s.lastFoldedSlot >= 0 && slot <= s.lastFoldedSlot;` causes `if (!redelivered) { foldBlock(s, slot, header, point.hash()); }` (`:747-749`) to skip folding the header's VRF output into `s.nonceState` while still returning `true` (`:754`).
  - Reason: Coupling `requireLaterSlot` to the default-off `chain-extension.enforce` flag admits slot-regressing headers into candidate fragments and causes `PeerHeaderValidator` to skip their epoch-nonce fold.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-7. [medium] [security] First header off a hash-only anchor carries an unverified `blockNo` into fork-choice clause 1**
  - Status: Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:195-211`
  - Symbol: `extend`
  - Confirming reads: 2
  - Failure: In `CandidateFragment.extend` (`CandidateFragment.java:195-211`), `ChainExtension.accepts` is only called inside `if (parent.positioned())` (`:199`). When a candidate fragment is anchored at a hash-only `Anchor` (`Anchor.ofHash(hash)` with `slot = -1, blockNo = -1`, `Anchor.java:46-48`), such as when `chainDb.extensionParent(anchor)` returns `null` at the snapshot `fallbackStart` point (`MultiPeerFollower.java:4219-4220`), `parent.positioned()` is `false` for the first header extending the anchor. That first header is accepted on `prevHash` equality alone (`:195-197`), and its self-declared `blockNo` (e.g., `Long.MAX_VALUE - 1000`) is stored into the fragment and used by `SelectView.from` / `ChainOrder.preferCandidate` clause 1 (`ChainOrder.java:72-73`), while `ChainDb.addBlockLocked` (`ChainDb.java:575-582`) also defaults `requireExactBlockNo` to `false` (`EnforcementPosture.java:79-81`).
  - Impact: An adversary elected for a single slot immediately after a freshly snapshot-booted node's unpositioned `fallbackStart` anchor can declare an arbitrarily inflated `blockNo` on that first block, causing its candidate chain to permanently beat every honest peer chain in `ChainOrder.preferCandidate` clause 1.
  - Hunter evidence: `CandidateFragment.java:195-211` skips `ChainExtension.accepts` when `!parent.positioned()` (which occurs when `chainDb.extensionParent(anchor)` misses at `MultiPeerFollower.java:4219-4220`), letting the first header's self-declared `blockNo` dominate `ChainOrder.preferCandidate` clause 1.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/CandidateFragment.java:195-216`: When `MultiPeerFollower.openFragment` (`MultiPeerFollower.java:4215-4225`) cannot resolve `chainDb.extensionParent(anchor)`, it constructs `new CandidateFragment(Anchor.ofHash(anchor.hash()), ...)` (`:4220`), where `anchor.positioned()` is `false` (`Anchor.java:51-53`). On the first `extend(headerHash, header)` call (`CandidateFragment.java:185-216`), `parent` is `anchor`, so `if (parent.positioned())` (`:199`) is skipped and `header.blockNo()` is never checked against the anchor's block number. Subsequent headers increment `blockNo` by 1 from that inflated base, and `ChainDb.addBlockLocked` (`ChainDb.java:575-582`) does not enforce `requireExactBlockNo` by default (`EnforcementPosture.java:79-81`).
  - Reason: Because an unpositioned anchor provides no baseline `blockNo` and `ChainDb` does not enforce `requireExactBlockNo` by default, the first header off a hash-only anchor can set an arbitrary `blockNo` that wins longest-chain fork choice forever.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-8. [medium] [security] `HeaderMonitor` enforces the leadership-σ threshold against a not-yet-settled `mark`**
  - Status: Confirmed
  - Shard: `node-validation`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:971-1010`
  - Symbol: `check`
  - Confirming reads: 2
  - Failure: In `HeaderMonitor.check` (`HeaderMonitor.java:971-1010`), when `poolDistributionForEpoch.apply(currentEpoch)` returns a non-empty stake distribution (`distributionInForce == true`, `:972-975`), the `#149` settlement frontier (`currentEpoch <= settledFrontier`, `:989`) gates *only* the `issuerStake == null` (absent-issuer) branch (`:987-995`), while the `else` branch (`:996-1010`) runs `LeaderElection.isSlotLeader(vrfResult.leaderValue(), issuerStake, activeSlotsCoeff)` unconditionally—even when `currentEpoch > settledFrontier` (in contrast to `PeerHeaderValidator.java:700`, which gates the entire leadership check on `distributionInForce && currentEpoch <= settledFrontier`).
  - Impact: During boundary catch-up or header-before-block arrival where `currentEpoch == e + 1` is answered from an unsettled `mark` snapshot (`settledFrontier < e + 1`) and a boundary-crossing ≤k reorg changes the frozen `mark`, `HeaderMonitor` in enforce mode can falsely reject a canonical header with `HeaderValidationException` (halting single-peer follow) or cache a verdict against the pre-reorg stake distribution.
  - Hunter evidence: `HeaderMonitor.java:973-1009` applies the `currentEpoch <= settledFrontier` guard only to the `issuerStake == null` branch (`:987-993`) and runs `LeaderElection.isSlotLeader` unconditionally in the `else` branch (`:996-1010`), unlike `PeerHeaderValidator.java:700`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:971-1010`: At `HeaderMonitor.java:971-975`, `poolDistributionForEpoch.apply(currentEpoch)` can return the `mark` snapshot for `e + 1` as soon as the ledger fold enters epoch `e` (`LedgerState.java:4087-4089`), before the fold reaches the `3k/f` settlement frontier in epoch `e`. At `:987-1010`, `if (issuerStake == null)` checks `currentEpoch <= settledFrontier` (`:989`), but `else` (`:996`) immediately evaluates `!LeaderElection.isSlotLeader(...)` (`:997`) and calls `fail(msg)` (`:1008`) without checking `currentEpoch <= settledFrontier`.
  - Reason: Gating only `issuerStake == null` on `settledFrontier` leaves the `issuerStake != null` leadership-threshold check exposed to an unsettled `mark` snapshot during the first `3k/f` slots of an epoch.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-9. [medium] [security] Mithril boot-time CPU-DoS: no bound on chain length or per-cert lottery work in `verifyChain`/`parseChain`**
  - Status: Confirmed
  - Shard: `node-mithril`
  - Location: `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilCertificateChain.java:139-193`
  - Symbol: `verifyChain`
  - Confirming reads: 2
  - Failure: `MithrilCertificateChain.parseChain` (`MithrilCertificateChain.java:139-172`) and `verifyChain` (`:183-214`) impose no maximum certificate count on a persisted `certificate-chain.json` (bounded only by the 64 MiB file read cap at `MithrilSnapshotVerification.java:74-76`), unlike `CertifiedRoots.MAX_CHAIN = 20_000` (`CertifiedRoots.java:54`) and `MithrilAggregatorClient.MAX_CHAIN_LENGTH = 20_000` (`MithrilAggregatorClient.java:110`). Furthermore, for each non-genesis certificate, `MithrilStmVerifier.verifyChecked` (`MithrilStmVerifier.java:149-195`) caps lottery indices only *per signer* at `sig.indexes().length > params.m() + 1` (`:154`) without bounding `params.m()` or the total lottery index evaluations across all signers in a certificate before running `MithrilLottery.isWon` (`:185`).
  - Impact: A hostile aggregator or malicious snapshot directory (or an attacker chaining same-epoch certs via CON-5 with a large `m`) can supply tens of thousands of certificates or certificates with huge total lottery index counts inside the 64 MiB JSON cap, stalling node boot in `MithrilCertificateChain.verifyChain` for hours of Blake2b, Taylor-series `isWon`, and BLS pairing work.
  - Hunter evidence: `MithrilCertificateChain.java:139-172,183-193` enforces no certificate-count cap in `parseChain`/`verifyChain`, and `MithrilStmVerifier.java:154,181-189` bounds indices only per signer (`<= m + 1`) with no cap on `m` or total lottery evaluations per certificate.
  - Verifier `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilCertificateChain.java:139-214`: `parseChain` (`:139-172`) parses every element of the top-level JSON array into `List<MithrilCertificate>` with no count cap, and `verifyChain` (`:183-214`) loops `for (int i = 0; i < chain.size() - 1; i++)` calling `MithrilStmVerifier.verify(chain.get(i))` (`:192`). Inside `MithrilStmVerifier.verifyChecked` (`MithrilStmVerifier.java:108-215`), `params.m()` is checked only for `params.m() <= 0` (`:113`), and the inner loop (`:181-189`) runs `evaluateDenseMapping` + `MithrilLottery.isWon` for every index of every signer up to `m + 1` per signer.
  - Reason: Neither the number of certificates in `parseChain`/`verifyChain` nor the total number of STM lottery index evaluations per certificate is bounded.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-10. [medium] [security] Mithril STRICT policy without pinned roots is self-authenticating TOFU**
  - Status: Confirmed
  - Shard: `node-mithril`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/NodeBootstrap.java:90-130`
  - Symbol: `pinnedSnapshotNetwork`
  - Confirming reads: 2
  - Failure: When a block producer boots on a public network (`mainnet`, `preprod`, or `preview`) with `enforceValidation` disabled (`BEAN_ENFORCE_VALIDATION=0`), `NodeBootstrap.snapshotVerificationPolicy` (`NodeBootstrap.java:96-116`) still selects `VerificationPolicy.STRICT` (`isProducer` at `:108-110`), while `NodeBootstrap.pinnedSnapshotNetwork` (`:119-129`) returns `null` because `EnforcementPosture.resolvePinnedSnapshotRoots(config.enforceValidation())` (`EnforcementPosture.java:97-99`) returns `false` unless `-Dcardano.bean.mithril.pinRoots=true` is explicitly set. In `MithrilSnapshotVerification.requirePinnedRoot` (`MithrilSnapshotVerification.java:234-237`), `if (network == null) { return; }` is a no-op, so `verifyCertificateChain` (`:193-211`) and `verifyAncillaryManifest` (`:160-175`) load `genesis.vkey` and `ancillary.vkey` directly from the untrusted snapshot directory.
  - Impact: A producer running under `VerificationPolicy.STRICT` with `BEAN_ENFORCE_VALIDATION=0` logs a `STRICT` Mithril verification pass while trusting attacker-supplied `genesis.vkey` and `ancillary.vkey` files co-located in the snapshot directory, allowing full ledger-state substitution.
  - Hunter evidence: `NodeBootstrap.java:96-116,119-129` pairs `VerificationPolicy.STRICT` for a producer with `pinnedSnapshotNetwork == null` when `BEAN_ENFORCE_VALIDATION=0` (`EnforcementPosture.java:97-99`), causing `MithrilSnapshotVerification.requirePinnedRoot` (`:234-237`) to no-op and authenticate against co-located keys in the untrusted snapshot directory.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/NodeBootstrap.java:90-130`: In `NodeBootstrap.snapshotVerificationPolicy` (`:96-116`), `isProducer` on a public network magic returns `VerificationPolicy.STRICT` (`:108-110`) regardless of `config.enforceValidation()`. However, `pinnedSnapshotNetwork` (`:119-129`) checks `if (!EnforcementPosture.resolvePinnedSnapshotRoots(config.enforceValidation())) { return null; }` (`:121-123`). When `pinnedNetwork` is `null`, `MithrilSnapshotVerification.requirePinnedRoot` (`MithrilSnapshotVerification.java:234-237`) returns immediately without checking `PinnedMithrilRoots`, and `verifyCertificateChain` (`:193-211`) / `verifyAncillaryManifest` (`:160-175`) verify the chain and ancillary manifest against the unpinned `genesis.vkey` and `ancillary.vkey` files inside the snapshot directory.
  - Reason: Decoupling `VerificationPolicy.STRICT` from `pinnedSnapshotNetwork` under `BEAN_ENFORCE_VALIDATION=0` turns `STRICT` snapshot verification into self-authenticating TOFU over the snapshot directory's own key files.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-11. [low] [security] Known-reject headers still pay the full crypto chain in `PeerHeaderValidator`**
  - Status: Confirmed
  - Shard: `node-validation`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:662-663,715,721-728,754`
  - Symbol: `verify`
  - Confirming reads: 2
  - Failure: In `PeerHeaderValidator.verify` (`PeerHeaderValidator.java:560-760`), both `counterOk` (`!seen || (n >= m && n <= m + 1)`, `:662-663`) and the absent-issuer / leadership applicability flags (`:700-715`) are known before the expensive cryptographic verification call `crypto.verify(header, slot, epochNonce, s.kesEvolution)` (`:717`), yet `verify` executes `crypto.verify` (OpCert Ed25519 + up to 2× Sum6KES + Praos VRF proof verification) before checking `if (!counterOk)` (`:721`) or `if (!leaderOk)` (`:728`). In addition, `HeaderValidator.verify` (`HeaderValidator.java:264-278`) runs `ocert.verify(issuerColdKey)` before the cheap integer check `KesPeriod.withinWindow`.
  - Impact: A peer sending a header that is trivially invalid by OpCert counter regression, KES period window, or absent pool registration still forces the node to pay full Ed25519 + Sum6KES + VRF verification before rejecting the header and banning the peer.
  - Hunter evidence: `PeerHeaderValidator.java:662-663,715,721-728,754` computes `counterOk` and absent-issuer rejection before `crypto.verify` (`:717`) but delays acting on them until after full Ed25519 + KES + VRF verification, while `HeaderValidator.java:264-278` runs `ocert.verify` before `withinWindow`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:657-755`: In `PeerHeaderValidator.verify` (`:657-755`), `counterOk` is computed at `:662-663` and `issuerStake = distribution.get(issuerPoolIdHex)` is resolved at `:701-705`, yet `crypto.verify(...)` is called unconditionally at `:717` and the `if (!counterOk || !leaderOk)` rollback/return only happens at `:721-738`. Inside `HeaderValidator.verify` (`HeaderValidator.java:260-285`), `header.ocert().verify(header.issuerColdKey())` (`:264`) runs prior to `KesPeriod.withinWindow(...)` (`:278`).
  - Reason: Evaluating `crypto.verify` before short-circuiting on `counterOk`, `issuerStake == null`, or `KesPeriod.withinWindow` spends full public-key verification work on headers already known to fail cheap arithmetic/lookup checks.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-12. [low] [security] CONS-5 counter comparison uses signed `long` arithmetic over Word64 and overflows `m + 1` at `Long.MAX_VALUE`**
  - Status: Confirmed
  - Shard: `node-validation`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:663`
  - Symbol: `verify`
  - Confirming reads: 2
  - Failure: Both `PeerHeaderValidator.verify` (`PeerHeaderValidator.java:663`) and `HeaderMonitor.check` (`HeaderMonitor.java:924`) decode the Word64 operational certificate issue counter into a signed `long` (`PraosHeaderCodec.java:57,349`) and check `n >= m && n <= m + 1`. When a pool's first-seen issue counter `m` is `Long.MAX_VALUE` (`0x7fff_ffff_ffff_ffffL`), `m + 1` overflows in signed 64-bit arithmetic to `Long.MIN_VALUE`, making `n <= m + 1` false even when `n == m`, and signed `<`/`>` comparisons reject any unsigned Word64 counter in `[2^63, 2^64 - 1]`.
  - Impact: If a registered pool issues a valid operational certificate with `issueNumber == Long.MAX_VALUE` (or any unsigned Word64 value `>= 2^63`), `PeerHeaderValidator` and `HeaderMonitor` falsely reject every subsequent block from that pool while upstream `cardano-node` accepts it.
  - Hunter evidence: `PeerHeaderValidator.java:663` and `HeaderMonitor.java:924` evaluate `n >= m && n <= m + 1` using signed `long` arithmetic, so `m == Long.MAX_VALUE` wraps `m + 1` to `Long.MIN_VALUE` and rejects `n == m`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:658-664`: `PeerHeaderValidator.java:663` computes `boolean counterOk = !seen || (n >= m && n <= m + 1);` and `HeaderMonitor.java:924` checks `if (n < m || n > m + 1)` on signed `long` values `n` and `m`. For `m = Long.MAX_VALUE` and `n = Long.MAX_VALUE`, `m + 1` evaluates to `Long.MIN_VALUE`, so `n <= m + 1` is `false` and `n > m + 1` is `true`.
  - Reason: Signed `long` evaluation of `m + 1` and `<`/`>` over a CBOR Word64 counter overflows at `Long.MAX_VALUE` and mishandles counters with bit 63 set.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-13. [low] [security] Multi-epoch empty-epoch gaps iterate boundary transitions per skipped epoch number**
  - Status: Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/GenesisVrfReplay.java:322-329`
  - Symbol: `tickTo`
  - Confirming reads: 2
  - Failure: Across `GenesisVrfReplay.tickTo` (`GenesisVrfReplay.java:322-329`), `PeerHeaderValidator.tickTo` (`PeerHeaderValidator.java:1030-1035`), `HeaderMonitor.tickTo` (`HeaderMonitor.java:858-862`), and `LedgerStateTracker.advanceEpochTo` (`LedgerStateTracker.java:1223`), advancing across a multi-epoch gap executes `while (currentEpoch < epoch) { nonceState.tickEpoch(); currentEpoch++; }` (and rotates stake snapshots once per skipped epoch). Upstream `ouroboros-consensus` (`tickChainDepStatePolyPraos`) ticks the epoch nonce only once on the boolean `isNewEpoch` transition regardless of how many epoch numbers were skipped, and on the second empty-epoch iteration `PraosNonces.tickEpoch` (`PraosNonces.java:108-115`) sets `lastEpochBlock = lab` (from the already-ticked state) so `evolving/epoch` nonces diverge from upstream.
  - Impact: If a network ever resumes after a multi-epoch halt with zero blocks in an entire epoch, `cardano-bean` computes a different epoch nonce and stake snapshot rotation than `cardano-node`, causing a permanent consensus split after the empty epoch.
  - Hunter evidence: `GenesisVrfReplay.java:322-329`, `HeaderMonitor.java:858-862`, `PeerHeaderValidator.java:1030-1035`, and `LedgerStateTracker.java:1223` loop `while (currentEpoch < epoch)` calling `tickEpoch()` once per skipped epoch number, whereas upstream ticks once per block-arrival transition.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/GenesisVrfReplay.java:322-329`: Confirmed in `GenesisVrfReplay.java:322-329`, `PeerHeaderValidator.java:1030-1035`, `HeaderMonitor.java:858-862`, and `LedgerStateTracker.java:1223-1240`. Each loop calls `nonceState.tickEpoch()` (`PraosNonces.java:108-115`) for every integer step between `currentEpoch` and `epoch`. On step 1, `lastEpochBlock` becomes `lab`; on step 2 (when an epoch had zero blocks), `epoch` is recomputed as `blake2b256(candidate || lab)` instead of `blake2b256(candidate || previousLastEpochBlock)`.
  - Reason: Iterating `tickEpoch()` and `rotate()` per skipped epoch number diverges from upstream's single-transition-per-block rule whenever an entire epoch contains zero blocks.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-14. [low] [security] Producer σ memoizer caches `poolDistributionForEpoch` answers without consulting the settlement frontier**
  - Status: Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:2565-2578`
  - Symbol: `startBlockProducer`
  - Confirming reads: 2
  - Failure: In `ProducerWiring.startBlockProducer` (`ProducerWiring.java:2565-2578`), `memoizedSigma` caches the first non-empty `Map<String, Rational>` returned by `ledgerTracker.poolDistributionForEpoch(epoch)` in a 4-epoch `ConcurrentHashMap` and returns that cached map on all subsequent lookups (`:2567-2569`). Because `LedgerState.poolDistributionForEpoch(e)` (`LedgerState.java:4087-4089`) answers for epoch `e` from `mark` as soon as the ledger fold crosses into epoch `e - 1`—before the fold reaches the `3k/f` settlement frontier (`ledgerTracker.settledEpoch()`, `LedgerStateTracker.java:1608-1620`)—a live producer check (`BlockProducer.produce` -> `sigmaForEpoch.apply(currentEpoch)`, `BlockProducer.java:185`) during fast catch-up can permanently memoize an unsettled `mark` that is later replaced by a boundary-crossing reorg.
  - Impact: If the producer queries `memoizedSigma` for epoch `e` while the ledger tracker is in the first `k/f`–`3k/f` slots of `e - 1` and a boundary-crossing reorg subsequently alters `mark`, the producer's `memoizedSigma` cache remains poisoned with the pre-reorg stake distribution for the rest of epoch `e`.
  - Hunter evidence: `ProducerWiring.java:2565-2578` caches the first non-empty `ledgerTracker.poolDistributionForEpoch(epoch)` result in `memoizedSigma` without checking `ledgerTracker.settledEpoch()`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/ProducerWiring.java:2565-2578`: At `ProducerWiring.java:2565-2578`, `Function<Long, Map<String, Rational>> sigmaLookup` checks `Map<String, Rational> hit = memoizedSigma.get(epoch)` (`:2567`) and on miss calls `ledgerTracker.poolDistributionForEpoch(epoch)` (`:2571`), storing any non-empty map into `memoizedSigma.put(epoch, computed)` (`:2575`) without consulting `ledgerTracker.settledEpoch()`.
  - Reason: Memoizing `poolDistributionForEpoch(epoch)` before `epoch <= ledgerTracker.settledEpoch()` freezes a potentially re-orgable `mark` snapshot in `memoizedSigma` for the entire epoch.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-15. [low] [security] `settledEpoch` derives the rollback horizon as `3/10 · epochLength`, assuming `epochLength = 10k/f`**
  - Status: Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:1608-1620`
  - Symbol: `settledEpoch`
  - Confirming reads: 2
  - Failure: `LedgerStateTracker.settledEpoch` (`LedgerStateTracker.java:1608-1620`) computes the leadership settlement horizon as `long stabilityWindowSlots = 3 * epochLength / 10; // 3k/f` (`:1616`), assuming the mainnet/preprod/preview identity `epochLength == 10 * k / f`. On custom or from-genesis devnets where `epochLength` in Shelley genesis is shorter than `10k/f` (for example `epochLength = 600` with `k = 108, f = 0.05`, where `3k/f = 6,480` slots), `stabilityWindowSlots` is computed as `180` slots instead of `6,480`.
  - Impact: On non-`10k/f` custom networks or devnets, `settledEpoch()` advances to `foldedEpoch + 1` before the rollback horizon (`3k/f`) has actually passed, allowing premature absent-issuer leadership rejections on unsettled `mark` snapshots.
  - Hunter evidence: `LedgerStateTracker.java:1616` hard-codes `long stabilityWindowSlots = 3 * epochLength / 10; // 3k/f` instead of computing `ceil(3k/f)` from `PraosParams`.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/LedgerStateTracker.java:1608-1620`: Line 1616 computes `long stabilityWindowSlots = 3 * epochLength / 10;` and line 1618 returns `(slotInEpoch >= stabilityWindowSlots) ? foldedEpoch + 1 : foldedEpoch;` without referencing `securityParamK` or `activeSlotsCoeff`.
  - Reason: Deriving `3k/f` as `0.3 * epochLength` is only valid when `epochLength == 10k/f` and under-estimates the settlement window on custom genesis configurations with smaller `epochLength`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-16. [low] [security] `FromGenesisEpochNonce` idempotency guard is slot-only without a same-slot block-hash check**
  - Status: Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/FromGenesisEpochNonce.java:206-208`
  - Symbol: `applyBlock`
  - Confirming reads: 2
  - Failure: In `FromGenesisEpochNonce.applyBlock` (`FromGenesisEpochNonce.java:203-260`), the idempotency guard at `:206-208` checks only `if (point.slot() <= lastFoldedSlot) { return; }` without comparing `point.hash()` against the block hash folded at that slot (unlike `HeaderMonitor.java:681-704` and `LedgerStateTracker.java:651-657`, which verify the hash on same-slot/redelivered blocks after DEF-3).
  - Impact: If a conflicting block at `slot <= lastFoldedSlot` ever reaches `FromGenesisEpochNonce.applyBlock` without a prior `rollbackTo`, it is silently ignored as an idempotent redelivery instead of raising a divergence/integrity alarm.
  - Hunter evidence: `FromGenesisEpochNonce.java:206-208` returns silently whenever `point.slot() <= lastFoldedSlot` without recording or comparing the folded block hash in `Step`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/FromGenesisEpochNonce.java:108-120,203-215`: The undo record `Step` (`:108-120`) stores `slot`, `epoch`, `previousLastFoldedSlot`, and `PraosNonces.Snapshot` without the block hash, and `applyBlock` (`:206-208`) immediately returns when `point.slot() <= lastFoldedSlot`.
  - Reason: Checking only `point.slot() <= lastFoldedSlot` cannot distinguish an idempotent redelivery of the same block from an un-rolled-back conflicting block at the same or earlier slot.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-17. [low] [security] Residual forge-vs-commit TOCTOU after the FOLLOW-5 guard**
  - Status: Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/ChainDbReorgExecutor.java:721-786,845-861`
  - Symbol: `executeReport`
  - Confirming reads: 2
  - Failure: In `ChainDbReorgExecutor.executeReport` (`ChainDbReorgExecutor.java:699-843`), `commitGuard.getAsBoolean()` (`MultiPeerFollower.stillPreferredAtCommit`, `MultiPeerFollower.java:5157-5160`) is evaluated at `:721` before calling `coordinator.reorgReporting(...)` at `:785`, while local block forging (`ProducerService`) appends to `ChainDb` without holding `selectionMonitor`. A locally forged block that lands in `ChainDb` between `:721` and `chainDb.switchToFork` inside `ReorgCoordinator.reorgUnguarded` (`ReorgCoordinator.java:225`) is rolled back by `switchToFork` without re-running `stillPreferredAtCommit`. Moreover, on the ledger-gate reject path (`:704`), `displacedAbove` (`:845-861`) walks `chainDb.atHash` / `prevHash` across separate monitor acquisitions before `coordinator.reorgReporting`, so a self-forged block appended after `displacedAbove` is omitted from `displaced` and dropped by `restoreDisplaced` (`:796`).
  - Impact: A locally forged block that races the narrow window between `commitGuard` / `displacedAbove` and `chainDb.switchToFork` can be silently orphaned by an equal-height peer fork or dropped during `restoreDisplaced` rollback recovery.
  - Hunter evidence: `ChainDbReorgExecutor.java:721-786` checks `commitGuard` at `:721` before `coordinator.reorgReporting` commits at `:785`, and `displacedAbove` (`:845-861`) snapshots the displaced chain non-atomically before the switch.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/ChainDbReorgExecutor.java:704-861`: At `:704`, `List<ChainDb.Entry> displaced = gate != null ? displacedAbove(fork.ancestor(), fork.branch()) : List.of();` walks backward from `chainDb.tip()` prior to acquiring the `ReorgCoordinator` lock. At `:721`, `if (!commitGuard.getAsBoolean())` runs before `coordinator.reorgReporting(...)` (`:785`), which acquires `synchronized (ReorgCoordinator.this)` and calls `chainDb.switchToFork` (`ReorgCoordinator.java:225`) without re-checking `commitGuard`.
  - Reason: Because neither `commitGuard` nor `displacedAbove` runs atomically under the same lock that executes `chainDb.switchToFork`, a concurrent local forge landing in that window is not protected by `stillPreferredAtCommit` or included in `displaced`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-18. [low] [security] Tautological `election_id` check in the production arity-5 Leios certificate path**
  - Status: Confirmed
  - Shard: `consensus-leios`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosCertVerifier.java:84-94,117-121`
  - Symbol: `verify`
  - Confirming reads: 2
  - Failure: In `LeiosCertVerifier.verify` (`LeiosCertVerifier.java:84-94`), when an arity-5 CIP-0164 certificate is decoded via `EbCertificate.decode(certCbor)` (`:86`), it delegates to `verifyCip(ebHash, cert, committee)` (`:117-121`), which calls `EbCertVerifier.verify(cert, ebHash, cert.electionId(), committee, bls)` (`:119`)—passing the certificate's own `cert.electionId()` as the expected `electionId` parameter. This makes `EbCertVerifier.verify`'s first check `if (!Arrays.equals(certificate.electionId(), electionId))` (`EbCertVerifier.java:113-115`) a tautology (`Arrays.equals(x, x)`).
  - Impact: In the arity-5 CIP-0164 certificate path of `LeiosCertVerifier`, `electionId` is never verified against an independently derived expected election identifier from the parent slot or ledger state, leaving `EbCertVerifier`'s documented check 1 vacuous unless a caller invokes the 5-argument `EbCertVerifier.verify` directly.
  - Hunter evidence: `LeiosCertVerifier.java:84-94,117-121` passes `cert.electionId()` as the expected `electionId` argument to `EbCertVerifier.verify`, making `Arrays.equals(certificate.electionId(), electionId)` at `EbCertVerifier.java:113` tautological.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosCertVerifier.java:84-121`: `LeiosCertVerifier.verifyCip` (`:117-121`) executes `return EbCertVerifier.verify(cert, ebHash, cert.electionId(), committee, bls);`, and `EbCertVerifier.verify` (`EbCertVerifier.java:105-115`) checks `if (!Arrays.equals(certificate.electionId(), electionId)) { return false; }` (`:113-115`). Because `electionId` is literally `cert.electionId()`, the comparison always evaluates to `true`.
  - Reason: Passing `cert.electionId()` as the expected `electionId` in `LeiosCertVerifier.verifyCip` bypasses independent election-ID binding on the composite arity-5 verifier path.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-19. [low] [security] Mithril SSRF DNS-rebinding TOCTOU between `MithrilFetchPolicy.checkUri` and `HttpClient.send`**
  - Status: Confirmed
  - Shard: `node-mithril`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilFetchPolicy.java:76-94`
  - Symbol: `checkUri`
  - Confirming reads: 2
  - Failure: `MithrilFetchPolicy.checkUri` (`MithrilFetchPolicy.java:76-94`) resolves the target URI hostname via `resolver.resolve(host)` (`:84`) and verifies that every returned `InetAddress` is a global unicast address (`checkAddress`, `:98-115`), returning only `void`. `MithrilAggregatorClient` (`MithrilAggregatorClient.java:196-232`) then passes the original hostname `URI` to `http.send(req, ...)`, which performs a second independent DNS lookup when opening the TCP socket.
  - Impact: When an operator configures an untrusted Mithril aggregator URL or a compromised aggregator returns a malicious artifact location URL, a DNS server under attacker control can answer `MithrilFetchPolicy.checkUri` with a public IP and the immediately following `HttpClient.send` lookup with a loopback/link-local/RFC1918 IP (DNS rebinding).
  - Hunter evidence: `MithrilFetchPolicy.java:76-94` resolves and validates the hostname before returning `void`, and `MithrilAggregatorClient.java:196-232` passes the hostname `URI` to `HttpClient.send`, which re-resolves DNS on connect.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilFetchPolicy.java:76-94`: `MithrilFetchPolicy.checkUri(URI uri)` (`:76-94`) calls `InetAddress[] addrs = resolver.resolve(host)` (`:84`) and validates each address (`:90-92`) without pinning or returning the resolved `InetAddress`. In `MithrilAggregatorClient.getBytes` (`MithrilAggregatorClient.java:180-194`) and `getStream` (`:196-215`), `fetchPolicy.checkUri(current)` is followed by `http.send(req, ...)` on `URI current`, which uses the JVM's default `InetAddress` resolution at connect time.
  - Reason: Separate DNS lookups in `checkUri` and `HttpClient.send` leave a classic time-of-check to time-of-use (TOCTOU) window for low-TTL DNS rebinding.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-20. [low] [security] Mithril ratio-guard multiplication can overflow with an operator override**
  - Status: Confirmed
  - Shard: `node-mithril`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:297-300`
  - Symbol: `boundedCopy`
  - Confirming reads: 2
  - Failure: In `MithrilArchive.boundedCopy` (`MithrilArchive.java:280-313`), the decompression-ratio check at `:297-300` evaluates `if (compressed >= RATIO_CHECK_MIN_COMPRESSED && total > compressed * limits.maxRatio())`. Because `ExtractLimits` (`:65-85`) validates `maxRatio` only with `maxRatio <= 0` (`:78`) and reads `-Dcardano.bean.mithril.extract.maxRatio` via `Long.getLong` (`:55`), an operator override setting a large `maxRatio` causes `compressed * limits.maxRatio()` to overflow signed 64-bit `long` arithmetic into a negative number, making `total > negative` false or erratic instead of saturating.
  - Impact: If an operator sets a large `-Dcardano.bean.mithril.extract.maxRatio` override, signed `long` multiplication overflow in `compressed * limits.maxRatio()` can corrupt the ratio check (bounded in the worst case by the 16 GiB per-entry and 256 GiB total byte caps).
  - Hunter evidence: `MithrilArchive.java:297-300` computes `compressed * limits.maxRatio()` in signed `long` arithmetic where `maxRatio` is validated only for `> 0` (`:76-84`).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:50-85,295-305`: `ExtractLimits` (`:65-85`) checks only `maxRatio <= 0` (`:78`), and `boundedCopy` (`:297-300`) computes `compressed * limits.maxRatio()` without `Math.multiplyExact` or division (`total / compressed > limits.maxRatio()`).
  - Reason: Multiplying `compressed` by an uncapped positive `long` `maxRatio` can overflow `Long.MAX_VALUE` when `compressed >= RATIO_CHECK_MIN_COMPRESSED` (1 MiB).
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-21. [low] [security] Mithril unbounded archive-body streaming time and 64 MiB per-certificate size cap**
  - Status: Confirmed
  - Shard: `node-mithril`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilAggregatorClient.java:110-113,180-215`
  - Symbol: `certificateChainRaw`
  - Confirming reads: 2
  - Failure: In `MithrilAggregatorClient.getStream` (`MithrilAggregatorClient.java:196-215`), `HttpRequest.Builder.timeout(requestTimeout)` (`:200`) bounds only the time until HTTP response headers arrive; the returned `res.body()` `InputStream` (`:209`) has no per-read or total-stream deadline while `MithrilArchive` streams it. Separately, `certificateChainRaw` (`:138-167`) walks up to `MAX_CHAIN_LENGTH = 20_000` certificates (`:110`), fetching each via `certificateRaw` -> `getBytes(uri, META_MAX_BYTES)` where `META_MAX_BYTES = 64L * 1024 * 1024` (64 MiB, `:113`), allowing up to `20,000 × 64 MiB ≈ 1.28 TiB` to be downloaded and appended to `certificate-chain.json` during `SnapshotDownloader` before boot-time verification enforces its 64 MiB file cap.
  - Impact: A hostile or stalled Mithril aggregator can hang `SnapshotDownloader` indefinitely after sending HTTP 200 headers on an archive stream, or stream up to ~1.28 TiB of padded certificate JSON across 20,000 chain links during snapshot download.
  - Hunter evidence: `MithrilAggregatorClient.java:110-113,196-212` applies `req.timeout(...)` only to response headers (leaving the archive body `InputStream` untimed) and allows each of the 20,000 certificates in `certificateChainRaw` to be up to `META_MAX_BYTES` (64 MiB).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilAggregatorClient.java:110-167,180-215`: `MAX_CHAIN_LENGTH` is `20_000` (`:110`) and `META_MAX_BYTES` is `64L * 1024 * 1024` (`:113`). `certificateChainRaw` (`:138-167`) loops up to `MAX_CHAIN_LENGTH` times calling `certificateRaw(currentHash)` (`:131-136`), which calls `getBytes(..., META_MAX_BYTES)` (`:135`). In `getStream` (`:196-215`), `HttpRequest.newBuilder(current).timeout(requestTimeout)` (`:200`) sets only the `java.net.http.HttpClient` header-receipt timeout, returning raw `res.body()` (`:209`) with no read-timeout wrapper.
  - Reason: Neither a per-certificate size cap smaller than `META_MAX_BYTES` (64 MiB) nor a body-stream read timeout is enforced in `MithrilAggregatorClient`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-22. [low] [security] Async settle backlog widens the effective multi-step rollback depth to `k + backlog`**
  - Status: Confirmed
  - Shard: `storage`
  - Location: `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:64-69,1202-1207`
  - Symbol: `rollbackDepthExceedsK`
  - Confirming reads: 2
  - Failure: The `ChainDb` class Javadoc (`ChainDb.java:64-69`) states that the asynchronous settle backlog `MAX_VOLATILE_BACKLOG = 4096` "never widens" the accepted rollback target set compared to a synchronous `k`-block volatile fragment. However, because `rollbackDepthExceedsK` (`:1202-1207`) measures depth relative to the *current* mutable tip (`currentTip.getAsLong() - targetBlockNo > k`) rather than the maximum observed tip (`maxTipBlockNo`), a sequence of back-to-back `rollbackTo` calls (each stepping backward by `<= k` blocks) can walk all the way back through the entire unsettled `fragment` to `settledTip`, yielding an effective multi-step rollback depth of `k + backlog` (up to `k + 4096`) and enabling the CON-1 settle race.
  - Impact: While `fragment.count() > k` (up to `k + 4096` during catch-up settle backlog), a peer can chain multiple `<= k` `RollBackward` messages to roll back up to `k + 4096` blocks to the settled tip, contradicting the class invariant at `ChainDb.java:64-69` and exposing the in-flight settle front (CON-1).
  - Hunter evidence: `ChainDb.java:64-69` claims the async settle backlog never widens the accepted rollback target set, but `rollbackDepthExceedsK` (`:1202-1207`) measures depth from the current tip so chained `<= k` rollbacks can traverse `k + backlog` blocks.
  - Verifier `storage/src/main/java/com/zw3rk/bean/storage/ChainDb.java:64-69,1151-1207`: `rollbackDepthExceedsK` (`:1202-1207`) computes `OptionalLong currentTip = tipBlockNumber(); return currentTip.isPresent() && (currentTip.getAsLong() - targetBlockNo) > k;`. Because `tipBlockNumber()` decreases after each `fragment.truncateAfter(point)` (`:1158`), repeated calls with step `<= k` can walk backward across any unsettled backlog in `fragment` all the way to `settledTip` (`:1168`).
  - Reason: Measuring rollback depth from the post-rollback `tipBlockNumber()` rather than `settledTip + max(0, maxObservedTip - k)` allows multi-step rollbacks to span the entire unsettled backlog (`k + backlog`) and reach the block currently being settled.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON-23. [low] [security] Leios dead drift-tolerance code in signer resolution**
  - Status: Confirmed
  - Shard: `consensus-leios`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:307-317,350-357`
  - Symbol: `resolveSignerSeat`
  - Confirming reads: 2
  - Failure: In `LeiosVoteTally.resolveSignerSeat` (`LeiosVoteTally.java:292-321`), after `BlsVote.recoverDemoVoteSigner` finds a matching seat on another committee index (`recovered >= 0`, `:304-318`), line 307 computes `BigInteger claimedStake = voterId >= 0 && voterId < committee.size() ? committee.members().get(voterId).stake() : BigInteger.ZERO;` and never reads `claimedStake`, hard-coding `return RESOLVE_UNRECOVERABLE;` at `:317`. Meanwhile, `DRIFT_STAKE_TOLERANCE_PPM = 50_000L` (`:350`) and `withinDriftTolerance(BigInteger a, BigInteger b)` (`:353-357`) are dead, unreferenced private members.
  - Impact: While `RESOLVE_UNRECOVERABLE` fails closed as intended by `L-VOTEID`, `resolveSignerSeat` still executes the expensive O(committee) `BlsVote.recoverDemoVoteSigner` pairing scan on the first invalid vote per tally (`!driftScanDone`, `:301-303`) only to discard `claimedStake` and return `RESOLVE_UNRECOVERABLE`, and leaves dead tolerance helpers that obscure the fail-closed contract.
  - Hunter evidence: `LeiosVoteTally.java:307,350,353-357` computes `claimedStake` without reading it, hard-codes `RESOLVE_UNRECOVERABLE` at `:316-317`, and leaves `DRIFT_STAKE_TOLERANCE_PPM` and `withinDriftTolerance` unreferenced.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/leios/LeiosVoteTally.java:301-320,350-357`: In `resolveSignerSeat` (`:301-320`), when `recovered >= 0`, `claimedStake` is computed at `:307-310`, `driftRecoveredCount++` and `driftSeatRemapDroppedCount++` are incremented (`:311,316`), and `:317` unconditionally returns `RESOLVE_UNRECOVERABLE`. Neither `DRIFT_STAKE_TOLERANCE_PPM` (`:350`) nor `withinDriftTolerance` (`:353-357`) has any caller in the file.
  - Reason: The `L-VOTEID` fix hard-coded `RESOLVE_UNRECOVERABLE` at line 317 without removing the now-unused `claimedStake` computation or the private `withinDriftTolerance` helper.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT-1. [high] [security] Block-level `maxBlockExUnits` not enforced in any default posture**
  - Status: Confirmed
  - Shard: `node-validation`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java:2754-2773`
  - Symbol: `divergencesInAccountsPass`
  - Confirming reads: 2
  - Failure: In `BlockValidator.divergencesInAccountsPass` (`BlockValidator.java:2754-2773`), when the sum of declared transaction `ExUnits` in a block exceeds `pparams.maxBlockExUnits()` (`declaredBlockExUnitsExceedMax`, `:2755-2756`), `BlockValidator` records a `TooManyExUnits` divergence (`:2757`) and increments `blockExUnitsExceededCount` (`:2758`), but only throws `LedgerValidationException` when `enforceBlockExUnits` is `true` (`:2759-2772`). In the `BlockValidator` constructor (`:209`), `enforceBlockExUnits` is initialized to `System.getProperty(MonitoredRule.BLOCK_EX_UNITS.enforceProperty()) != null ? MonitoredRule.BLOCK_EX_UNITS.enforcementConfigured() : (enforce && (ratifyEnact || Boolean.getBoolean("cardano.bean.ratify.enact")))`. Because `MonitoredRule.BLOCK_EX_UNITS` is omitted from `MonitoredRule.DEFAULT_ENFORCED` (`MonitoredRule.java:162-177`) and `ratifyEnact` defaults to `false`, `enforceBlockExUnits` is `false` in all default runtime configurations (even when `enforceValidation` is `true`, `NodeConfig.java:409`), whereas upstream `alonzoBbodyTransition` (`Bbody.hs:196-221`) unconditionally rejects blocks whose total `ExUnits` exceed `maxBlockExUnits`.
  - Impact: Under default configuration (`enforceValidation = true`, `ratify.enact = false`, `cardano.bean.blockExUnits.blockEnforce` unset), `cardano-bean` accepts and extends a block from a slot leader whose cumulative transaction `ExUnits` exceed `maxBlockExUnits`, causing a consensus fork onto a block that upstream `cardano-node` peers reject at the `BBODY` rule.
  - Hunter evidence: `BlockValidator.java:209,2754-2773` and `MonitoredRule.java:162-199` leave `enforceBlockExUnits` false by default unless `-Dcardano.bean.blockExUnits.blockEnforce=true` or `ratify.enact` is enabled, even when `enforceValidation` is on (`NodeConfig.java:409`).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java:209,2754-2773`: At `BlockValidator.java:209`, `this.enforceBlockExUnits` evaluates to `false` whenever `-Dcardano.bean.blockExUnits.blockEnforce` is unset and both `ratifyEnact` and `-Dcardano.bean.ratify.enact` are `false`, because `MonitoredRule.BLOCK_EX_UNITS` (`MonitoredRule.java:149`) is excluded from `MonitoredRule.DEFAULT_ENFORCED` (`:162-177`). Consequently, in `divergencesInAccountsPass` (`BlockValidator.java:2754-2773`), when `declaredBlockExUnitsExceedMax(txs, pparams, decodedTxs, era)` returns a non-null `TooManyExUnits` message (`:2756`), `if (enforceBlockExUnits)` (`:2759`) is skipped and the block is accepted.
  - Reason: Excluding `MonitoredRule.BLOCK_EX_UNITS` from `DEFAULT_ENFORCED` and gating the fallback on `ratifyEnact` leaves the block-level `TooManyExUnits` (`BBODY`) check in monitor-only mode under all default node flags.
  - Second reader `node-app/src/main/java/com/zw3rk/bean/node/MonitoredRule.java:149,162-199`: Confirmed in `BlockValidator.java:209,2754-2773,3163-3210`, `MonitoredRule.java:149,162-199`, and `NodeConfig.java:409`. While per-transaction `maxTxExUnits` is enforced before CEK evaluation (`LedgerValidator.java:1581,3104-3142`), the block-wide sum against `pparams.maxBlockExUnits()` in `BlockValidator.divergencesInAccountsPass` only logs/counts `TooManyExUnits` unless `-Dcardano.bean.blockExUnits.blockEnforce=true` or `-Dcardano.bean.ratify.enact=true` is explicitly configured.
  - Reason: A block containing multiple transactions that each respect `maxTxExUnits` but collectively exceed `maxBlockExUnits` is accepted by default in `BlockValidator` while upstream `cardano-node` rejects it.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT-2. [medium] [security] Mempool evaluates full CEK phase-2 scripts before phase-1 structural, witness, and UTxO checks**
  - Status: Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:6770-6889`
  - Symbol: `validate`
  - Confirming reads: 2
  - Failure: On mempool transaction admission (`Mempool.admitInternal`, `Mempool.java:3013-3210`), when `phase2Validator != null` and the transaction carries redeemers without a pre-computed `phase2Job`, `admitInternal` calls `evaluatePhase2OffMonitor(tx, rawTx)` (`:3084-3090`, running `Phase2Job.evaluate()` at `:2982,6586-6598,6682`), and inside `Mempool.validate(Tx)` (`:6770-6889`), `validatePhase2(tx)` (`:6813`) executes full Plutus CEK script evaluation *before* checking the validity interval (`:6846-6853`), fee and size bounds (`requireFeeAndSize`, `:6864`), and `LedgerValidator.applyTransaction` (`:6889`, which checks UTxO input existence, VKey/native-script witnesses, and value conservation). Moreover, `Witnessing.preverify` (`Witnessing.java:142-155`) returns `Preverified.EMPTY` when `vkeyWitnesses` is empty and drops invalid signatures without rejecting, so an attacker needs zero valid signatures to reach CEK evaluation.
  - Impact: An attacker submitting transactions via N2N `TxSubmission2` or N2C `LocalTxSubmission` with zero signatures, non-existent inputs (except one reference/resolved script input), zero fee, or an expired validity interval forces the node to run full Plutus CEK evaluation up to `maxTxExUnits` before Phase-1 rejects the transaction at zero fee/collateral cost to the sender.
  - Hunter evidence: `Mempool.java:6770-6845` runs `validatePhase2` (CEK evaluation) at `:6813` after only `MAX_WITNESSES` and `requireExUnits`, before validity interval (`:6846`), `requireFeeAndSize` (`:6864`), and `applyTransaction` (`:6889`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:3054-3092,6586-6598,6770-6889`: In `Mempool.admitInternal` (`:3054-3092`), `Witnessing.preverify` (`Witnessing.java:135-163`) never throws on missing or invalid signatures, and `evaluatePhase2OffMonitor` (`:3088`, `:2954-2986`) runs `Phase2Job.evaluate()` (`:6586-6598`) when `prewarmUtXoView != null`, invoking `Phase2Validator.evaluateScripts` (`:6682`) before the mempool lock is even acquired. Even on the synchronous fallback path inside `validate(Tx)` (`:6770-6889`), only `MAX_WITNESSES` (`:6781`) and `requireExUnits` (`:6808`) precede `validatePhase2(tx)` (`:6813`), whereas `validityInterval` (`:6846`), `requireFeeAndSize` (`:6864`), and `LedgerValidator.applyTransaction` (`:6889`) all run afterward.
  - Reason: Running `Phase2Job.evaluate()` / `validatePhase2(tx)` ahead of Phase-1 input existence, fee, validity-interval, and witness verification allows unauthenticated, zero-fee, missing-input transactions to consume up to `maxTxExUnits` of CEK CPU per submission.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT-3. [medium] [security] Guarded Dijkstra transactions disable `ScriptPurposePlan` enforcement and drop phase-1 redeemer/datum set checks**
  - Status: Confirmed
  - Shard: `ledger-dijkstra`
  - Location: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:2837-2846`
  - Symbol: `disableScriptPlanIfGuarded`
  - Confirming reads: 2
  - Failure: `DijkstraLedgerValidator.disableScriptPlanIfGuarded` (`DijkstraLedgerValidator.java:2837-2846`, called from all four Dijkstra validation entry points at `:979,1016,1347,1436`) checks `hasGuardsOrGuardRedeemers(tx)` and, if any level has a `guards` entry or a `GUARD` redeemer (tag 6), calls `conway.setScriptPlanEnforce(false)` for the entire transaction across all levels. With `scriptPlanEnforce == false`, `LedgerValidator.applyValid` (`LedgerValidator.java:1899-1929`) and `evaluatePhase2` (`:1563-1639`) skip `ScriptPurposePlan.build` (`ScriptPurposePlan.java:244-379`), dropping phase-1 enforcement of `ExtraneousRedeemers` (`:355-366`), `MissingRequiredDatums` (`:310-336`), `NotAllowedSupplementalDatums` (`:368-376`), and `MissingRedeemers` on Plutus-free guarded transactions, and falling back to legacy `Phase2Validator.findScript` (`Phase2Validator.java:1100-1158`) during Conway phase-2 evaluation.
  - Impact: On Dijkstra (protocol version 12) networks, any transaction that includes a guard credential or a `GUARD` redeemer bypasses `ScriptPurposePlan` phase-1 checks (`ExtraneousRedeemers`, `MissingRequiredDatums`, `NotAllowedSupplementalDatums`, and `MissingRedeemers`), causing `cardano-bean` to accept transactions that upstream `cardano-ledger` (`hasExactSetOfRedeemers` / `checkMissingScripts`) rejects.
  - Hunter evidence: `DijkstraLedgerValidator.java:2837-2846` (`disableScriptPlanIfGuarded`) sets `conway.setScriptPlanEnforce(false)` whenever any level has a guard or `GUARD` redeemer, disabling `ScriptPurposePlan.build` (`ScriptPurposePlan.java:244-379`) for the entire transaction.
  - Verifier `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:2837-2863`: `disableScriptPlanIfGuarded` (`:2837-2846`) returns `false` and executes `conway.setScriptPlanEnforce(false)` (`:2842`) whenever `hasGuardsOrGuardRedeemers(tx)` (`:2848-2863`) sees `!tx.guards().isEmpty()` or any redeemer with `r.tag() == Redeemer.Tag.GUARD` at top level or in any sub-transaction. When `scriptPlanEnforce` is `false` on `LedgerValidator`, `ScriptPurposePlan.build` is bypassed in `LedgerValidator.java:1569,1614,1899`, disabling `ExtraneousRedeemers`, `MissingRequiredDatums`, and `NotAllowedSupplementalDatums` across all levels of that transaction.
  - Reason: Turning off `scriptPlanEnforce` for the entire transaction whenever any guard is present drops all `ScriptPurposePlan` phase-1 redeemer and datum checks instead of extending `ScriptPurposePlan` to handle `GUARD` purposes.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT-4. [low] [security] Lone-witness-script fallback can mis-resolve CERT/REWARD/VOTE redeemers**
  - Status: Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Phase2Validator.java:1146-1158`
  - Symbol: `resolveByCredentialOrFallback`
  - Confirming reads: 2
  - Failure: When `Phase2Validator.evaluateScripts` runs on the `plan == null` fallback path (such as when `scriptPlanEnforce == false` in `LedgerDryRun.java:415`, monitor-mode block follow, or guarded Dijkstra transactions via PLT-3), `Phase2Validator.findScript` (`Phase2Validator.java:1100-1144`) resolves `CERT`, `REWARD`, and `VOTE` redeemers through `resolveByCredentialOrFallback(Credential cred, Map<byte[], PlutusScript> allScripts)` (`:1146-1158`). If `cred` is `null` or `cred.type() != Credential.Type.SCRIPT_HASH` (i.e. a `KEY_HASH` credential that requires no script), `:1152-1155` falls back to `if (allScripts.size() == 1) { return allScripts.values().iterator().next(); }`, executing the transaction's single witness script (e.g. a spending or minting script) for a key-credential certificate, withdrawal, or vote.
  - Impact: On any path where `ScriptPurposePlan` is not enforced (`LedgerDryRun`, monitor-mode validation, or guarded transactions under PLT-3), a `CERT`/`REWARD`/`VOTE` redeemer pointing to a key credential is not rejected as extraneous and instead evaluates the transaction's lone witness script against a mismatched purpose.
  - Hunter evidence: `Phase2Validator.java:1146-1158` (`resolveByCredentialOrFallback`) returns `allScripts.values().iterator().next()` when `allScripts.size() == 1` even if `cred` is a key credential or `null`.
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Phase2Validator.java:1100-1158`: In `resolveByCredentialOrFallback` (`:1146-1158`), when `cred != null && cred.type() == Credential.Type.SCRIPT_HASH` (`:1148`) is false, the method does not return `null`; instead, lines 1154–1156 execute `if (allScripts.size() == 1) { return allScripts.values().iterator().next(); }`.
  - Reason: Falling back to the lone witness script when `cred` is a `KEY_HASH` credential causes a redeemer targeting a key-locked certificate, reward withdrawal, or vote to execute an unrelated witness script whenever `plan == null`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT-5. [low] [security] Quadratic copying per `Constr` field evaluation in the CEK machine**
  - Status: Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:488-496,587-601`
  - Symbol: `handleReturn`
  - Confirming reads: 2
  - Failure: When evaluating a UPLC `Term.Constr` with `n` fields, `CekMachine.stepComputing` (`CekMachine.java:488-496`) copies `constr.fields()` into `new ArrayList<>(constr.fields())` and calls `remaining.removeFirst()` (`:491-492`, an O(n) array shift), and on every field return in `handleReturn` (`:587-601`), `Frame.ConstrArg` allocates `new ArrayList<>(ca.collected())` (`:592`), `new ArrayList<>(ca.remaining())` (`:594`), and calls `nextRemaining.removeFirst()` (`:595`). Evaluating an `n`-field `Constr` term therefore performs `Θ(n²)` `ArrayList` element copies and shifts while charging only `Θ(n)` constant `Constr` step costs.
  - Impact: A PlutusV3/V4 script containing `Constr` terms with up to the vanRossem `1,024`-field decoder limit (`FlatDecoder`) or repeated medium-arity `Constr` nodes inside a loop forces `Θ(n²)` array copying and allocation churn per `Constr` evaluation relative to the linear ExUnits budget charged.
  - Hunter evidence: `CekMachine.java:592-599` allocates `new ArrayList<>(ca.collected())` and `new ArrayList<>(ca.remaining())` and calls `nextRemaining.removeFirst()` on each `ConstrArg` frame transition, doing `Θ(n²)` copies for an `n`-field `Constr`.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:488-496,587-601`: At `CekMachine.java:491-494`, `var remaining = new ArrayList<>(constr.fields()); var firstTerm = remaining.removeFirst();` copies and shifts `n` elements. Then, for each of the `n - 1` remaining fields in `handleReturn` (`:587-601`), `var newCollected = new ArrayList<>(ca.collected()); newCollected.add(value);` (`:592-593`) and `var nextRemaining = new ArrayList<>(ca.remaining()); var nextTerm = nextRemaining.removeFirst();` (`:594-595`) perform two full list copies plus an O(k) `ArrayList.removeFirst` shift.
  - Reason: Copying both `collected` and `remaining` `ArrayList`s and shifting `remaining` via `removeFirst()` on every field transition turns `n`-field `Constr` evaluation into `Θ(n²)` time and memory allocation while charging `Θ(n)` CEK steps.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT-6. [low] [security] Unbudgeted and non-`DeepStack` CEK evaluation entry points are `public`**
  - Status: Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:261-299`
  - Symbol: `evaluateWithBudget`
  - Confirming reads: 2
  - Failure: `CekMachine.evaluate(Term)` (`CekMachine.java:261-271`) and `CekMachine.evaluateWithBudget(Term, CostModel, ProtocolVersion, UplcAst.Version)` (`:282-299`) are `public` methods that run `runUnbudgeted` / `runBudgeted(..., null, ...)` directly on the caller's thread with no budget ceiling (`budgetLimit == null`) and without wrapping execution in `DeepStack.run` (unlike `evaluateWithinBudget` at `:353-372`, which enforces a non-null `limit` and runs on `DeepStack`'s 128 MiB stack worker thread). Production diagnostic helper `ScriptDataBuilderBridge` (`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptDataBuilderBridge.java:86,104,128,149,196,260`) calls `CekMachine.evaluateWithBudget` directly.
  - Impact: Calling `CekMachine.evaluate` or `CekMachine.evaluateWithBudget` (for example via `ScriptDataBuilderBridge` or any future caller) on a non-terminating script or a script with deeply nested `Data` constants (up to `MAX_DATA_DEPTH = 100_000`) can loop without a budget ceiling or throw an unguarded `StackOverflowError` on the caller's standard JVM stack.
  - Hunter evidence: `CekMachine.java:261-299` exposes `public` `evaluate(Term)` (unbudgeted) and `evaluateWithBudget(...)` (no ceiling and not wrapped in `DeepStack`), and `ScriptDataBuilderBridge.java:86,104,128,149,196,260` invokes `evaluateWithBudget`.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:261-372`: `evaluate(Term)` (`:261-271`) and both `evaluateWithBudget` overloads (`:273-299`) are `public` and invoke `runUnbudgeted` / `runBudgeted(term, costModel, null, pv, plcVersion)` directly on the calling thread without `DeepStack.run`, whereas `evaluateWithinBudget` (`:353-372`) delegates to `runWithinBudget` inside `DeepStack.run` (`:370`).
  - Reason: Because recursive `BuiltinCbor` / `ExMemory` Data walkers rely on `DeepStack`'s 128 MiB thread stack to safely traverse up to `MAX_DATA_DEPTH = 100_000`, running `evaluateWithBudget` on a normal thread stack risks `StackOverflowError` and imposes no `ExBudget` ceiling.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT-7. [low] [security] `skipCborValue` casts 64-bit string lengths to `int` without bounds check and tolerates truncated definite containers**
  - Status: Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:879-942`
  - Symbol: `skipCborValue`
  - Confirming reads: 2
  - Failure: In `BuiltinCbor.skipCborValue` (`BuiltinCbor.java:857-965`), the definite byte/text string branch (`majorType == 2 || majorType == 3`, `:879-893`) reads `long len = readArgument(data, pos, additional)` (`:891`) and sets `posRef[0] = posHeaderEnd(pos, additional) + (int) len;` (`:892`) with no check that `len >= 0`, `len <= Integer.MAX_VALUE`, or `posHeaderEnd + len <= data.length`. In addition, the definite array (`majorType == 4`, `:914-916`) and definite map (`majorType == 5`, `:938-941`) loops terminate silently when `posRef[0] < data.length` becomes false (`for (long i = 0; i < len && posRef[0] < data.length; i++)`) instead of throwing `CekException`. When `decodeCborMap` (`:577-600`) calls `skipCborValue(cbor, posRef)` to find `keyEnd` (`:587-589`), an out-of-bounds `posRef[0]` is passed to `Arrays.copyOfRange(cbor, keyStart, keyEnd)` (`:589`), which zero-pads `keyBytes` or throws `IllegalArgumentException` if `keyEnd` wrapped negative.
  - Impact: Currently latent in Phase-2 because `PlutusDataValidator` and `PlutusDataGrammar` pre-validate `DataValue` CBOR bytes at decode time; however, any direct caller of `BuiltinCbor.decodeDataFromCbor` or `skipCborValue` on unvalidated CBOR bytes can get silent zero-padded map keys, silently truncated arrays/maps, or negative-index exceptions instead of a clean `CekException`.
  - Hunter evidence: `BuiltinCbor.java:892` computes `posRef[0] = posHeaderEnd(pos, additional) + (int) len` without bounds checking `len`, and the definite container loops at `:914,938` stop silently when `posRef[0] >= data.length`, causing `decodeCborMap` (`:589`) to call `Arrays.copyOfRange(cbor, keyStart, keyEnd)` with an unvalidated `keyEnd`.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:577-600,879-942`: At `BuiltinCbor.java:891-892`, `long len = readArgument(data, pos, additional); posRef[0] = posHeaderEnd(pos, additional) + (int) len;` casts `len` directly to `int` and does not check `posRef[0] <= data.length` (unlike `decodeCborByteString` at `:425-431`). At `:914` and `:938`, the `for` loops include `&& posRef[0] < data.length` in their continuation condition instead of throwing `CekException` on truncated elements (unlike `decodeCborArray` at `:546-556` and `decodeCborMap` at `:561-575`). At `:586-589`, `decodeCborMap` records `keyStart = posRef[0]`, calls `skipCborValue(cbor, posRef)`, sets `keyEnd = posRef[0]`, and calls `Arrays.copyOfRange(cbor, keyStart, keyEnd)`.
  - Reason: Unlike `decodeCborByteString`, `decodeCborArray`, and `decodeCborMap` (which were hardened under AR2-24/AR2-42), `skipCborValue` still narrows 64-bit string lengths to `int` without bounds checks and silently accepts truncated definite containers.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT-8. [low] [security] `decodeCborByteString` indefinite form accepts missing break and recurses into nested indefinite chunks without a depth guard**
  - Status: Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:397-423`
  - Symbol: `decodeCborByteString`
  - Confirming reads: 2
  - Failure: In `BuiltinCbor.decodeCborByteString` (`BuiltinCbor.java:397-432`), when `additional == 31` (indefinite-length byte string `0x5F`, `:401`), the chunk loop `while (posRef[0] < cbor.length)` (`:404-421`) exits normally without throwing `CekException` if `cbor` ends before a `0xFF` break byte is encountered (`:405-408`), and calls `byte[] chunk = decodeCborByteString(cbor, posRef);` (`:412`) recursively on each chunk without rejecting nested indefinite byte-string headers (`0x5F`) and without a `depth` parameter or `MAX_DATA_DEPTH` check (unlike `skipCborValue`, which tracks `depth` at `:857-860`).
  - Impact: Latent in Phase-2 today because `PlutusDataValidator.validateBoundedBytes` (`PlutusDataValidator.java:305-325`) and `PlutusDataGrammar.boundedBytes` (`PlutusDataGrammar.java:226-241`) require definite-length chunks and a `0xFF` break at flat/tx decode time; however, any direct caller of `BuiltinCbor.decodeCborByteString` / `decodeDataFromCbor` on unvalidated bytes accepts RFC 8949-invalid nested `0x5F` chunks and missing `0xFF` breaks with unbounded recursion in `decodeCborByteString`.
  - Hunter evidence: `BuiltinCbor.java:397-423` (`decodeCborByteString`) exits its `while (posRef[0] < cbor.length)` loop without requiring a `0xFF` break and recursively calls `decodeCborByteString` on inner chunks instead of requiring definite-length byte-string chunks.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:397-432`: In `decodeCborByteString` (`:397-432`), when `additional == 31` (`:401`), the loop `while (posRef[0] < cbor.length)` checks for `0xFF` (`:405-408`), checks `(chunkHeader >> 5) & 0x07 != 2` (`:409-411`), and then recursively calls `decodeCborByteString(cbor, posRef)` (`:412`) without forbidding `(chunkHeader & 0x1F) == 31` and without any recursion depth counter. If `posRef[0]` reaches `cbor.length` without seeing `0xFF`, the loop simply finishes and returns `out.toByteArray()` (`:422`).
  - Reason: `decodeCborByteString` neither requires a terminating `0xFF` break byte nor rejects nested indefinite-length (`additional == 31`) chunks, and has no depth guard of its own.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT2-1. [medium] [security] `ConwayTx.decodeBody` drops `invalid_hereafter >= 2^63` to `OptionalLong.empty()`, bypassing `ForecastHorizon` (`TimeTranslationPastHorizon`) on Plutus txs and breaking `NativeScript.InvalidHereafter`**
  - Status: Confirmed
  - Shard: `ledger-conway`, `ledger-dijkstra`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:599,639-645,794-803`
  - Symbol: `ConwayTx.decodeBody`
  - Confirming reads: 2
  - Failure: `ConwayTx.decodeBody` stores `validityEnd[0] = r.readUInt()` in a signed `long` where `-1` is the "absent" sentinel (`ConwayTx.java:599,645`), and converts `validityEnd[0] < 0` to `OptionalLong.empty()` (`:801-803`). Any wire-legal unsigned `invalid_hereafter` in `[2^63, 2^64-1]` lands negative in two's complement and is silently dropped to `OptionalLong.empty()`. On Plutus-bearing transactions, `ScriptContextBuilder.guardValidityIntervalHorizon` (`ScriptContextBuilder.java:538-542`) skips the `vi.end()` horizon check and `ScriptDataBuilder.validityInterval` (`ScriptDataBuilder.java:318-324`) encodes `PosInf` instead of failing with `TimeTranslationPastHorizon` (`CollectErrors`). On `NativeScript.InvalidHereafter` (`NativeScript.java:149-151`), `validityEnd.isPresent()` is `false`, so valid timelock scripts with `h.slot() >= invalid_hereafter` in `[2^63, 2^64-1]` falsely evaluate to `false`.
  - Impact: Consensus divergence against `cardano-node`: Bean admits blocks containing Plutus transactions with `invalid_hereafter in [2^63, 2^64-1]` that upstream rejects at Phase 1 with `CollectErrors [BadTranslation (TimeTranslationPastHorizon ...)]`, and rejects valid `NativeScript.InvalidHereafter` transactions in `[2^63, 2^64-1]`.
  - Hunter evidence: `ConwayTx.java:599,645,801-803` uses `validityEnd[0] < 0` as the absent sentinel after `r.readUInt()`, turning unsigned `[2^63, 2^64-1]` into `OptionalLong.empty()` before `ScriptContextBuilder.guardValidityIntervalHorizon` (`:538`) and `NativeScript.satisfied` (`:149-151`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:599,645,794-803`: `long[] validityEnd = {-1};` (`:599`), `case 3 -> validityEnd[0] = r.readUInt();` (`:645`), and `validityEnd[0] < 0 ? OptionalLong.empty() : OptionalLong.of(validityEnd[0])` (`:801-803`) conflate absent `key 3` with negative two's-complement `uint64` values (`>= 2^63`). `ForecastHorizon.isWithinHorizon(long slot)` (`ForecastHorizon.java:400-402`: `return slot >= 0L && slot < endSlot;`) already rejects negative `long` slots once `vi.end()` is preserved, while `LedgerValidator.requireValidityInterval` (`LedgerValidator.java:3821,3833`) needs `Long.compareUnsigned`.
  - Reason: Tracking presence with an explicit boolean (`validityEndPresent`) in `ConwayTx.decodeBody` and using unsigned slot comparison in `LedgerValidator.requireValidityInterval` preserves the full `uint64` domain for `ForecastHorizon` and `NativeScript.InvalidHereafter`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CBOR2-1. [low] [security] `TxEnvelope.read` wraps `CborUnderflowException` at the `auxiliary_data` slot into `Malformed(Defect.AUX_NOT_DATA)`**
  - Status: Confirmed
  - Shard: `cbor`
  - Location: `cbor/src/main/java/com/zw3rk/bean/cbor/TxEnvelope.java:203-211`
  - Symbol: `TxEnvelope.read`
  - Confirming reads: 2
  - Failure: `TxEnvelope.read` lets `CborUnderflowException` propagate unwrapped when reading `body` and `witnessSet` (`TxEnvelope.java:183-184`), but around `TxAuxDataGrammar.read(r, tx, decoderVersion)` (`:204-211`) it catches `CborException` broadly (the superclass of `CborUnderflowException`) and wraps it into `Malformed(Defect.AUX_NOT_DATA, ...)`.
  - Impact: Calling `TxEnvelope.read` on an incomplete buffer truncated at or inside `auxiliary_data` throws `Malformed` (a permanent wire defect) instead of `CborUnderflowException`, breaking `CborDecoder`'s incomplete-prefix contract.
  - Hunter evidence: `TxEnvelope.java:204-211` catches `CborException` without rethrowing `CborUnderflowException`.
  - Verifier `cbor/src/main/java/com/zw3rk/bean/cbor/TxEnvelope.java:203-211`: `CborUnderflowException extends CborException`, and lines 204–211 catch `CborException notAuxData` directly and throw `new Malformed(Defect.AUX_NOT_DATA, notAuxData.getMessage(), notAuxData)`.
  - Reason: Rethrowing `CborUnderflowException` before `catch (CborException notAuxData)` preserves the incomplete-input contract across all four transaction envelope slots.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON2-1. [low] [security] `FromGenesisEpochNonce.nextEpochNonce()` returns an unfrozen or hole-vetoed η to the `--leadership-ical` emitter**
  - Status: Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/FromGenesisEpochNonce.java:571-602,690-692`
  - Symbol: `FromGenesisEpochNonce.nextEpochNonce`
  - Confirming reads: 2
  - Failure: While `FromGenesisEpochNonce.forEpoch(cur + 1)` (`FromGenesisEpochNonce.java:571-601`) refuses to serve the next-epoch nonce when `holeVetoes(cur + 1)` is true or `!replay.nextEpochNonceFrozen()`, `FromGenesisEpochNonce.nextEpochNonce()` (`:690-692`) returns `replay.nextEpochNonce().value()` unconditionally (unlike `LiveEpochNonce.nextEpochNonce()` at `LiveEpochNonce.java:205-208`, which returns `null` until frozen). `BootServices.startLeadershipScheduleEmitter` (`BootServices.java:779,820-839`) polls `nonces.nextEpochNonce()` every 30 s and latches `emittedNext = cur` on the first `EMITTED` result.
  - Impact: On a from-genesis producer configured with `--leadership-ical`, `BootServices` writes the next epoch's `.ics` leadership schedule from an unfrozen mid-epoch evolving nonce (or across an unverified chain gap) and never overwrites it once the real randomness stability window closes.
  - Hunter evidence: `FromGenesisEpochNonce.java:690-692` returns `replay.nextEpochNonce().value()` without checking `holeVetoes(cur + 1)` or `replay.nextEpochNonceFrozen()`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/FromGenesisEpochNonce.java:571-602,690-692`: Confirmed that `forEpoch(cur + 1)` checks `if (holeVetoes(epoch)) return null;` (`:571-579`) and `if (!replay.nextEpochNonceFrozen()) return null;` (`:595-600`), whereas `nextEpochNonce()` (`:690-692`) returns `replay.nextEpochNonce().value()` unconditionally.
  - Reason: Gating `FromGenesisEpochNonce.nextEpochNonce()` on `!holeVetoes(replay.currentEpoch() + 1) && replay.nextEpochNonceFrozen()` matches `forEpoch(cur + 1)` and `LiveEpochNonce.nextEpochNonce()`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON2-2. [low] [security] `LeiosProducerService.demoClosureCountedSlots` and `selfForgedAnnounceSlots` grow without bound over process lifetime**
  - Status: Confirmed
  - Shard: `node-leios`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java:585,592,2216-2222`
  - Symbol: `demoClosureCountedSlots`
  - Confirming reads: 2
  - Failure: `LeiosProducerService.demoClosureCountedSlots` (`LeiosProducerService.java:585`) and `selfForgedAnnounceSlots` (`:592`) are `ConcurrentHashMap.newKeySet()` instances that record announce slots for the `ebsReceived` gauge (`:2218`) and never evict old slots.
  - Impact: Over multi-week uptime on a Leios producer or relay, both slot sets grow monotonically without bound.
  - Hunter evidence: `LeiosProducerService.java:585,592,2218` adds `Long` slot numbers to `demoClosureCountedSlots` and `selfForgedAnnounceSlots` and never removes them.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java:585,592,2216-2222`: Confirmed neither `demoClosureCountedSlots` nor `selfForgedAnnounceSlots` is ever pruned or cleared in `LeiosProducerService.java`.
  - Reason: Pruning slot entries older than a sliding horizon (or capping the set size) bounds memory while keeping recent-slot deduplication intact.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON2-3. [low] [security] `LeiosProducerStore.ebs` retains every forged Endorser Block and its cloned transaction bodies without eviction**
  - Status: Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosProducerStore.java:64,91-106`
  - Symbol: `LeiosProducerStore.publishEb`
  - Confirming reads: 2
  - Failure: `LeiosProducerStore.ebs` (`LeiosProducerStore.java:64`) is an unbounded `ConcurrentHashMap<String, LeiosFetch.Block>` into which `publishEb` (`:91-97`) inserts every forged Endorser Block together with cloned `byte[]` transaction bodies (`:100-105`), with no entry count cap or eviction policy (unlike `LeiosRelayStore`, which bounds both entry count and total bytes).
  - Impact: A long-running CIP-wire Leios producer retains every forged EB and all of its embedded transaction bytes in heap forever, eventually exhausting the JVM heap.
  - Hunter evidence: `LeiosProducerStore.java:64,91-106` stores `LeiosFetch.Block` entries in `ebs` without any removal or capacity bound.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosProducerStore.java:64,91-106`: Confirmed `ebs` is never pruned or bounded in `LeiosProducerStore.java`.
  - Reason: Bounding `ebs` with FIFO eviction (matching the bounded retention discipline of `votesBySlot`) prevents unbounded heap growth on CIP-wire Leios producers.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET2-1. [low] [security] `PeerSharingDiscovery.recordFailure` is never wired in production, causing the discovery pool to saturate at `maxPool` and halt new peer discovery**
  - Status: Confirmed
  - Shard: `network-protocols`, `node-app`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/PeerSharingDiscovery.java:95,127-153,182-195`
  - Symbol: `PeerSharingDiscovery.discoverOnce`
  - Confirming reads: 2
  - Failure: `PeerSharingDiscovery.discoverOnce` returns `0` immediately once `discovered.size() >= maxPool` (`PeerSharingDiscovery.java:129`), and the only method that removes entries from `discovered` is `recordFailure(PeerAddress)` (`:182-186`), which has no production caller in `PeerDiscoveryWiring` (`PeerDiscoveryWiring.java:103-183`) or the follow pipeline.
  - Impact: Once `maxPool` addresses have been accumulated (including dead or bogus addresses returned by a few PeerSharing queries), `discoverOnce` permanently halts and never discovers new peers for the remainder of the node's uptime.
  - Hunter evidence: `PeerSharingDiscovery.java:129` halts when `discovered.size() >= maxPool`, and `recordFailure` (`:182-186`) has no production caller in `PeerDiscoveryWiring.java`.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/PeerSharingDiscovery.java:95,127-195`: Confirmed that `recordFailure` is never called outside tests and `discovered` has no eviction when full.
  - Reason: Evicting the oldest discovered entries (or already-established entries) when `discovered.size() >= maxPool` allows `discoverOnce` to continue refreshing the discovery pool instead of halting permanently.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET2-2. [low] [security] `MultiPeerFollower.failOpenOrBan` unbans earlier rejectors on any 3-peer agreement without requiring a trusted seed**
  - Status: Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java:4606-4659`
  - Symbol: `MultiPeerFollower.failOpenOrBan`
  - Confirming reads: 2
  - Failure: When `FAIL_OPEN_QUORUM` (default 3) distinct peers fail validation on the same `header.headerHash()`, `failOpenOrBan` (`MultiPeerFollower.java:4606-4659`) flips to `FAIL_OPEN` and calls `registry.unban(rejector)` for all earlier rejectors (`:4623-4628`), even when `decision.seedRejected()` is `false` and `seedPeers` is non-empty.
  - Impact: Three sybil peers can unban one another in a revolving door by presenting the same invalid header hash, defeating `PeerRegistry.ban` without any configured seed peer having vouched for the header.
  - Hunter evidence: `MultiPeerFollower.java:4609-4628` calls `registry.unban(rejector)` for every rejector whenever 3 distinct peers present the same failing header hash, even if none is in `seedPeers`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java:4606-4659`: Confirmed that `for (String rejector : decision.rejectors()) { if (!rejector.equals(peer)) { registry.unban(rejector); } }` (`:4623-4627`) runs unconditionally on any 3-peer quorum even when `seedPeers` is configured and `decision.seedRejected()` is `false`.
  - Reason: Gating retroactive `registry.unban(rejector)` on `decision.seedRejected() || seedPeers.isEmpty()` preserves seed-backed recovery while preventing non-seed sybil peers from unbanning earlier banned peers when `seedPeers` is configured.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **STO2-1. [low] [security] `MithrilArchive.extractTarZst` does not charge tar/PAX header metadata bytes against `ExtractLimits` and retains all entry names in heap**
  - Status: Confirmed
  - Shard: `node-mithril`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:131-175,268-311`
  - Symbol: `MithrilArchive.extractTarZst`
  - Confirming reads: 2
  - Failure: `MithrilArchive.extractTarZst` (`MithrilArchive.java:131-175`) only charges regular-file payload bytes in `boundedCopy` (`:169,268-311`), while directory entries (`:149-151`), zero-byte files, and long PAX entry names never increment `totalOut` (so the 64 MiB floor, 100× ratio guard, and `maxTotalBytes` cap never trigger), and `written.add(entry.getName())` (`:171`) retains up to `maxEntries = 5_000_000` entry names in heap.
  - Impact: A hostile `.tar.zst` archive containing millions of zero-byte entries or long PAX entry names can exhaust heap memory or bypass the compression-ratio guard before `totalOut` ever reaches 64 MiB.
  - Hunter evidence: `MithrilArchive.java:135-174` only increments `totalOut` via `boundedCopy` on file contents and appends every `entry.getName()` to `written` up to `5_000_000` entries.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/mithril/MithrilArchive.java:131-175,268-311`: Confirmed `totalOut` is never incremented for tar header/name metadata and `entry.getName()` has no length cap.
  - Reason: Enforcing a reasonable entry name length limit (e.g. 1,024 chars) and charging per-entry header/name metadata bytes into `totalOut` (including the compression-ratio and `maxTotalBytes` checks) closes the zero-byte/PAX-header bypass.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **STO2-2. [low] [security] `MithrilCdnClient.fetch` uses the 16 GiB default `maxEntryBytes` limit before calling `Files.readAllBytes`**
  - Status: Confirmed
  - Shard: `node-mithril`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/mithril/history/MithrilCdnClient.java:73-75,111-115,172-185`
  - Symbol: `MithrilCdnClient.fetch`
  - Confirming reads: 2
  - Failure: `MithrilCdnClient(String urlTemplate)` (`MithrilCdnClient.java:73-75`) uses `MithrilArchive.ExtractLimits.defaults()` (`maxEntryBytes = 16 GiB`), extracts `.chunk`/`.primary`/`.secondary` files to disk (`:111`), and then calls `Files.readAllBytes` (`:184`), which cannot allocate a `byte[]` ≥ 2 GiB and throws `OutOfMemoryError` instead of a clean `IOException`.
  - Impact: A hostile or corrupted CDN archive serving an oversized `.chunk` file causes `MithrilHistoryBackfillMain` / `MithrilHistoryDecodeScanMain` to crash with `OutOfMemoryError` instead of failing cleanly via `IOException`.
  - Hunter evidence: `MithrilCdnClient.java:73-75,111-115,184` uses `ExtractLimits.defaults()` (16 GiB per entry) and then calls `Files.readAllBytes(p)`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/mithril/history/MithrilCdnClient.java:73-75,111-115,172-185`: Confirmed `MithrilCdnClient` uses `MithrilArchive.ExtractLimits.defaults()` and calls `Files.readAllBytes(p)` in `readBySuffix` (`:184`) without a per-file size cap suitable for in-memory `byte[]` allocation.
  - Reason: Bounding `MithrilCdnClient`'s default `ExtractLimits.maxEntryBytes` (e.g. 256 MiB per immutable chunk/index file) and checking `Files.size(p)` before `Files.readAllBytes(p)` ensures oversized entries fail cleanly with `IOException`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test


### Round 3 Security Audit Additions (2026-10-23, `Codex Sol + Astra`)

- [x] **PLT3-1. [high] [security] `UplcFlatDecoder.decodeBuiltinIndex` non-canonical `tag == 127` natural escape overflows signed 64-bit `long` and resolves to valid builtin indices**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java:342-352,769-786`
  - Symbol: `UplcFlatDecoder.decodeBuiltinIndex`
  - Confirming reads: 2
  - Failure: Upstream `plutus-core` (`PlutusCore/Flat/Instances.hs:16-30`, `builtinTagWidth = 7`, `decodeBuiltin = dBEBits8 builtinTagWidth >>= go`) decodes a fixed 7-bit builtin tag (`0..126`, rejecting `127`). `UplcFlatDecoder.decodeBuiltinIndex` (`UplcFlatDecoder.java:771-784`) instead evaluates `long wide = tag < 127 ? tag : 127 + r.readNaturalLong();` and checks only `if (wide > Integer.MAX_VALUE)`. Because `readNaturalLong()` (`:342-352`) accepts any natural with `n.bitLength() <= 63`, a 63-bit natural `N = 2^63 - 127 + k` (`0 <= k <= 126`) overflows signed 64-bit addition `127 + N` to `Long.MIN_VALUE + k < 0`, bypasses `wide > Integer.MAX_VALUE`, and narrows `(int) wide` to `k` (`0..126`), returning a valid `BuiltinFunction.byIndex(k)`.
  - Impact: Phase-1/Phase-2 consensus split: a transaction carrying a malformed UPLC flat builtin tag `127` with a 63-bit natural continuation is rejected at Phase-1 deserialization by `cardano-node` (`Builtins.fromFlat` failure) or fails in `BuiltinFunction.byIndex`, whereas `cardano-bean` decodes and executes it as a valid builtin `0..126`.
  - Hunter evidence: Live JDK 25 probe (`InitialCandidateProbe.java` -> `initial.log`) confirmed that `UplcFlatDecoder.decode(HexFormat.of().parseHex("0100007ff03fffffffffffffefe1"))` returns `Program[version=1.0.0, body=Builtin[index=0]]` (`addInteger`).
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java:342-352,769-786`: Confirmed `decodeBuiltinIndex` (`:773`) computes `127 + r.readNaturalLong()` in signed `long` and checks only `wide > Integer.MAX_VALUE` (`:774`) before casting `(int) wide` (`:779`), whereas upstream `plutus-core` uses a fixed 7-bit tag (`dBEBits8 7`) with no variable-length natural continuation.
  - Reason: Removing the non-canonical `tag == 127` natural escape in `decodeBuiltinIndex` (reading only the 7-bit tag `r.readBits(7)` and rejecting any unknown index via `BuiltinFunction.byIndex(tag)`) matches upstream `plutus-core` and eliminates both the non-canonical encoding acceptance and the signed `long` overflow.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT3-2. [high] [security] `BuiltinData` and `BuiltinCbor` constant-cost `Data` constructors eagerly copy child CBOR bytes (`O(2^n)` heap OOM and `int` overflow)**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinData.java:81-144`, `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:182-289`
  - Symbol: `BuiltinData.constrData`, `BuiltinData.mapData`, `BuiltinData.listData`, `BuiltinCbor.encodeCborConstr`, `BuiltinCbor.encodeCborMap`, `BuiltinCbor.encodeCborList`
  - Confirming reads: 2
  - Failure: Plutus costs `constrData`, `mapData`, and `listData` as constant-cost `O(1)` operations (~32 `ExMemory` words per call) because Haskell's `Data` AST shares child pointers without serializing. `cardano-bean` represents `UplcAst.Const.DataValue` as an eagerly flattened `byte[] cbor` array and copies every element's CBOR bytes on each constructor call (`BuiltinCbor.java:182-289`), accumulating `int totalLen` with unchecked signed 32-bit `+=`.
  - Impact: A script performing 24 doublings of `listData(mkCons(x, mkCons(x, nil)))` allocates >512 MiB of `byte[]` arrays and crashes with `OutOfMemoryError: Java heap space` after charging only `38,704` memory units (`0.27%` of `14,000,000`) and `10,093,924` CPU steps (`0.1%` of `10,000,000,000`); at 31 doublings, `int totalLen` overflows negative and throws `NegativeArraySizeException`.
  - Hunter evidence: Live JDK 25 probe (`InitialCandidateProbe.java` -> `data20.log`, `data24.log`) confirmed `depth=20` allocates a `33,554,431`-byte CBOR array for `32,304` `ExMemory` and `depth=24` throws `OutOfMemoryError` inside `CekMachine.evaluateWithinBudget` with `spent=ExUnits[mem=38704, steps=10093924]`.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCbor.java:182-289`: Confirmed `encodeCborConstr`, `encodeCborMap`, and `encodeCborList` sum child `byte[].length` in unchecked `int totalLen` and allocate a fresh flattened `byte[totalLen]` on every `constrData` / `mapData` / `listData` call.
  - Reason: Enforcing checked length arithmetic and a hard per-`DataValue` serialized CBOR size ceiling in `BuiltinCbor.encodeCborConstr` / `encodeCborMap` / `encodeCborList` (throwing `CekMachine.CekException` when exceeded, e.g. `MAX_ENCODED_DATA_BYTES = 2 * 1024 * 1024`) prevents unbudgeted `O(2^n)` heap exhaustion and `NegativeArraySizeException` while preserving valid script execution.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT3-3. [medium] [security] `ScriptDataBuilder.thresholdsData`, `pricesData`, and `exUnitsData` fail to consume closing `0xff` break byte on indefinite-length CBOR arrays**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptDataBuilder.java:444-455,538-557,574-585`
  - Symbol: `ScriptDataBuilder.thresholdsData`, `ScriptDataBuilder.pricesData`, `ScriptDataBuilder.exUnitsData`
  - Confirming reads: 2
  - Failure: `PParamUpdateGrammar.thresholds` (`PParamUpdateGrammar.java:334-346`) permits indefinite-length CBOR arrays (`0x9f ... 0xff`) for `pool_voting_thresholds` (key 25) and `drep_voting_thresholds` (key 26) without normalizing them into definite arrays. `ScriptDataBuilder.thresholdsData` (`ScriptDataBuilder.java:574-585`), `pricesData` (`:538-545`), and `exUnitsData` (`:548-557`) call `r.readArrayHeader()` and read the fixed elements without consuming the closing `0xff` break byte when the array header is indefinite (`< 0`), leaving `0xff` in the stream for `changedParameters` (`:444-455`).
  - Impact: A governance proposal updating key 25 or key 26 (or key 47 `leiosMempoolMaxExUnits` / unnormalized `prices` or `ex_units`) with a legal indefinite-length CBOR array either crashes `ScriptContextBuilder` with `CborException` (on a definite parameter map) or silently truncates all subsequent parameter updates from the Plutus V3 `ChangedParameters` script context (on an indefinite parameter map).
  - Hunter evidence: Live JDK 25 probe (`InitialCandidateProbe.java` -> `initial.log`) confirmed `ScriptDataBuilder.changedParameters` throws `CborException: Expected unsigned int or negative int, got major type 7 (ai=31)` on a definite map and silently drops trailing key `0` on an indefinite map (`bf1819...0001ff`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptDataBuilder.java:444-455,538-557,574-585`: Confirmed `pricesData`, `exUnitsData`, and `thresholdsData` discard the return value of `r.readArrayHeader()` and never call `r.tryReadBreak()` when the array is indefinite (`n < 0`).
  - Reason: Checking `long n = r.readArrayHeader();` in `pricesData`, `exUnitsData`, and `thresholdsData` and consuming the closing break (`if (n < 0 && !r.tryReadBreak()) throw new CborException(...);`) matches `PParamUpdateGrammar` and prevents stream desynchronization or map truncation.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT3-4. [medium] [security] `ScriptDataBuilder.changedParameters` and `costModelsData` preserve wire key order and `paramValue` omits Peras keys 50, 53, 54**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptDataBuilder.java:444-503,560-571`
  - Symbol: `ScriptDataBuilder.changedParameters`, `ScriptDataBuilder.paramValue`, `ScriptDataBuilder.costModelsData`
  - Confirming reads: 2
  - Failure: First, `PParamUpdateGrammar` accepts parameter update keys and `cost_models` language keys in any wire order, whereas upstream `cardano-ledger` (`Cardano/Ledger/Conway/PParams.hs:193-199,806-840`) emits `ChangedParameters` in fixed ascending `eraPParams` parameter-tag order and `CostModels` (`Map Language CostModel`) in ascending `Language` key order; `ScriptDataBuilder.changedParameters` (`:444-460`) and `costModelsData` (`:560-571`) preserve wire order. Second, `ScriptDataBuilder.paramValue` (`:462-503`) has no cases for Peras non-integer keys `50` (`perasHealingFactor`, `PositiveInterval` ratio), `53` (`perasBootstrapRound`, `StrictMaybe Word32` nullable uint), or `54` (`perasQuorumThresholdSafetyMargin`, `UnitInterval` ratio), falling into `default -> iBig(r.readBigInteger())` and throwing `CborException`.
  - Impact: Phase-2 script evaluation divergence on governance parameter-update proposals whose wire map keys are not sorted ascending or that update Peras parameters 50, 53, or 54.
  - Hunter evidence: Live JDK 25 probe (`InitialCandidateProbe.java` -> `initial.log`) confirmed `changedParameters` preserves `[1, 0]` wire order and throws `CborException: Expected integer or bignum, got major type 6 (ai=30)` on Peras key 50.
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptDataBuilder.java:444-503,560-571`: Confirmed `entries` in `changedParameters` and `langs` in `costModelsData` are encoded in wire iteration order without sorting by key, and `paramValue` lacks cases for keys `50`, `53`, and `54`.
  - Reason: Sorting `entries` by ascending parameter tag in `changedParameters`, sorting `langs` by ascending language key in `costModelsData`, and handling keys `50` and `54` via `ratioListData(r)` and key `53` (`null` -> `Constr 1 []` / `None` or `uint` -> `iBig` as appropriate for `StrictMaybe Word32` `ToData`) aligns `ScriptDataBuilder` with `cardano-ledger`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT3-5. [high] [security] `DijkstraLedgerValidator.requireAggregateConservation` skips exact ADA conservation when any sub-transaction registers a pool**
  - Status: Open — Confirmed
  - Shard: `ledger-dijkstra`
  - Location: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:2095-2156`
  - Symbol: `DijkstraLedgerValidator.requireAggregateConservation`
  - Confirming reads: 2
  - Failure: In `DijkstraLedgerValidator.requireAggregateConservation` (`DijkstraLedgerValidator.java:2095-2156`), line 2099 sets `boolean poolDepositsPriced = !subPoolRegistration && certState != null && pparams != null;`, and line 2131 branches on `if ((parentPoolRegistration || subPoolRegistration) && !poolDepositsPriced)` to enforce only `consumed.compareTo(produced) >= 0` (`:2132`) and return early (`:2148`). Even when `certState` and `pparams` are wired, any `PoolRegister` certificate inside a sub-transaction forces `poolDepositsPriced = false`, skipping `newPoolDeposits` pricing for sub-transactions and bypassing the exact `consumed.equals(produced)` check (`:2150`).
  - Impact: Phase-1 consensus split: a Dijkstra transaction whose sub-transaction carries a `PoolRegister` certificate is accepted by `cardano-bean` without paying the 500 ADA `poolDeposit` (for a new pool) or when burning arbitrary excess ADA (`consumed > produced`), whereas `cardano-node` (`Cardano/Ledger/Dijkstra/Rules/Utxo.hs:381`, `Cardano/Ledger/Dijkstra/UTxO.hs:166-195` `produced`) prices pool deposits across the top transaction and all sub-transactions and enforces `consumedValue == producedValue`.
  - Hunter evidence: Live JDK 25 probe (`SubPoolDepositProbe.java` -> `sub-pool-result.log`) confirmed `DijkstraLedgerValidator` accepts sub-transaction `PoolRegister` with `paid=0`, `paid=499999999`, `paid=500000000`, and `paid=500000001` under both W36 and W42 with `certState` and `pparams` configured.
  - Verifier `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:2095-2156`: Confirmed `poolDepositsPriced` is negated by `!subPoolRegistration` (`:2099`) and `newPoolDeposits` (`:2102`) is computed only on `parent`, causing `:2131-2148` to check only `consumed >= produced` without sub-tx pool deposits.
  - Reason: Computing `newPoolDeposits` across `allLevels(parent, subs)` sequentially (tracking newly registered pool hashes across levels so a pool first registered in an earlier level is treated as a re-registration in a later level, matching `produced` in `Cardano/Ledger/Dijkstra/UTxO.hs:166-195`) and setting `poolDepositsPriced = certState != null && pparams != null` enforces exact `consumed.equals(produced)` conservation across all levels.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT3-6. [high] [security] `DijkstraLedgerValidator` omits `requireCollateralInputsResolve` when neither parent nor sub-transactions carry redeemers**
  - Status: Open — Confirmed
  - Shard: `ledger-dijkstra`
  - Location: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:985-1007,1408-1410,2480-2482`
  - Symbol: `DijkstraLedgerValidator.validate`, `DijkstraLedgerValidator.validateWithSubTransactions`, `DijkstraLedgerValidator.requireLevelAdmissionRules`
  - Confirming reads: 2
  - Failure: Upstream `dijkstraUtxoTransition` (`Cardano/Ledger/Dijkstra/Rules/Utxo.hs:354-360`) unconditionally runs `Shelley.validateBadInputsUTxO originalUtxo allInputs` where `allInputs` includes `CollInputsOf txTop`. On the single-level `phase2Valid = true` path, `LedgerValidator.applyTransaction` (`LedgerValidator.java:3894-3899`) covers this when `redeemers` is empty via `requireCollateralInputsResolve(tx)` (`L-COLW`). However, `DijkstraLedgerValidator.requireLevelAdmissionRules` (`:2480-2482`) and `validateWithSubTransactions` (`:1408-1410`) only call `requireCollateralRules` when `parentWits` or a sub-transaction has redeemers, omitting `requireCollateralInputsResolve(parentConway)` when no level has redeemers (and on the single-level `!phase2Valid` path when `redeemers` is empty).
  - Impact: Phase-1 consensus split: a multi-level Dijkstra transaction (or single-level `!phase2Valid` Dijkstra transaction) with no redeemers that declares a nonexistent `collateral_inputs` (key 13) entry is accepted by `cardano-bean` but rejected by `cardano-node` with `BadInputsUTxO`.
  - Hunter evidence: Source trace of `DijkstraLedgerValidator.java:985-1007,1408-1410,2480-2482` against `Cardano/Ledger/Dijkstra/Rules/Utxo.hs:354-360` and `LedgerValidator.java:3894-3899` confirmed `requireCollateralInputsResolve` is never reached when `redeemers` is empty on those paths.
  - Verifier `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:985-1007,1408-1410,2480-2482`: Confirmed `resolveInputs` (`:3336-3338`) silently skips missing collateral inputs and neither `requireCollateralRules` nor `requireCollateralInputsResolve` is called when `parentWits.redeemers().isEmpty()` and `!anySubTransactionHasRedeemers(subs)` (or on `:985-994` when `witnessSet.redeemers().isEmpty()`).
  - Reason: Exposing `requireCollateralInputsResolve` on `LedgerValidator` and invoking it in `DijkstraLedgerValidator` whenever `topLevel` does not run `requireCollateralRules` (i.e. on the single-level `!phase2Valid` path when `witnessSet.redeemers().isEmpty()`, and in `validateWithSubTransactions` when `parentWits.redeemers().isEmpty() && !anySubTransactionHasRedeemers(subs)`) closes the `BadInputsUTxO` gap without changing precedence when `requireCollateralRules` runs.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON3-1. [high] [security] `NonSegregatedBlockBody.decode` and `ConwayBlockBody.decodeNonSegregated` reject valid indefinite-length 3/4-element CBOR block bodies**
  - Status: Open — Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/NonSegregatedBlockBody.java:53-112`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java:638-675`
  - Symbol: `NonSegregatedBlockBody.decode`, `ConwayBlockBody.decodeNonSegregated`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger` (`Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:266-277`) decodes a Dijkstra `BlockBody` via `decodeRecordNamed "BlockBody" (const 3)`, which in `cardano-ledger-binary` accepts both definite-length (`0x83`) and indefinite-length (`0x9f ... 0xff`) 3-element CBOR arrays (and `FetchedBlockVerifier.verify` accepts `9f80f6f6ff`). However, `NonSegregatedBlockBody.decode` (`NonSegregatedBlockBody.java:58-68`) and `ConwayBlockBody.decodeNonSegregated` (`ConwayBlockBody.java:646-656`) require `arity == 3 || arity == 4` and reject `arity < 0` (`got an indefinite-length array`).
  - Impact: Consensus availability / block-adoption split: a peer block in the Dijkstra era encoded with a legal indefinite-length outer `block_body` array passes `FetchedBlockVerifier` (`block_body_hash` matches) but is rejected by `BlockValidator` with `ConwayBlockBody.DecodeException: Dijkstra block_body must be a definite 3-element ... got an indefinite-length array`.
  - Hunter evidence: Live JDK 25 probe (`IndefiniteBodyProbe.java` -> `indefinite-body-result.txt`) confirmed `FetchedBlockVerifier.verify` accepts a Dijkstra block with body `9f80f6f6ff`, while `ConwayBlockBody.decodeDijkstra` and `BlockValidator.validate` reject it across W36, W41, and W42.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/NonSegregatedBlockBody.java:53-112` and `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java:638-675`: Confirmed both methods check `if (arity != 3 && arity != 4)` after `r.readArrayHeader()` and throw when `arity < 0` (`indefinite-length array`), instead of reading 3 (or 4) elements and consuming the closing `0xff` break byte.
  - Reason: Accepting indefinite-length outer `block_body` arrays (`arity < 0`) in both `NonSegregatedBlockBody.decode` and `ConwayBlockBody.decodeNonSegregated` when they contain 3 or 4 valid elements followed by a closing break (`r.tryReadBreak()`) aligns `cardano-bean` with `decodeRecordNamed` in `cardano-ledger-binary` and `FetchedBlockVerifier`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON3-2. [medium] [security] `BlockPacker` treats enacted zero `maxBlockExUnitsMem` or `maxBlockExUnitsSteps` as unbounded**
  - Status: Open — Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/BlockPacker.java:44-71,197-205`
  - Symbol: `BlockPacker.Limits`, `BlockPacker.hasExUnitLimit`, `BlockPacker.exceedsExUnits`
  - Confirming reads: 2
  - Failure: `BlockPacker.Limits.from(ProtocolParams)` (`BlockPacker.java:65-71`) copies `pp.maxBlockExUnitsMem()` and `pp.maxBlockExUnitsSteps()` directly (`0` when governance enacts `0`), while `Limits.UNBOUNDED` (`:49`) uses `0` as the sentinel for "no limit" and `hasExUnitLimit` (`:197-199`) / `exceedsExUnits` (`:201-205`) check `limits.maxBlockExUnitsMem() != 0` and `limits.maxBlockExUnitsSteps() != 0`.
  - Impact: When protocol parameters set `maxBlockExUnitsMem == 0` or `maxBlockExUnitsSteps == 0`, `BlockPacker.pack` treats that dimension as unbounded and packs Plutus transactions with positive declared `exUnits`, causing the producer to forge invalid blocks that peers reject (`TooManyExUnits`).
  - Hunter evidence: Live JDK 25 probe (`ZeroBlockBudgetProbe.java` -> `zero-block-budget.log`) confirmed `BlockPacker.pack` selects a transaction with `exUnits=(1, 1)` under `Limits(100000, 0, 0)`, `Limits(100000, 0, 10)`, and `Limits(100000, 10, 0)`.
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/BlockPacker.java:44-71,197-205`: Confirmed `Limits.UNBOUNDED` uses `(0, 0, 0)` and `exceedsExUnits` checks `!= 0`, whereas `LedgerValidator` and `BlockValidator` enforce `maxBlockExUnits >= 0` (`0` means zero execution units allowed, and `< 0` means unbounded).
  - Reason: Using `-1L` (`< 0`) as the unbounded sentinel in `BlockPacker.Limits.UNBOUNDED` (while clamping negative explicit constructor arguments to `-1L` and keeping `>= 0` as an active limit in `hasExUnitLimit` / `exceedsExUnits`, with `new Limits(maxBodyBytes, 0, 0)` in the 1-arg constructor using `-1L` for exUnits so legacy size-only callers remain unbounded on exUnits) ensures enacted `0` block execution unit budgets from `Limits.from(ProtocolParams)` or explicit 3-arg `Limits` reject positive-exUnit transactions.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON3-3. [medium] [security] `PeerHeaderValidator.verifyAndApply` treats a settled empty `PoolDistribution` as unavailable**
  - Status: Open — Confirmed
  - Shard: `node-validation`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:740-747`
  - Symbol: `PeerHeaderValidator.verifyAndApply`
  - Confirming reads: 2
  - Failure: In `PeerHeaderValidator.verifyAndApply` (`PeerHeaderValidator.java:740-747`), `boolean distributionInForce = !livePd.get().pools().isEmpty();` conflates an unavailable `PoolDistribution` (`livePd.get() == null` or `livePd.get() == PoolDistribution.EMPTY` sentinel when not yet seeded) with a settled `PoolDistribution` whose `pools()` map is legitimately empty (`totalActiveStake == 0` / no active stake pools). When `pools().isEmpty()`, `distributionInForce` is `false`, so both `issuerAbsent` (`VRFKeyUnknown`, `:771`) and `checkLeaderValue` (`:786`) are skipped.
  - Impact: In an epoch where the settled mark/set/go stake snapshot has zero active pools, `PeerHeaderValidator` skips `VRFKeyUnknown` and TPraos/Praos leadership verification instead of rejecting headers forged by unregistered pools.
  - Hunter evidence: Source trace of `PeerHeaderValidator.java:740-795` confirmed `distributionInForce` is false whenever `livePd.get().pools().isEmpty()`, bypassing `issuerAbsent` (`:771`) and `checkLeaderValue` (`:786`).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/PeerHeaderValidator.java:740-795`: Confirmed `PeerHeaderValidator` initializes `livePd` to `PoolDistribution.EMPTY` (`:427`) when no distribution is supplied, and `:747` checks `!livePd.get().pools().isEmpty()` instead of distinguishing the unconfigured `PoolDistribution.EMPTY` reference from a supplied/settled distribution (`pd != null && pd != PoolDistribution.EMPTY`, or an explicit `distributionConfigured` / `settled` check).
  - Reason: Distinguishing an unconfigured `PoolDistribution.EMPTY` sentinel (`pd != PoolDistribution.EMPTY`) or settled epoch distribution from an actually supplied empty `new PoolDistribution(Map.of(), BigInteger.ZERO)` ensures `distributionInForce` remains `true` when an empty pool distribution is explicitly supplied/settled while keeping unseeded tests (`PoolDistribution.EMPTY`) working.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET3-1. [high] [security] `Mux` node-wide `MuxIngressBudget` never releases bytes when `MuxChannel.compact()` drains a channel without a new inbound SDU**
  - Status: Open — Confirmed
  - Shard: `network-mux`
  - Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:788-806`, `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:827-857`
  - Symbol: `Mux.ingressLoop`, `MuxChannel.compact`
  - Confirming reads: 2
  - Failure: `Mux.ingressLoop` (`Mux.java:788-806`) updates the connection's reservation in the node-wide `MuxIngressBudget` (`sharedIngress.update(sharedReported, total)`, `:795`) only when an inbound SDU frame arrives (and releases `sharedReported` in `close()`). When a mini-protocol thread drains buffered bytes from a `MuxChannel`, `MuxChannel.compact()` (`MuxChannel.java:827-857`) decrements channel-local `bufferedBytes` (`:850`) without notifying `Mux` or updating `sharedIngress`.
  - Impact: Remote peers that send a single burst of ingress data, let the local protocol threads drain it completely (`bufferedBytes == 0`), and then remain idle keep their peak `sharedReported` bytes pinned in `MuxIngressBudget` indefinitely; across idle connections this exhausts the 256 MiB node-wide budget and causes `Mux.ingressLoop` to tear down healthy active connections with `Mux node-wide ingress buffer limit exceeded`.
  - Hunter evidence: Source trace of `Mux.java:788-806` and `MuxChannel.java:827-857` confirmed `sharedIngress.update` is only called inside `Mux.ingressLoop` upon new SDU arrival, never when `MuxChannel.compact()` drains `bufferedBytes`.
  - Verifier `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:788-806` and `network-mux/src/main/java/com/zw3rk/bean/network/mux/MuxChannel.java:827-857`: Confirmed `MuxChannel.compact()` has no callback to `Mux` to release drained bytes from `sharedIngress`.
  - Reason: Wiring a drain callback from `MuxChannel.compact()` to `Mux` (synchronized with `sharedIngress` / `sharedReported` updates so drained bytes immediately reduce the connection's reservation in `MuxIngressBudget`) ensures idle connections with empty channel buffers hold `0` bytes in `MuxIngressBudget`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET3-2. [medium] [security] `LocalStateQueryServer` and `LocalStateQueryDispatcher` do not retain an acquired ledger snapshot across queries**
  - Status: Open — Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localstatequery/LocalStateQueryServer.java:82-163`, `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java:901-942`
  - Symbol: `LocalStateQueryServer.run`, `LocalStateQueryDispatcher.acquire`
  - Confirming reads: 2
  - Failure: Upstream `ouroboros-consensus` (`Ouroboros/Consensus/MiniProtocol/LocalStateQuery/Server.hs:47-81`) acquires a point-pinned `ReadOnlyForker` on `MsgAcquire` / `MsgReAcquire` and answers every `MsgQuery` in the `Acquired` state against that pinned view until `MsgReAcquire` or `MsgRelease`. In `cardano-bean`, `LocalStateQueryServer.run` (`LocalStateQueryServer.java:82-163`) stores only `boolean acquired = true` and `LocalStateQueryDispatcher.acquire` (`LocalStateQueryDispatcher.java:901-926`) only checks whether `point` matches `state.tip()` at `Acquire` time; every subsequent `MsgQuery` reads live mutable `state` as the node advances or rolls back.
  - Impact: An N2C client that acquires a specific point (or volatile/immutable tip) and issues multiple queries in one `Acquired` session receives answers (`GetChainPoint`, `GetCBOR`/`GetLedgerConfig`, `GetUTxOByAddress`, etc.) from different ledger states if a block is adopted or rolled back between queries.
  - Hunter evidence: Live JDK 25 probe (`LsqAcquireProbe.java` -> `lsq-result.txt`) confirmed that after `Acquire(slot=100)` -> `Acquired`, three `GetChainPoint` queries within the same session return `slot=100`, `slot=101`, and `slot=99` as the live tip changes without any `ReAcquire`.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localstatequery/LocalStateQueryServer.java:82-163` and `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java:901-942`: Confirmed neither `LocalStateQueryServer` nor `LocalStateQueryDispatcher` pins or snapshots the acquired `NodeQueryState` across `MsgQuery` calls between `Acquire`/`ReAcquire` and `Release`.
  - Reason: Capturing a per-session pinned `NodeQueryState` snapshot (or session-scoped `LocalStateQueryDispatcher` / `QueryHandler` bound at `Acquire` and refreshed only on `ReAcquire`, cleared on `Release`/`Done`,including when `AcquireVolatileTip` / `AcquireImmutableTip` is used) ensures all queries within a single `Acquired` session observe a consistent point and ledger view.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **STO3-1. [medium] [security] `PinnedHttpsTransport` allows unbounded `1xx` interim responses and unbounded chunked trailer headers**
  - Status: Open — Confirmed
  - Shard: `node-mithril`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/mithril/PinnedHttpsTransport.java:251-264,475-488`
  - Symbol: `PinnedHttpsTransport.readHead`, `PinnedHttpsTransport.ChunkedInput.nextChunk`
  - Confirming reads: 2
  - Failure: In `PinnedHttpsTransport.readHead` (`PinnedHttpsTransport.java:251-264`), the `while (true)` loop over `1xx` interim responses resets `headerBytes = 0` and `headerLines = 0` on every iteration with no cap on the number of `1xx` interim responses or aggregate header bytes across the response head. Furthermore, in `ChunkedInput.nextChunk` (`:475-488`), after the `0`-length terminating chunk, the trailer loop `while (!readLine(in, MAX_LINE_BYTES).isEmpty())` reads an unbounded number of trailer lines without a line-count or aggregate byte cap.
  - Impact: A hostile or compromised Mithril aggregator/CDN endpoint can hold a bootstrap/download thread indefinitely or force unbounded header parsing by streaming endless `100 Continue` / `103 Early Hints` responses or endless chunked trailer lines.
  - Hunter evidence: Source trace of `PinnedHttpsTransport.java:251-264,475-488` confirmed `readHead` loops on `status >= 100 && status < 200` with fresh per-block counters and `ChunkedInput.nextChunk` loops over trailer lines with only a per-line `MAX_LINE_BYTES` check.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/mithril/PinnedHttpsTransport.java:251-264,475-488`: Confirmed `readHead` has no cap on interim `1xx` responses or cumulative header bytes/lines across interim blocks, and `ChunkedInput.nextChunk` has no cap on trailer lines or trailer bytes.
  - Reason: Bounding `readHead` by cumulative `headerBytes <= MAX_HEADER_BYTES` and `headerLines <= MAX_HEADER_LINES` across all `1xx` interim responses (plus a small `MAX_INTERIM_RESPONSES` cap, e.g. 8) and enforcing `MAX_HEADER_LINES` and `MAX_HEADER_BYTES` on chunked trailers in `ChunkedInput.nextChunk` closes both unbounded header-parsing loops.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

---

## Round 4 Audit Findings (2026-10-23, Codex Sol & Astra `xhigh`)

- [x] **PLT4-1. [medium] [security] Dijkstra `Rewards.optimalRewardExact`, `RewardParams`, `SnapshotLoader`, and `EnactedParamUpdate` ignore `maxPledgeLeverage` (CIP-50, key 38)**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Rewards.java:200-210`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/RewardsCalculator.java:239-241`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/RewardParams.java:29`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/SnapshotLoader.java:375-384`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/EnactedParamUpdate.java:46-52,76-87`
  - Symbol: `Rewards.optimalRewardExact`, `RewardParams`, `SnapshotLoader.rewardParamsFromArray`, `EnactedParamUpdate`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger` (`Cardano/Ledger/State/SnapShots.hs:141-166`, `Cardano/Ledger/Shelley/Rewards.hs:361,385`) threads `pp ^. ppMaxPledgeLeverageL` (protocol parameter key 38 in Dijkstra) into `maxPool'`, capping `sigma'` at `min(sigma, z0, maxPledgeLeverage * pR)` when `maxPledgeLeverage` is `SJust l`. In `cardano-bean`, `RewardParams`, `SnapshotLoader.rewardParamsFromArray`, `EnactedParamUpdate`, and `Rewards.optimalRewardExact` omit `maxPledgeLeverage` and always compute `sigma' = min(sigma, z0)`.
  - Impact: On any Dijkstra network where `maxPledgeLeverage` (key 38) is set and a pool's relative stake exceeds `maxPledgeLeverage * pR`, `cardano-bean` over-pays the pool's optimal reward compared to the Haskell reference ledger, diverging on epoch-boundary reward snapshots and treasury residuals.
  - Hunter evidence: Live JDK 25 probe (`R4PledgeLeverageProbe.java` -> `r4-pledge-leverage-result.log`) confirmed `Rewards.optimalReward` ignores `maxPledgeLeverage = 10` (`sigma=0.05, pR=0.001, z0=0.01`, returning `10,101,009` instead of the CIP-50 `maxPledgeLeverage`-capped `10,000,999`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Rewards.java:200-210`: Confirmed `optimalRewardExact` only caps `sigmaPrime` by `z0` (`1 / k`), and neither `RewardParams`, `SnapshotLoader.rewardParamsFromArray`, nor `EnactedParamUpdate` extracts key 38 (`maxPledgeLeverage`).
  - Reason: Adding an optional `Ratio maxPledgeLeverage` (`null` when unset/Conway, preserving existing constructors as delegating overloads) to `RewardParams`, parsing key 38 in `EnactedParamUpdate` and `SnapshotLoader.rewardParamsFromArray`, capping `sigmaPrime` by `min(sigmaPrime, maxPledgeLeverage * pR)` in `Rewards.optimalRewardExact` when `maxPledgeLeverage != null`, and clamping the resulting reward at `Math.max(0L, ...)` (so `cardano-bean` is also immune to `UPSTREAM-LEDGER-1` when `maxPledgeLeverage < 1`) aligns Dijkstra reward calculation with `cardano-ledger`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT4-2. [medium] [security] `EnactedParamUpdate` and `LedgerState.applyEnactedParameterUpdates` ignore enacted `poolDeposit` (key 6) updates**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/EnactedParamUpdate.java:46-52,119-138`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:1195-1201,1515-1524,2922-2952`
  - Symbol: `EnactedParamUpdate`, `LedgerState.applyEnactedParameterUpdates`
  - Confirming reads: 2
  - Failure: When a governance action updates protocol parameter key `6` (`poolDeposit`), `LedgerState.applyEnactedParameterUpdates` (`LedgerState.java:2922-2952`) merges the raw CBOR map into `currentPParamsBytes` (so `BlockValidator`'s `PParams` sees the new `poolDeposit`), but `EnactedParamUpdate` does not extract key `6` and `LedgerState.poolDeposit` (`:1519`) is never updated from its bootstrap value (`500_000_000L`). When a brand-new stake pool registers after the enactment, `LedgerState.rememberPoolDeposit` (`:1197-1198`) records the stale `this.poolDeposit` into `poolDeposits`.
  - Impact: Any new pool registered after a governance change to `poolDeposit` is recorded with the pre-enactment deposit in `LedgerState.poolDeposits`, causing `POOLREAP` on pool retirement to refund the wrong deposit amount and corrupt `utxoDeposited` / reward account balances.
  - Hunter evidence: Live JDK 25 probe (`R4PoolDepositChangeProbe.java` -> `r4-pool-deposit-change-result.log`) confirmed that after enacting `{6: 400_000_000}` and registering a new pool, `LedgerState.poolDeposit(poolId)` still records `500_000_000L`.
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/EnactedParamUpdate.java:46-52,119-138` and `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java:1195-1201,1515-1524,2922-2952`: Confirmed `EnactedParamUpdate` extracts `keyDeposit` (key 5), `govActionDeposit` (key 29), and `drepDeposit` (key 30), but omits `poolDeposit` (key 6), and `LedgerState.applyEnactedParameterUpdates` never updates `this.poolDeposit`.
  - Reason: Adding `OptionalLong poolDeposit` to `EnactedParamUpdate` (extracted from key `6` in `fromMapBytes` and index `6` in `fromServedPParamsArray`, with a delegating constructor for backwards compatibility) and updating `this.poolDeposit = u.poolDeposit().getAsLong()` in `LedgerState.applyEnactedParameterUpdates` keeps `LedgerState.poolDeposit` in sync with enacted protocol parameters.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT4-3. [high] [security] `BuiltinBls.blsG1MultiScalarMul` and `blsG2MultiScalarMul` omit 4096-bit scalar bounds check on unpaired scalar suffixes**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinBls.java:249-288`
  - Symbol: `BuiltinBls.blsG1MultiScalarMul`, `BuiltinBls.blsG2MultiScalarMul`
  - Confirming reads: 2
  - Failure: Upstream `plutus-core` (`PlutusCore/Crypto/BLS12_381/G1.hs:191-194` and `G2.hs`) evaluates `if any msmScalarOutOfBounds ss then Left ScalarOutOfBounds else Right $ foldl' ... (zip ss points)`, checking the 4096-bit signed scalar bound on every element of `scalars` before zipping with `points`. In `BuiltinBls.blsG1MultiScalarMul` (`BuiltinBls.java:256-263`) and `blsG2MultiScalarMul` (`:276-283`), `int n = Math.min(scalars.elements().size(), points.elements().size())` is computed first and `checkMsmScalarBound` is only run for `i < n`.
  - Impact: Phase-2 consensus split: when `scalars.size() > points.size()` and an unpaired trailing scalar is outside `[-2^4095, 2^4095 - 1]` (for example `scalars = [2^4096], points = []`), `cardano-bean` succeeds and returns the identity point while the Haskell CEK machine fails with `ScalarOutOfBounds`.
  - Hunter evidence: Live JDK 25 probe (`MsmListConformance.java` -> `msm-list.log`) confirmed `bls12_381_G1_multiScalarMul([2^4096], [])` and `bls12_381_G2_multiScalarMul([2^4096], [])` succeed in `cardano-bean` instead of throwing `CekException`.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinBls.java:249-288`: Confirmed both `blsG1MultiScalarMul` and `blsG2MultiScalarMul` bound the loop at `n = Math.min(scalars.elements().size(), points.elements().size())`, skipping `constInteger` and `checkMsmScalarBound` for all elements of `scalars.elements()` at index `>= n`.
  - Reason: Validating `constInteger` and `checkMsmScalarBound` across all elements of `scalars.elements()` (and `constBlsG1`/`constBlsG2` across `points.elements()`) before truncating to `n = Math.min(scalars.elements().size(), points.elements().size())` aligns `BuiltinBls` with `plutus-core`'s eager list conversion and `any msmScalarOutOfBounds ss` check.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON4-1. [medium] [security] `EbFoldingBlockSink.observeCertificate` does not restore `LeiosSeatEvidenceBook` when a rolled-back `CertRB` is re-adopted within the `LeiosCertObservation` cache**
  - Status: Open — Confirmed
  - Shard: `node-leios`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:994-1002,1268-1272`, `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosCertObservation.java:42-68`, `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosLedgerCertVerifier.java:154-163,180-184`
  - Symbol: `EbFoldingBlockSink.observeCertificate`, `EbFoldingBlockSink.rollbackTo`, `LeiosCertObservation`
  - Confirming reads: 2
  - Failure: `EbFoldingBlockSink.observeCertificate` (`EbFoldingBlockSink.java:1268-1272`) invokes `certVerifier.verify(...)` inside the memoized supplier passed to `certObservation.observe(...)`. As a side effect of `verify`, `LeiosLedgerCertVerifier` records signer seat evidence into `LeiosSeatEvidenceBook` (`:154-163`). On rollback, `EbFoldingBlockSink.rollbackTo` (`:994-1002`) calls `seatEvidenceBook.rollbackAbove(slot)` to remove seat evidence from rolled-back slots, but `LeiosCertObservation` retains its 512-entry `(slot, blockHash, ebHash)` cache. If the same `CertRB` is re-applied after rollback, `certObservation.observe` returns the cached `VALID` entry without running `certVerifier.verify`, leaving `LeiosSeatEvidenceBook` missing that block's seat evidence.
  - Impact: Subsequent Leios certificates or local producer quorum tallies that rely on persistent seat evidence from the re-adopted `CertRB` fail verification or cannot assemble a compact certificate.
  - Hunter evidence: Source trace of `EbFoldingBlockSink.java:994-1002,1268-1272`, `LeiosCertObservation.java:42-68`, and `LeiosLedgerCertVerifier.java:154-163,180-184` confirmed `seatEvidenceBook.rollbackAbove` is called on rollback without invalidating `certObservation` entries above the rollback slot.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/EbFoldingBlockSink.java:994-1002,1268-1272` and `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosCertObservation.java:42-68`: Confirmed `LeiosCertObservation` has no rollback invalidation method, so re-observing a rolled-back `CertRB` hits the cache and skips `seatEvidence.recordCertRb`.
  - Reason: Adding `rollbackAbove(long slot)` (and `clear()` on `GenesisPoint`) to `LeiosCertObservation` to evict cached entries with `key.slot() > slot` and calling it from `EbFoldingBlockSink.rollbackTo` ensures re-adopted `CertRB` blocks re-run `certVerifier.verify` and restore their `LeiosSeatEvidenceBook` entries.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON4-2. [medium] [security] `LeiosProducerService.RbContext` does not retry certificate assembly when immutable seat evidence advances after quorum votes arrive**
  - Status: Open — Confirmed
  - Shard: `node-leios`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java:1297-1301,1365-1377,1404-1444`
  - Symbol: `LeiosProducerService.RbContext.certifyFor`
  - Confirming reads: 2
  - Failure: `RbContext.finalizeIfQuorum(true)` (`LeiosProducerService.java:1404-1434`) calls `tally.certificate(evidence)` only when a new vote is added in `addVote` or `seedTally`. `LeiosProducerWiring.immutableSeatEvidence` filters `LeiosSeatEvidenceBook` to `CertRB`s at or below the current `immutableTipSlot`. If quorum votes using a persistent seat index arrive while the evidence `CertRB` is still volatile (`ev.rbSlot() > immutableTipSlot`), `tally.certificate(evidence)` returns `Optional.empty()`. When the immutable tip later advances past `ev.rbSlot()` without any new vote arriving, `RbContext.certifyFor` (`:1436-1444`) simply returns `Optional.ofNullable(cert)` (`null`) without re-invoking `finalizeIfQuorum(true)`.
  - Impact: A Leios producer that reaches vote quorum before the referenced seat-evidence `CertRB` settles into the immutable prefix permanently misses assembling the certificate for that EB unless an extra post-quorum vote happens to arrive later.
  - Hunter evidence: Source trace of `LeiosProducerService.java:1297-1301,1365-1377,1404-1444` and `LeiosProducerWiring.java:463-489` confirmed `finalizeIfQuorum(true)` is never retried in `certifyFor` once `tally.hasQuorum()` is true and `cert == null`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java:1404-1444`: Confirmed `certifyFor` only checks `cert == null` and returns `Optional.empty()` instead of retrying `finalizeIfQuorum(true)` when `cert == null && tally != null && tally.hasQuorum()`.
  - Reason: Retrying `finalizeIfQuorum(true)` inside `RbContext.certifyFor` whenever `cert == null && tally != null && tally.hasQuorum()` allows newly settled immutable seat evidence to complete certificate assembly on demand at forge time.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON4-3. [high] [security] AB/BA lock-order inversion between `LeiosLedgerCertVerifier.committeeFor` and `LedgerStateTracker` epoch-boundary observer**
  - Status: Open — Confirmed
  - Shard: `node-leios`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosLedgerCertVerifier.java:223-246`, `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosBootWiring.java:668-699`, `consensus/src/main/java/com/zw3rk/bean/consensus/LedgerStateTracker.java:1320-1323`
  - Symbol: `LeiosLedgerCertVerifier.committeeFor`, `LeiosLedgerCertVerifier.currentEpochSeatCount`
  - Confirming reads: 2
  - Failure: `LeiosLedgerCertVerifier.committeeFor(long epoch)` (`LeiosLedgerCertVerifier.java:223`) is `synchronized` on the `LeiosLedgerCertVerifier` monitor and calls `committeeProvider.apply(epoch)` (`:228`), which in `LeiosBootWiring` (`:668-693`) calls `ledgerTracker.poolStakeDistributionForEpoch(epoch)` / `vrfKeyHashByPoolForEpoch(epoch)` (`synchronized` on `LedgerStateTracker`), establishing lock order `LeiosLedgerCertVerifier -> LedgerStateTracker` (invoked on the `mem-report` thread via `FoldSinkStage.java:446` -> `EbFoldingBlockSink.certCacheCurrentEpochSize` -> `LeiosLedgerCertVerifier.currentEpochSeatCount`). Conversely, when `LedgerStateTracker.applyBlock` crosses an epoch boundary while holding the `LedgerStateTracker` monitor, it invokes the registered epoch observer (`LedgerStateTracker.java:1320-1323` -> `LeiosBootWiring.java:696-699`), which calls `v.warm(enteredEpoch)` -> `committeeFor(epoch)`, acquiring `LeiosLedgerCertVerifier` while holding `LedgerStateTracker` (`LedgerStateTracker -> LeiosLedgerCertVerifier`).
  - Impact: Concurrent execution of `mem-report` (or any caller of `LeiosLedgerCertVerifier.committeeFor` on a cache miss) with an epoch-boundary block application in `LedgerStateTracker` can deadlock both threads in an AB/BA monitor cycle, wedging block folding and consensus progression.
  - Hunter evidence: Source trace of `LeiosLedgerCertVerifier.java:223-246`, `LeiosBootWiring.java:668-699`, `FoldSinkStage.java:446`, and `LedgerStateTracker.java:1320-1323` confirmed the opposite lock acquisition orders `verifier -> tracker` and `tracker -> verifier`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosLedgerCertVerifier.java:223-246`: Confirmed `committeeFor` and `currentEpochSeatCount` are `synchronized` instance methods and `committeeFor` calls `committeeProvider.apply(epoch)` while holding `this`.
  - Reason: Narrowing synchronization in `LeiosLedgerCertVerifier` so `committeeFor(long epoch)` checks `cachedEpoch == epoch` under `synchronized (this)`, invokes `committeeProvider.apply(epoch)` outside `synchronized (this)` on a cache miss, and stores the computed `LeiosSortitionCommittee` under `synchronized (this)` breaks the `verifier -> tracker` lock edge completely.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON4-4. [medium] [security] `BlockHierarchyJudge.validatorFor` drops `epochOfSlot` context required for `PoolRetirement` epoch-bound validation**
  - Status: Open — Confirmed
  - Shard: `node-validation`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/BlockHierarchyJudge.java:439-463`, `node-app/src/main/java/com/zw3rk/bean/node/BlockValidator.java:1671-1673`
  - Symbol: `BlockHierarchyJudge.validatorFor`
  - Confirming reads: 2
  - Failure: `DijkstraLedgerValidator` (`:365-367, 614, 2456`) calls `levelValidator.requirePoolRetirementEpoch(level, slot)`, which in `LedgerValidator.requirePoolRetirementEpoch` (`:4398-4404`) immediately returns without checking `retireEpoch <= currentEpoch` or `retireEpoch > currentEpoch + eMax` when `epochOfSlot == null`. While `BlockValidator.openLeg` (`BlockValidator.java:1671-1673`) wires `validator.setEpochOfSlot(epochOfSlot)` on its Conway `LedgerValidator`, `BlockHierarchyJudge.validatorFor` (`BlockHierarchyJudge.java:439-463`) constructs a fresh `LedgerValidator` and `DijkstraLedgerValidator` without setting `epochOfSlot`.
  - Impact: On the Dijkstra block-hierarchy validation path (`BlockHierarchyJudge`), `PoolRetirement` certificates with invalid retirement epochs (`<= currentEpoch` or `> currentEpoch + eMax`) bypass `requirePoolRetirementEpoch` when `enforceRegistrationRules` is active.
  - Hunter evidence: Source trace of `BlockHierarchyJudge.java:439-463`, `DijkstraLedgerValidator.java:365-367,614,2456`, and `LedgerValidator.java:4398-4404` confirmed `BlockHierarchyJudge` never wires `epochOfSlot` into `LedgerValidator` or `DijkstraLedgerValidator`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/BlockHierarchyJudge.java:439-463`: Confirmed `BlockHierarchyJudge` has no `epochOfSlot` field and `validatorFor` leaves `epochOfSlot` null on both `validator` and `dijkstra`.
  - Reason: Threading `LongUnaryOperator epochOfSlot` into `BlockHierarchyJudge` (preserving existing constructors by delegating with `null` and wiring `epochOfSlot` from `BlockValidator`) and calling `validator.setEpochOfSlot(epochOfSlot)` and `dijkstra.setEpochOfSlot(epochOfSlot)` in `BlockHierarchyJudge.validatorFor` restores `PoolRetirement` epoch-bound validation on the Dijkstra hierarchy block path.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET4-1. [medium] [security] `Handshake` 32-bit integer narrowing on tag, version, refuse code, and `peerSharing`**
  - Status: Open — Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/Handshake.java:286-348`
  - Symbol: `Handshake.decodeResponse`, `Handshake.decodeVersionData`, `Handshake.decodeRefuseReason`
  - Confirming reads: 2
  - Failure: `Handshake.decodeResponse` (`Handshake.java:286-318`) narrows `long tag = r.readUInt()` via `switch ((int) tag)` (`:289`) and `int version = (int) r.readUInt()` (`:292`); `decodeVersionData` (`:324-334`) narrows `peerSharing = (int) r.readUInt()` (`:330`) without checking `0 <= peerSharing <= 1`; and `decodeRefuseReason` (`:339-364`) narrows `long code = r.readUInt()` via `switch ((int) code)` (`:342`) and `(int) v.readUInt()` (`:347`). Any 64-bit CBOR `uint` whose low 32 bits match `0..2` (or version `14..15`, or `peerSharing` `0..1`) is silently truncated modulo $2^{32}$ instead of being rejected as a malformed handshake payload.
  - Impact: Non-conformant or adversarial CBOR `MsgAcceptVersion` / `MsgRefuse` / `MsgQueryReply` frames with 64-bit integers (`>= 2^32`) are accepted as valid N2N/N2C handshakes in violation of the `ouroboros-network` CDDL schema.
  - Hunter evidence: Live JDK 25 probe (`NetworkProbe.java` -> `network-probe.log`) confirmed `Handshake.decodeResponse` accepts `[0x1_0000_0001, 0x1_0000_000e, [764824073, false, 0x1_0000_0001, false]]` as `Accepted(version=14, peerSharing=1)` and `HandshakeClient.validateAccepted` accepts it.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/Handshake.java:286-348`: Confirmed `tag`, `version`, `peerSharing`, and refuse `code` / `versions` are cast from `long` (`r.readUInt()`) to `int` without range checks.
  - Reason: Validating `long` bounds before narrowing to `int` in `Handshake.decodeResponse` (`tag` in `0..2`, `version` fitting in positive `int`), `decodeVersionData` (`peerSharing` in `0..1` on N2N), and `decodeRefuseReason` (`code` in `0..2`, version numbers fitting in `int`) and throwing `HandshakeException` on out-of-range values prevents silent 32-bit truncation.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET4-2. [medium] [security] `TxSubmission2Client` allows repeated `MsgRequestTxs` for already-served unacknowledged TxIds and unannounced TxIds**
  - Status: Open — Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java:233-238,289-295,324-352`
  - Symbol: `TxSubmission2Client.serve`
  - Confirming reads: 2
  - Failure: In `ouroboros-network` (`Ouroboros.Network.Protocol.TxSubmission2.Direct`), each announced `txId` in the server's unacknowledged window transitions from `announced` to `requested` at most once when requested in `MsgRequestTxs`, and requesting an unknown or already-requested `txId` is a protocol violation (`ProtocolErrorTxIdsNotRequested`). In `TxSubmission2Client.serve` (`TxSubmission2Client.java:324-352`), `outstanding` keeps all announced `Entry` values until acknowledged in a future `MsgRequestTxIds(ackNo)` (`:233-238`), and `serve` neither verifies that every `txId` in `MsgRequestTxs` belongs to the currently announced-and-unrequested set nor marks served entries as already requested.
  - Impact: A remote peer can send `MsgRequestTxs` for unannounced `txIds` without triggering a `ProtocolException`, or repeatedly send `MsgRequestTxs` for the same announced `txIds` without acknowledging them, forcing the node to re-serialize and re-transmit full transaction bodies indefinitely.
  - Hunter evidence: Live JDK 25 probe (`NetworkProbe.java` -> `network-probe.log`) confirmed a server can send two consecutive `MsgRequestTxs([tx0])` with `ack=0` and receive the full 256-byte transaction twice (512 bytes served from 1 announced tx), and can send `MsgRequestTxs([unannounced])` without raising `ProtocolException`.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2Client.java:233-238,289-295,324-352`: Confirmed `serve` simply looks up `outstanding.get(hexKey(id))` without checking whether the `id` was announced and unrequested or removing/marking it once requested.
  - Reason: Tracking announced-and-unrequested multiplicity per `txId` alongside `outstanding` / `outstandingOrder`, throwing `ProtocolException` (and closing the mux) if `MsgRequestTxs` requests a `txId` with zero unrequested announcements or duplicates a `txId` beyond its unrequested count, and decrementing the unrequested count when served enforces the `TxSubmission2` state-machine contract.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **STO4-1. [medium] [security] `LsmUtxoStore.scanLive` re-emits already-visited keys after mid-scan compaction and swallows visitor `IllegalStateException`**
  - Status: Open — Confirmed
  - Shard: `storage`
  - Location: `storage/src/main/java/com/zw3rk/bean/storage/LsmUtxoStore.java:476-522`
  - Symbol: `LsmUtxoStore.scanLive`
  - Confirming reads: 2
  - Failure: `LsmUtxoStore.scanLive` (`LsmUtxoStore.java:476-522`) iterates over the memtable and current `UtxoRun` list in ascending key order, catching `IllegalStateException` when a concurrent compaction closes and unmaps a `UtxoRun` mid-scan and retrying up to 16 times (`:478-520`). Because the retry loop restarts the k-way merge from the first key without tracking the last emitted key, any retry re-invokes `visitor.accept(key, value)` for every live key that was already emitted prior to the compaction exception. Furthermore, `visitor.accept(key, p.value())` (`:509`) runs inside the `try` block, so an `IllegalStateException` thrown by the caller's visitor is mistakenly treated as a reclaimed-run race and retried 16 times.
  - Impact: A compaction occurring during `SnapshotUtxoLsm.wholeCbor` or `byAddress` causes `scanLive` to emit duplicate UTxOs (or double-count byte budgets), and any visitor `IllegalStateException` triggers 16 redundant full scans before propagating.
  - Hunter evidence: Live JDK 25 probe (`LsmScanProbe.java` -> `lsm-scan-probe.log`) confirmed that triggering `compactNow()` after the first key in `scanLive` causes the visitor to receive `[1, 1, 2, 3, 4]` (5 callbacks for 4 live keys), and a visitor throwing `IllegalStateException` is invoked 17 times.
  - Verifier `storage/src/main/java/com/zw3rk/bean/storage/LsmUtxoStore.java:476-522`: Confirmed `scanLive` does not track `lastEmittedKey` across retries and wraps `visitor.accept(key, p.value())` inside the `catch (IllegalStateException reclaimed)` block.
  - Reason: Tracking `byte[] lastEmittedKey = null` across retry attempts in `scanLive`, skipping any merged key with `lastEmittedKey != null && UtxoRun.compareKey(key, lastEmittedKey) <= 0`, and invoking `visitor.accept(key, p.value())` outside the run-reclaimed `catch (IllegalStateException)` block (or rethrowing visitor exceptions immediately) guarantees at-most-once ascending key emission and immediate propagation of visitor exceptions.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

---

## Round 5 Audit Findings (2026-10-23, Codex Sol & Astra `xhigh` + Kimi K2.6)

- [x] **PLT5-1. [high] [security] W42 protocol parameter keys `49–56` missing from `PParamGroups.modifiedGroups` and `Enact.arrayIndexForUpdateKey` when `LeiosPrototype.W42` is armed**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PParamGroups.java:62-65,135-150`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Enact.java:87-88,123-131,149`
  - Symbol: `PParamGroups.modifiedGroups`, `Enact.arrayIndexForUpdateKey`
  - Confirming reads: 2
  - Failure: When `LeiosPrototype.arm(W42)` is active, `PParamUpdateGrammar.useWiderUpdateKeys(true)` permits Dijkstra Peras and reference-input-cost protocol parameter update keys `49..56` (`maxKey = 56`). Upstream `cardano-ledger-505fa722` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:229-299,1008-1121`) classifies keys `49..54` (`dppPerasRoundLength`, `dppPerasC`, `dppPerasK`, `dppPerasL`, `dppPerasTau`, `dppPerasQuorumThresholdSafetyMargin`) as `(NetworkGroup, SecurityGroup)` and keys `55..56` (`dppRefInputsCostPerMultiAssetPolicy`, `dppRefInputsCostPerDatumByte`) as `(EconomicGroup, SecurityGroup)`, mapping them to 54-element protocol-parameter array indices `46..53` (`updateKey - 3`). In `cardano-bean`, `PParamGroups.modifiedGroups` (`PParamGroups.java:135-150`) stops at key `48` and `Enact.arrayIndexForUpdateKey` (`Enact.java:123-131`) returns `-1` for keys `49..56` even when `LeiosPrototype.active().atLeast(LeiosPrototype.W42)`.
  - Impact: On a W42 Dijkstra network, a `ParameterChange` proposal touching only keys `49..56` has an empty `modifiedGroups` set (failing SPO `SECURITY` group threshold classification in `Ratify`), and an enacted `ParameterChange` touching keys `49..56` fails to update indices `46..53` of the 54-element `PParams` array in `Enact.applyPParamUpdatesToArray`.
  - Hunter evidence: Source trace of `PParamGroups.java:62-65,135-150`, `Enact.java:87-88,123-131,149`, and `Cardano/Ledger/Dijkstra/PParams.hs:229-299,1008-1121` confirmed keys `49..56` are accepted by `PParamUpdateGrammar` under W42 (`maxKey = 56`) but omitted from `PParamGroups` and `Enact`.
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/PParamGroups.java:62-65,135-150` and `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Enact.java:87-88,123-131,149`: Confirmed `PParamGroups.modifiedGroups` and `Enact.arrayIndexForUpdateKey` only handle keys up to `48`, while `DijkstraLeiosPParamKeysTest.java:109-173` and `EnactTest.java:176` assert that when `LeiosPrototype.active() == NONE`, keys `49..56` produce empty `modifiedGroups` and `arrayIndexForUpdateKey == -1`.
  - Reason: Gating keys `49..56` on `LeiosPrototype.active().atLeast(LeiosPrototype.W42)` in `PParamGroups.modifiedGroups` (`49..54` -> `NETWORK` + `SECURITY`, `55..56` -> `ECONOMIC` + `SECURITY`) and in `Enact.arrayIndexForUpdateKey` (`49..56` -> `updateKey - 3`, i.e. indices `46..53`, while `Enact.applyPParamUpdatesToArray` applies indices `< result.size()`) aligns W42 `Ratify`/`Enact` with `cardano-ledger-505fa722` while preserving all W41/`NONE` assertions in `DijkstraLeiosPParamKeysTest` and `EnactTest`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-2. [high] [security] `ExMemory` and `BuiltinCostModel` use Variant D–G UTF-8 byte-length measure for Variant A/B/C string builtins**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/ExMemory.java:102-107`, `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCostModel.java:92-98,145-154`, `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CostModel.java:247-252`
  - Symbol: `ExMemory.ofValue`, `BuiltinCostModel.cost`, `CostModel.addBuiltinCost`
  - Confirming reads: 2
  - Failure: Upstream `plutus-core` (`PlutusCore/Default/Builtins.hs:1519-1605` and `PlutusCore/Evaluation/Machine/ExMemoryUsage.hs`) introduced `TextCostedByByteLength` (`utf8ByteLength / 4`, min `1`) only in `BuiltinVersion >= D` (`VARIANT_D..VARIANT_G`, PV 11+); in `VARIANT_A..VARIANT_C` (Alonzo, Vasil, Valentine, and Conway PV 9/10), `appendString`, `equalsString`, and `encodeUtf8` use `ExMemoryUsage Text` = `s.codePointCount(0, s.length())` (number of Unicode characters / `T.length`). In `cardano-bean`, `ExMemory.ofValue(Value.StringValue)` (`ExMemory.java:102-107`) unconditionally computes `(utf8.length - 1) / 8 + 1` or `Math.max(1L, utf8.length / 4)` without inspecting `SemanticsVariant`.
  - Impact: Phase-2 ExUnits consensus divergence on any Plutus V1/V2/V3 script evaluated under `VARIANT_A`, `VARIANT_B`, or `VARIANT_C` that passes non-empty strings to `appendString`, `equalsString`, or `encodeUtf8`, under-charging CPU and memory by ~4x on ASCII strings compared to the Haskell CEK machine.
  - Hunter evidence: Live JDK 25 probe (`StringCostProbe.java` -> `string-cost.log`) confirmed `encodeUtf8("abcdefgh")` under `VARIANT_B` charges `argSize = 2` (`8 / 4`) in `cardano-bean` (`cpu = 22,000, mem = 8`) instead of `argSize = 8` (`codePointCount = 8`, `cpu = 28,000, mem = 32`).
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/ExMemory.java:102-107` and `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCostModel.java:92-98,145-154`: Confirmed `ExMemory.ofValue(StringValue)` unconditionally returns `Math.max(1L, utf8.length / 4)` (`TextCostedByByteLength`) and `BuiltinCostModel.cost` does not receive `SemanticsVariant`.
  - Reason: Threading `SemanticsVariant` from `CostModel.addBuiltinCost` into `BuiltinCostModel.cost(DefaultFun, Term[], SemanticsVariant)` -> `argSize(DefaultFun, Term, SemanticsVariant)` (preserving the 2-arg `BuiltinCostModel.cost(DefaultFun, Term[])` overload as delegating to `SemanticsVariant.VARIANT_D`) so `StringValue` uses `s.codePointCount(0, s.length())` for `VARIANT_A`, `VARIANT_B`, and `VARIANT_C` and plain truncating `utf8.length / 4` (no minimum, matching upstream `lenInBytes quot 4` in `ExMemoryUsage.hs`) for `VARIANT_D` and above restores exact parity with `PlutusCore/Default/Builtins.hs:1519-1605`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-3. [high] [security] `BuiltinValue.valueData` omits `plutus-core` `valueDataMaxSize = 40_000` total-asset-count limit**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinValue.java:168-187`
  - Symbol: `BuiltinValue.valueData`
  - Confirming reads: 2
  - Failure: Upstream `plutus-core` (`PlutusCore/Value.hs:585-598`) defines `valueDataMaxSize = 40_000` and rejects `valueData v` with `EvaluationFailure` whenever `totalSize v > valueDataMaxSize` (`totalSize` is the total number of `(currency, token, quantity)` entries across all inner maps of `Value`). In `cardano-bean`, `BuiltinValue.valueData` (`BuiltinValue.java:168-187`) constructs the nested `MapData` unconditionally without checking the total token count against `40_000`.
  - Impact: Phase-2 consensus split and memory amplification: a script constructing a `Value` with `> 40,000` token entries (for example via `unionValue` or `insertCoin`) and calling `valueData` succeeds in `cardano-bean` while failing with `EvaluationFailure` in the Haskell CEK machine.
  - Hunter evidence: Live JDK 25 probe (`ValueDataMaxSizeProbe.java` -> `value-data-max-size.log`) confirmed `BuiltinValue.valueData` succeeds on a `ValueValue` containing `40,001` distinct token entries.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinValue.java:168-187`: Confirmed `BuiltinValue.valueData` iterates over `v.value().entrySet()` without enforcing `totalSize <= 40_000`.
  - Reason: Summing `inner.size()` across `v.value().values()` in `BuiltinValue.valueData` and throwing `new CekException("valueData: total size exceeds 40000")` when the total exceeds `40_000` matches `PlutusCore/Value.hs:585-598`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-4. [high] [security] `BuiltinBitwise.expModInteger` omits `plutus-core` `2^8191 - 1` bounds on base, exponent, and modulus**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinBitwise.java:276-289`
  - Symbol: `BuiltinBitwise.expModInteger`
  - Confirming reads: 2
  - Failure: Upstream `plutus-core` (`PlutusCore/Crypto/ExpMod.hs:17-50`) defines `sizeLimit = 2 ^ (8191 :: Int) - 1` (`1024` bytes minus 1 bit) and enforces in order: (1) if `m <= 0 || m > sizeLimit` -> fail (` ModulusOutOfBounds`); (2) if `m == 1` -> return `0`; (3) if `b == 0 && e < 0` -> fail (`NegativeExponentZeroBase`); (4) if `b < negate (sizeLimit + 1) || b > sizeLimit` -> fail (`BaseOutOfBounds`); (5) if `e < negate (sizeLimit + 1) || e > sizeLimit` -> fail (`ExponentOutOfBounds`); (6) compute `expModInteger`. In `cardano-bean`, `BuiltinBitwise.expModInteger` (`BuiltinBitwise.java:276-289`) checks only `m.signum() <= 0`, enforcing no upper/lower magnitude bounds on `b`, `e`, or `m`.
  - Impact: Phase-2 consensus split and CPU DoS: a Plutus script invoking `expModInteger` with a base, exponent, or modulus outside `[-2^8191, 2^8191 - 1]` (or `m > 2^8191 - 1`) succeeds in `cardano-bean` (and can trigger expensive `BigInteger.modPow` on multi-megabit integers) while failing immediately in the Haskell CEK machine.
  - Hunter evidence: Live JDK 25 probe (`ExpModBoundsProbe.java` -> `expmod-bounds.log`) confirmed `expModInteger(2^8191, 1, 5)`, `expModInteger(2, 2^8191, 5)`, and `expModInteger(2, 1, 2^8191)` all succeed in `cardano-bean` instead of throwing `CekException`.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinBitwise.java:276-289`: Confirmed `expModInteger` only checks `m.signum() <= 0` and `m.equals(BigInteger.ONE)` without any `8191`-bit bound checks on `m`, `b`, or `e`.
  - Reason: Enforcing the exact `PlutusCore/Crypto/ExpMod.hs:17-50` bounds and ordering (`m <= 0 || m > EXP_MOD_MAX` -> throw `CekException`; `m == 1` -> return `0`; `b == 0 && e < 0` -> throw `CekException`; `b < EXP_MOD_MIN || b > EXP_MOD_MAX` -> throw `CekException`; `e < EXP_MOD_MIN || e > EXP_MOD_MAX` -> throw `CekException`, where `EXP_MOD_MAX = (1 << 8191) - 1` and `EXP_MOD_MIN = -(1 << 8191)`) aligns `BuiltinBitwise.expModInteger` with `plutus-core`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-5. [high] [security] `BuiltinCrypto.verifyEcdsaSecp256k1Signature` returns `false` on out-of-range or high-S signature before validating compressed public key**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCrypto.java:140-165`
  - Symbol: `BuiltinCrypto.verifyEcdsaSecp256k1Signature`
  - Confirming reads: 2
  - Failure: Upstream `plutus-core` (`PlutusCore/Crypto/Secp256k1.hs:53-62`) parses and validates the 33-byte compressed secp256k1 public key first (`secp256k1_ec_pubkey_parse`, returning `EvaluationFailure` if the 33-byte key has an invalid prefix or is not a valid curve point), and only afterwards parses the 64-byte signature (`r`, `s`) and returns `False` on high-S or verification failure. In `BuiltinCrypto.verifyEcdsaSecp256k1Signature` (`BuiltinCrypto.java:140-165`), lines 151–156 check `r`/`s` bounds and `s.compareTo(SECP256K1_HALF_N) > 0` and return `new Value.BoolValue(false)` *before* calling `Secp256k1.ecdsaVerify` (which validates the public key point).
  - Impact: Phase-2 consensus split: when `verifyEcdsaSecp256k1Signature` is called with an invalid 33-byte public key (for example `0x02` followed by an x-coordinate not on secp256k1, or `0x00` * 33) and a signature with `r == 0`, `s == 0`, or `s > n/2`, `cardano-bean` returns `BoolValue(false)` whereas the Haskell CEK machine aborts with `EvaluationFailure`.
  - Hunter evidence: Live JDK 25 probe (`SecpOrderProbe.java` -> `secp-order.log`) confirmed `verifyEcdsaSecp256k1Signature(new byte[33], new byte[32], new byte[64])` returns `BoolValue(false)` in `cardano-bean` instead of throwing `CekException`.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/BuiltinCrypto.java:140-165`: Confirmed `r`/`s` range checks and `s.compareTo(SECP256K1_HALF_N) > 0` return `BoolValue(false)` at lines 153–156 before `Secp256k1.ecdsaVerify(vk, msg, sig)` validates the compressed public key at line 159.
  - Reason: Validating the 33-byte compressed secp256k1 public key point first (throwing `CekException` if the prefix is not `0x02`/`0x03` or the x-coordinate does not decompress to a valid curve point) before returning `BoolValue(false)` on out-of-range `r`/`s` or `s > SECP256K1_HALF_N` matches `PlutusCore/Crypto/Secp256k1.hs:53-62`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-6. [high] [security] `ScriptContextBuilder` and `ScriptDataBuilder` encode unsigned 64-bit coins and epochs (`>= 2^63`) as negative `Data` integers in V1/V2/V3 script contexts**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptContextBuilder.java:1039,1160,1296,1314,1374,1383,1395,1463-1468,1502`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptDataBuilder.java:219-221,419`
  - Symbol: `ScriptContextBuilder.txInfoV3`, `ScriptContextBuilder.txCertV3`, `ScriptContextBuilder.withdrawalsV1`, `ScriptContextBuilder.withdrawalsV2`, `ScriptContextBuilder.withdrawalsV3`, `ScriptDataBuilder.value`
  - Confirming reads: 2
  - Failure: `CborReader.readUInt()` decodes CBOR major-type-0 unsigned 64-bit integers (`Word64` / `Coin` / `EpochNo`) into a Java `long`, where values in `[2^63, 2^64 - 1]` have a negative signed `long` representation. While `V4TxInfoBuilder` and `ScriptContextBuilder.treasuryWithdrawalsMap` / `currentTreasuryValue` convert unsigned `long` fields via `ValueConservation.u64(...)`, `ScriptContextBuilder` passes signed `long` directly to `i(long)` (`BigInteger.valueOf(long)`) in `txInfoV3` (`tx.fee()` at `:1039`, `tx.donation()` at `:1160`), `dcertV1V2` (`PoolRetire.epoch` at `:1296`), `txCertV3` (`maybeDeposit` at `:1395`, `RegDeleg.deposit` at `:1374`, `RegDRep.deposit` at `:1383`, `UnRegDRep.refund` at `:1385`, `PoolRetire.epoch` at `:1314`), `withdrawalsV1`/`V2`/`V3` (`e.getValue()` at `:1463-1468`), `proposalProcedure` (`p.deposit()` at `:1474`), and `addedMembersMap` (`m.epoch()` at `:1502`), and `ScriptDataBuilder.value(long, MultiAsset, boolean)` (`ScriptDataBuilder.java:219-221,419`) passes `BigInteger.valueOf(coin)` instead of `ValueConservation.u64(coin)` and checks `coin != 0` instead of unsigned non-zero.
  - Impact: Phase-2 `ScriptContext` divergence: any transaction or governance action containing an unsigned 64-bit coin or epoch value with bit 63 set (`>= 2^63`, e.g., an `is_valid = false` transaction or withdrawal/proposal/retirement epoch) receives a negative integer in its Plutus V1/V2/V3 `ScriptContext` in `cardano-bean`, whereas `cardano-ledger` encodes the positive `Word64` magnitude `[2^63, 2^64 - 1]`.
  - Hunter evidence: Source trace of `ScriptContextBuilder.java:1039,1160,1296,1314,1374,1383,1395,1463-1468,1502` and `ScriptDataBuilder.java:219-221,419` confirmed these sites call `i(long)` / `BigInteger.valueOf(long)` instead of `iBig(ValueConservation.u64(...))` / `ValueConservation.u64(...)`.
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptContextBuilder.java:1039,1160,1296,1314,1374,1383,1395,1463-1468,1502` and `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptDataBuilder.java:219-221,419`: Confirmed `treasuryWithdrawalsMap` (`:1525`) and `currentTreasuryValue` (`:1532`) already use `iBig(ValueConservation.u64(...))`, while the remaining V1/V2/V3 coin and epoch sites in `ScriptContextBuilder` and `ScriptDataBuilder.value` use signed `BigInteger.valueOf(long)`.
  - Reason: Converting all unsigned 64-bit coin and epoch fields in `ScriptContextBuilder` (`tx.fee()`, `tx.donation()`, `PoolRetire.epoch`, certificate deposits/refunds, withdrawal amounts, `p.deposit()`, `m.epoch()`, `constitutionGovAction`, `parameterChangeGovAction`) via `iBig(ValueConservation.u64(...))` and using `ValueConservation.u64(coin)` in `ScriptDataBuilder.value` ensures unsigned `Word64` values in `[2^63, 2^64 - 1]` are encoded as positive `Data.I` integers across all Plutus versions.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-7. [high] [security] `DijkstraTxAdmission.claims(Mempool.Tx)` retains previous transaction's `CachedDecode.decoded()` on cache miss**
  - Status: Open — Confirmed
  - Shard: `ledger-dijkstra`
  - Location: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTxAdmission.java:155-165,454-467`
  - Symbol: `DijkstraTxAdmission.claims`, `DijkstraTxAdmission.decodeFromTx`
  - Confirming reads: 2
  - Failure: When `DijkstraTxAdmission.claims(Mempool.Tx tx)` (`DijkstraTxAdmission.java:155-165`) misses the per-thread `CACHED_DECODE` cache for a new transaction `tx`, line 164 constructs `new CachedDecode(rawBody, rawWitnessSet, null, tx.transaction(), tx.witnessSet(), gen, claimed, cached != null && cached.generation() == gen ? cached.decoded() : null)`. Because `cached` belongs to the *previous* transaction evaluated on that thread while `tx.transaction()` and `tx.witnessSet()` belong to the *new* transaction `tx`, the new `CachedDecode` binds the previous transaction's `DecodedTransaction` (`cached.decoded()`) to the new transaction's `tx.transaction()` and `tx.witnessSet()` identity! Subsequent calls to `decodeFromTx(tx, gen)` (`hasPlutus`, `evaluatePhase2`, `validatePhase1`, `withdrawalRuleFor`) match `cached.parsedTx() == tx.transaction() && cached.parsedWitness() == tx.witnessSet()` at lines 456–465 and return the previous transaction's `DecodedTransaction`.
  - Impact: During mempool admission, rollback re-admission (`Mempool.java:5969-5986`), or held-transaction capture (`Mempool.java:6568-6571`), a Dijkstra transaction evaluated after an earlier Dijkstra transaction on the same thread reuses the earlier transaction's `DecodedTransaction`, misclassifying Plutus usage or running Phase-1/Phase-2 validation against the wrong transaction model.
  - Hunter evidence: Live JDK 25 probe (`codex-round5-trackC-consensus-reproduce.py` -> `codex-round5-trackC-consensus-results.log`) confirmed that after `decodeFromTx(A)` and `claims(B)` on distinct Dijkstra transactions `A` (`fee=0`, no Plutus) and `B` (`fee=1`, Plutus), `decodeFromTx(B)` returns `A`'s `txId` and `fee=0`, and `hasPlutus(B)` returns `false` instead of `true`.
  - Verifier `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTxAdmission.java:155-165,454-467`: Confirmed line 164 preserves `cached.decoded()` whenever `cached != null && cached.generation() == gen`, even though line 159–162 only reached line 164 because `cached` did NOT match `tx`.
  - Reason: Preserving `cached.decoded()` in `claims(Mempool.Tx)` only when `cached` actually matches the same transaction (`cached != null && cached.generation() == gen && cached.rawBody() == rawBody && cached.rawWitnessSet() == rawWitnessSet`, otherwise `null`) prevents cross-transaction cache pollution.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-8. [medium] [security] `DijkstraLedgerValidator.validateRequiredTopLevelGuardDatums` omits provided native-script and Plutus-script guard datum checks**
  - Status: Open — Confirmed
  - Shard: `ledger-dijkstra`
  - Location: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:946,1336-1350,1438,3146-3163`, `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/RequiredTopLevelGuards.java:84-92`
  - Symbol: `DijkstraLedgerValidator.validateRequiredTopLevelGuardDatums`, `RequiredTopLevelGuards`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:461-495` and `SubUtxow.hs:269`) defines `validateGuardDatums`: for every `(cred, mDatum)` in `required_top_level_guards` (body key 24), (1) a `KeyHashObj` must have `SNothing` (`isWellFormed = isNothing mDatum`); (2) a `ScriptHashObj sh` resolved in `ScriptsProvided` as `TimelockScript _ ` (native script) must have `SNothing` (`isWellFormed = isNothing mDatum`); and (3) a `ScriptHashObj sh` resolved in `ScriptsProvided` as `PlutusScript _` must have `SJust _` (`isWellFormed = isJust mDatum`, while a script hash absent from `ScriptsProvided` is ignored by `validateGuardDatums` so `MissingScriptWitnesses` handles it). In `cardano-bean`, `validateRequiredTopLevelGuardDatums` (`DijkstraLedgerValidator.java:3146-3163`) calls `RequiredTopLevelGuards.malformedKeyHashGuardDatums()`, which skips all script credentials (`if (entry.isScript()) continue;` at `RequiredTopLevelGuards.java:86`).
  - Impact: A Dijkstra top-level or sub-transaction body carrying a `required_top_level_guards` entry for a provided native script with a non-null `Data` payload (or a provided Plutus script with a null `Option<Data>` payload on a path that does not fail later in `Phase2ScriptPlan`) bypasses `MalformedGuardDatums` / `SubMalformedGuardDatums`.
  - Hunter evidence: Live JDK 25 probe (`codex-round5-trackC-consensus-reproduce.py` -> `codex-round5-trackC-consensus-results.log`) and source trace against `Utxow.hs:461-495` confirmed `validateRequiredTopLevelGuardDatums` accepts a script guard credential with a non-null datum even when the script is a native script.
  - Verifier `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:946,1336-1350,1438,3146-3163` and `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/RequiredTopLevelGuards.java:84-92`: Confirmed `validateRequiredTopLevelGuardDatums` only checks key-hash entries and never consults `nativeScriptHashes` or `plutusScriptHashes` from `ScriptsProvided`.
  - Reason: Collecting the hierarchy-wide `ScriptsProvided` native-script and Plutus-script hash sets (`nativeScriptHashes` and `plutusScriptHashes`) in `DijkstraLedgerValidator` and checking in `validateRequiredTopLevelGuardDatums` (for both top-level and sub-transaction bodies) that (a) key-hash entries have `!entry.hasDatum()`, (b) script-hash entries present in `nativeScriptHashes` have `!entry.hasDatum()`, and (c) script-hash entries present in `plutusScriptHashes` have `entry.hasDatum()` aligns `validateRequiredTopLevelGuardDatums` with `Utxow.hs:461-495`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-9. [medium] [security] `DijkstraLedgerValidator` skips account registration and balance checks on `account_balance_intervals` (key 26) and `starting_account_balance_intervals` (key 27) when account state is wired**
  - Status: Open — Confirmed
  - Shard: `ledger-dijkstra`
  - Location: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:927,1047,1435,1701-1750,3039-3086`, `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/AccountBalanceIntervals.java:165-173`
  - Symbol: `DijkstraLedgerValidator.validateAccountIntervals`, `AccountBalanceIntervals.Interval.contains`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:287-288,462-517` and `SubEntities.hs:260`) validates `account_balance_intervals` (body key 26) at each sub-transaction level and at the top level against that level's current pre-withdrawal/pre-cert/pre-deposit `Accounts` state (emitting `MissingAccountsInAccountBalanceIntervals` when an account is unregistered and `BalancesOutsideAccountBalanceIntervals` when its balance is outside `[start, end]`), and validates `starting_account_balance_intervals` (body key 27) at the top level against `originalAccounts` captured before any sub-transactions (`Ledger.hs:397-415`, emitting `MissingAccountsInStartingAccountBalanceIntervals` / `BalancesOutsideStartingAccountBalanceIntervals`). In `cardano-bean`, `validateAccountIntervals` (`DijkstraLedgerValidator.java:3039-3086`) checks only `requireIntervalNetwork`, skipping account membership and balance interval checks even when `pinnedAccounts != null || rewardAccounts != null`. Additionally, `AccountBalanceIntervals.Interval.contains(long)` (`AccountBalanceIntervals.java:165-173`) uses signed `<` / `>` instead of `Long.compareUnsigned`.
  - Impact: When account state is wired (in `BlockValidator`/`BlockHierarchyJudge` and `Mempool`/`DijkstraTxAdmission`), a Dijkstra W36+ transaction carrying `account_balance_intervals` (key 26) or `starting_account_balance_intervals` (key 27) for an unregistered account or an account whose balance falls outside the declared interval is accepted by `DijkstraLedgerValidator` while rejected by `cardano-ledger-505fa722`.
  - Hunter evidence: Live JDK 25 probe (`codex-round5-trackC-consensus-reproduce.py` -> `codex-round5-trackC-consensus-results.log`) confirmed `validateAccountIntervals` performs zero account lookups when `pinnedAccounts` / `rewardAccounts` are wired and accepts unregistered accounts and out-of-range balances.
  - Verifier `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:927,1047,1435,1701-1750,3039-3086` and `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/AccountBalanceIntervals.java:165-173`: Confirmed `validateAccountIntervals` only checks `requireIntervalNetwork`, while bare unit tests (`DijkstraDeferredSetTest`, `Regression_c13_*`, `Regression_q21_*`) invoke `DijkstraLedgerValidator` with `pinnedAccounts == null && rewardAccounts == null` (mirroring `requireDirectDepositAccounts` at `:1701-1750`).
  - Reason: Updating `AccountBalanceIntervals.Interval.contains(long)` to use `Long.compareUnsigned`, and in `DijkstraLedgerValidator` — when `phase2Valid && body.prototype().atLeast(LeiosPrototype.W36) && (pinnedAccounts != null || rewardAccounts != null)` (so unit tests without a wired account view remain unaffected, matching `requireDirectDepositAccounts`) — resolving any key-26/key-27 credentials and enforcing account registration and `interval.contains(balance)` for key 26 at each sub-transaction level (before applying that level's account effects) and at the top level (against current accounts before top-level effects), and for key 27 at the top level against the original pre-sub-transaction accounts, aligns `DijkstraLedgerValidator` with `Entities.hs:287-288,462-517` and `SubEntities.hs:260`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **PLT5-10. [medium] [security] `ExBudget.addSaturating` saturates negative overflow to `+Long.MAX_VALUE` instead of `-Long.MAX_VALUE`**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/ExBudget.java:30-44`
  - Symbol: `ExBudget.addSaturating`
  - Confirming reads: 2
  - Failure: `ExBudget.addSaturating(long a, long b)` (`ExBudget.java:38-44`) checks `if (((a ^ sum) & (b ^ sum)) < 0) return Long.MAX_VALUE;`. When both `a < 0` and `b < 0` overflow in the negative direction (for example `a = -Long.MAX_VALUE`, `b = -10`), `((a ^ sum) & (b ^ sum)) < 0` is true and `addSaturating` returns `+Long.MAX_VALUE` instead of saturating at `-Long.MAX_VALUE` (`CostingFun.SAT_INT_MIN`).
  - Impact: If a cost function or budget accumulator adds two large negative values that underflow `long`, `ExBudget.addSaturating` flips the sign to `+Long.MAX_VALUE` instead of clamping at `CostingFun.SAT_INT_MIN` (`-Long.MAX_VALUE`).
  - Hunter evidence: Source trace of `ExBudget.java:30-44` vs `CostingFun.java:43-61` confirmed `ExBudget.addSaturating` unconditionally returns `Long.MAX_VALUE` on any signed overflow regardless of sign.
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/ExBudget.java:30-44`: Confirmed line 41 returns `Long.MAX_VALUE` even when `a < 0 && b < 0`.
  - Reason: Delegating `ExBudget.addSaturating(a, b)` to `CostingFun.satAdd(a, b)` (which saturates positive overflow to `Long.MAX_VALUE` and negative overflow / `Long.MIN_VALUE` to `-Long.MAX_VALUE`) makes `ExBudget` saturation symmetric and consistent with `CostingFun`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON5-1. [high] [security] `GovernanceTracker` leaves uncommitted pre-tick EB closure mutations applied when `fold` fails before `commitCheckpoint` or `rollbackTo(currentPoint)` runs**
  - Status: Open — Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:679-705,752-753,1570-1680`
  - Symbol: `GovernanceTracker.fold`, `GovernanceTracker.rollbackTo`
  - Confirming reads: 2
  - Failure: In `GovernanceTracker.fold` (`GovernanceTracker.java:679-755`), line 699 folds the pre-tick EB closure (`foldPending`, which mutates `govState`, `delegationState`, and `committeeHotKeys` while recording undo entries into `pending*` maps/sets), and line 705 runs `atTick.run()` *before* `commitCheckpoint(point)` at line 753 updates `currentPoint = point` and moves `pending*` into `undoLog`. If `atTick.run()` or body folding throws an exception before `commitCheckpoint(point)`, `currentPoint` still equals the parent point `pp`. When `CompositeBlockSink.fold` compensates by calling `rollbackTo(pp)` (`CompositeBlockSink.java:93-102`), `GovernanceTracker.rollbackTo` (`:1575`) sees `point.slot() >= currentPoint.slot()` and returns immediately without undoing the uncommitted `pending*` mutations! Even on a deeper rollback (`point.slot() < currentPoint.slot()`), lines 1602–1679 clear `pending*` without first applying their undo overrides.
  - Impact: Any exception during `atTick.run()` or block-body folding in `GovernanceTracker.fold` leaves the failed block's pre-tick EB governance proposals, votes, or delegation changes permanently mutated in `GovernanceTracker` even after `CompositeBlockSink` rolls back to the parent point.
  - Hunter evidence: Live JDK 25 probe (`GovernanceRollbackProbe.java` -> `run.log`) confirmed that when `atTick.run()` throws after a pre-tick EB closure tables a governance proposal, `CompositeBlockSink` rolls back to the parent point (`pointStillParent=true`), yet `govState().hasProposal(...)` remains `true` (`afterCompensation.present=true`).
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:679-705,752-753,1570-1680`: Confirmed `fold` has no `try`/`catch` around lines 696–753 to unwind uncommitted `pending*` mutations on failure, and `rollbackTo` returns early at line 1575 when `point.slot() >= currentPoint.slot()` and clears `pending*` at lines 1672–1679 without applying the uncommitted `pending*` undo overrides.
  - Reason: Adding a helper `unwindPendingChanges()` in `GovernanceTracker` that applies the uncommitted `pending*` undo overrides (restoring `govState`, `delegationState`, `committeeHotKeys`, `pendingEnactments`, `enactedParamUpdates`, `lastObservedMajorVersion`, and `lastEnactedMajorVersion` to their pre-block state and clearing `pending*`), invoking `unwindPendingChanges()` in a `catch (Throwable t)` block in `fold` if an exception occurs before `commitCheckpoint(point)` completes, and invoking `unwindPendingChanges()` at the start of `rollbackTo` before the `point.slot() >= currentPoint.slot()` early return guarantees atomic rollback of uncommitted governance mutations.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET5-1. [medium] [security] `ChainSync`, `BlockFetch`, `LocalTxSubmission`, and `LocalTxMonitor` narrow 64-bit CBOR message tags to `int` before dispatch**
  - Status: Open — Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSync.java:151-152,195-196`, `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetch.java:90-91,106-107`, `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxsubmission/LocalTxSubmission.java:52-53`, `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitor.java:142-143`
  - Symbol: `ChainSync.decodeClientMessage`, `ChainSync.decodeServerMessage`, `BlockFetch.decodeClientMessage`, `BlockFetch.decodeServerMessage`, `LocalTxSubmission.decodeClientMessage`, `LocalTxMonitor.decodeRequest`
  - Confirming reads: 2
  - Failure: `ChainSync.decodeClientMessage` (`ChainSync.java:151-152`), `ChainSync.decodeServerMessage` (`:195-196`), `BlockFetch.decodeClientMessage` (`BlockFetch.java:90-91`), `BlockFetch.decodeServerMessage` (`:106-107`), `LocalTxSubmission.decodeClientMessage` (`LocalTxSubmission.java:52-53`), and `LocalTxMonitor.decodeRequest` (`LocalTxMonitor.java:142-143`) read the CBOR message tag via `long tag = r.readUInt()` and immediately dispatch on `switch ((int) tag)` without checking that `tag` fits in the valid small unsigned tag range (`0 <= tag <= 7`).
  - Impact: Malformed CBOR mini-protocol frames carrying 64-bit unsigned tags (`>= 2^32`) whose low 32 bits match a valid message tag (for example `0x1_0000_0000L` -> `0`) are silently truncated modulo $2^{32}$ and accepted as valid protocol messages instead of raising `ProtocolException`.
  - Hunter evidence: Live JDK 25 probe (`ProtocolProbe.java` -> `protocol-probe.log`) confirmed `ChainSync.decodeClientMessage` and `LocalTxMonitor.decodeRequest` accept CBOR tag `0x1_0000_0000L` (`4294967296`) as tag `0` instead of throwing `ProtocolException`.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/ChainSync.java:151-152,195-196`, `BlockFetch.java:90-91,106-107`, `LocalTxSubmission.java:52-53`, and `LocalTxMonitor.java:142-143`: Confirmed all six decode methods cast `long tag = r.readUInt()` to `(int) tag` before range validation.
  - Reason: Checking `if (tag < 0 || tag > Integer.MAX_VALUE)` (or the exact protocol tag range) before narrowing `tag` to `int` in `ChainSync`, `BlockFetch`, `LocalTxSubmission`, and `LocalTxMonitor` rejects 64-bit truncated message tags with `ProtocolException`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET5-2. [medium] [security] `MempoolTxMonitor.snapshot()` captures transactions and byte size non-atomically and `LocalTxMonitorServer` omits `StIdle`/`StAcquired` state guards**
  - Status: Open — Confirmed
  - Shard: `node-localclient`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/MempoolTxMonitor.java:56-98`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:6079-6110`, `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorServer.java:65-103`
  - Symbol: `MempoolTxMonitor.snapshot`, `LocalTxMonitorServer.serve`
  - Confirming reads: 2
  - Failure: First, `MempoolTxMonitor.snapshot()` (`MempoolTxMonitor.java:56-75`) calls `mempool.snapshotWithCapacity()` (which acquires and releases `synchronized (mempool)`) and then separately calls `mempool.totalBytes()` (a second lock acquisition). If transactions are added or removed between the two calls, the captured `MempoolSnapshot` pairs a transaction list from one mempool state with `sizeOfMempool` (`totalBytes`) from another. Second, in `ouroboros-network` (`Ouroboros/Network/Protocol/LocalTxMonitor/Type.hs`), `MsgDone` is valid only in `StIdle` (`acquired == false`), while `MsgRelease`, `MsgNextTx`, `MsgHasTx`, `MsgGetSizes`, and `MsgGetMeasures` are valid only in `StAcquired` (`acquired == true`). In `LocalTxMonitorServer.serve` (`LocalTxMonitorServer.java:65-103`), `MsgDone` is accepted even while `StAcquired`, and `MsgRelease` is accepted even in `StIdle` (`snapshot == null`).
  - Impact: Concurrent mempool updates during `MsgAcquire` can produce an inconsistent `LocalTxMonitor` snapshot where `MsgGetSizes` (`sizeInBytes`) and `MsgGetMeasures` (`transaction_bytes`) disagree with the sum of the snapshot's transactions, and an N2C client can send `MsgRelease` in `StIdle` or `MsgDone` in `StAcquired` without raising `ProtocolException`.
  - Hunter evidence: Live JDK 25 probe (`ProtocolProbe.java` -> `protocol-probe.log`) and source trace of `MempoolTxMonitor.java:56-98` confirmed `LocalTxMonitorServer` accepts `MsgRelease` in `StIdle` and `MsgDone` in `StAcquired`, and `MempoolTxMonitor.snapshot()` reads `snapshotWithCapacity()` and `totalBytes()` under separate lock acquisitions.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/localclient/MempoolTxMonitor.java:56-98` and `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitorServer.java:65-103`: Confirmed `Mempool.SnapshotWithCapacity` (`Mempool.java:6085-6110`) does not include `totalBytes` (or `MempoolTxMonitor.snapshot()` does not sum `raw.length` from `snap.txs()`), and `LocalTxMonitorServer.serve` does not track `boolean acquired` to reject `MsgDone` when `acquired` or `MsgRelease` when `!acquired`.
  - Reason: Computing `usedBytes` directly from the atomically captured `snap.txs()` (or including `totalBytes` inside `Mempool.SnapshotWithCapacity` under the single `synchronized (this)` lock in `Mempool.snapshotWithCapacity()`) and tracking `boolean acquired` in `LocalTxMonitorServer.serve` so `MsgDone` requires `!acquired` and `MsgRelease`/queries require `acquired` (throwing `ProtocolException` otherwise) fixes both defects.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET5-3. [medium] [security] `Mux.noteDrained` and `Mux.ingressLoop` compute `bufferedIngressBytes()` outside `sharedLock`, allowing stale drain snapshots to overwrite `MuxIngressBudget`**
  - Status: Open — Confirmed
  - Shard: `network-mux`
  - Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:408-418,809-818`
  - Symbol: `Mux.noteDrained`, `Mux.ingressLoop`
  - Confirming reads: 2
  - Failure: In `Mux.noteDrained(int bytes)` (`Mux.java:408-418`), `long buffered = bufferedIngressBytes();` is computed at line 412 *outside* `synchronized (sharedLock)` (lines 413–416), and in `Mux.ingressLoop()` (`:809-818`), `long buffered = bufferedIngressBytes();` is computed at line 809 *outside* `synchronized (sharedLock)` (lines 813–816). If a mini-protocol consumer thread calls `noteDrained` and computes `buffered = 0` at line 412 just before the mux reader thread enqueues a 64 KiB frame and updates `sharedReported = 65536` under `sharedLock`, the consumer thread then enters `synchronized (sharedLock)` with its stale `buffered = 0`, calls `shared.report(65536, 0)`, and sets `sharedReported = 0`, erasing the newly arrived 64 KiB from the node-wide `MuxIngressBudget` while the frame remains buffered in the channel queue.
  - Impact: Concurrent frame arrival and channel drain on the same `Mux` can drift `sharedReported` and the node-wide `MuxIngressBudget` below the true buffered bytes, weakening the node-wide ingress memory cap.
  - Hunter evidence: Source trace of `Mux.java:408-418,809-818` confirmed `bufferedIngressBytes()` is evaluated before acquiring `sharedLock` in both `noteDrained` and `ingressLoop`.
  - Verifier `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:408-418,809-818`: Confirmed `bufferedIngressBytes()` iterates over `channels.values()` (`ch.bufferedBytes()`) outside `synchronized (sharedLock)` at lines 412 and 809.
  - Reason: Computing `long buffered = bufferedIngressBytes();` *inside* `synchronized (sharedLock)` in both `Mux.noteDrained` and `Mux.ingressLoop` makes the per-connection buffered byte snapshot and `shared.report(sharedReported, buffered)` update mutually atomic.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **NET5-4. [medium] [security] `BlockFetchServer.serveRange` bypasses `paceFor` on `CapExceeded`/`NotOnChain` after walking up to 4,096 headers and emits unthrottled `INFO` logs**
  - Status: Open — Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java:233-316`
  - Symbol: `BlockFetchServer.serveRange`, `BlockFetchServer.preflight`
  - Confirming reads: 2
  - Failure: When a peer sends `MsgRequestRange(from, to)`, `BlockFetchServer.preflight(from, to)` (`BlockFetchServer.java:233-316`) walks the chain cursor header-by-header up to `maxRangeBlocks` (4,096 blocks) or until `totalBytes > maxRangeBytes` (64 MiB). When `preflight` returns `CapExceeded` or `NotOnChain`, `serveRange` (`:192-214`) immediately sends `MsgNoBlocks` without charging any work to `paceFor(...)` (`:225`, which only paces delivered block bytes) and logs `LOG.info(...)` on every `CapExceeded` request (`:194-199`).
  - Impact: A peer can pipeline back-to-back `MsgRequestRange` messages that walk up to 4,096 headers each before failing with `CapExceeded` or `NotOnChain`, paying zero `paceFor` delay and flooding the node logs with unthrottled `INFO` messages.
  - Hunter evidence: Source trace of `BlockFetchServer.java:187-316` confirmed `paceFor` is only invoked in the ` Batch` streaming loop (`:225`) and `CapExceeded` logs at `INFO` on every refused request.
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockFetchServer.java:187-316`: Confirmed `CapExceeded` and `NotOnChain` return `MsgNoBlocks` with zero `paceFor` charge regardless of how many headers `preflight` walked, and `CapExceeded` logs unconditionally at `INFO`.
  - Reason: Recording the number of headers inspected in `NotOnChain` and `CapExceeded`, charging a synthetic byte cost (`Math.max(1024L, headersWalked * 1024L)`) to `paceFor(...)` when `preflight` returns `NotOnChain` or `CapExceeded`, and rate-limiting repeated `CapExceeded` `INFO` logs per `BlockFetchServer` instance closes the unpaced preflight walk and log amplification.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **STO5-1. [medium] [security] `SnapshotNodeQueryState.poolState` serves current `poolDeposit` protocol parameter instead of historical paid deposit from `LedgerState.poolDepositOf`**
  - Status: Open — Confirmed
  - Shard: `node-localclient`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java:449-450,484-494`
  - Symbol: `SnapshotNodeQueryState.poolState`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query.hs:502-523`, `Cardano/Ledger/State/StakePool.hs:220-234`) returns each registered pool's stored registration deposit (`spsDeposit`). While `W42LedgerQueries.java:125` reads `ls.poolDepositOf(hex)` from `LedgerState`, `SnapshotNodeQueryState.poolState(Set<byte[]> filter)` (`SnapshotNodeQueryState.java:449-450,484-494`) reads the current protocol parameter `long poolDeposit = currentPoolDeposit()` and writes `deposits.put(p.poolId(), poolDeposit)` for every pool in the `deposits` map, ignoring `ls.poolDepositOf(hex)`.
  - Impact: After a governance change to `poolDeposit` (key 6), N2C `GetPoolState` queries handled via `SnapshotNodeQueryState.poolState` report the new protocol parameter instead of the actual deposit paid by each pre-existing stake pool, disagreeing with both `cardano-ledger` and `W42LedgerQueries`.
  - Hunter evidence: Live JDK 25 probe (`QueryProbe.java` -> `verified-result.log`) confirmed that on a `LedgerState` where a pool registered with `500_000_000` lovelace and `poolDeposit` was later updated to `700_000_000`, `ls.poolDepositOf(hex)` is `500_000_000` while `SnapshotNodeQueryState.poolState` reports `700_000_000`.
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java:449-450,484-494`: Confirmed line 492 unconditionally stores `deposits.put(p.poolId(), poolDeposit)` instead of consulting `ls.poolDepositOf(hex)` with `poolDeposit` as fallback.
  - Reason: Querying `long paid = ls.poolDepositOf(hex); deposits.put(p.poolId(), paid >= 0 ? paid : poolDeposit);` inside the `ledgerGate.read` block in `SnapshotNodeQueryState.poolState` returns each pool's actual recorded deposit while preserving `poolDeposit` fallback when `poolDeposits` is unseeded.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **STO5-2. [medium] [security] `MultiForkUtxo.foldThrough` rebuilds separate `OverlayLayer` chains per fork, breaking `minCommonSettledSlot` object-identity sharing after partial `settleTo`**
  - Status: Open — Confirmed
  - Shard: `storage`
  - Location: `storage/src/main/java/com/zw3rk/bean/storage/MultiForkUtxo.java:149-157,176-233`, `storage/src/main/java/com/zw3rk/bean/storage/LedgerHandle.java:99-137,180-198`
  - Symbol: `MultiForkUtxo.foldThrough`, `MultiForkUtxo.minCommonSettledSlot`, `LedgerHandle.foldThrough`, `LedgerHandle.reanchorAbove`
  - Confirming reads: 2
  - Failure: `MultiForkUtxo.minCommonSettledSlot()` (`MultiForkUtxo.java:176-212`) determines the highest common settled slot across all tracked forks by comparing `OverlayLayer` object references (`s.get(i) != layer` at line 206). However, when `MultiForkUtxo.foldThrough(long settledSlot)` (`:149-157`) partially settles a prefix (for example settling slot 1 while slots 2 and 3 remain in the shared prefix of two forks), `selected.foldThrough(settledSlot)` (`LedgerHandle.java:132-135`) and `h.reanchorAbove(settledSlot, selected.settled())` (`LedgerHandle.java:193-196`) each construct fresh `new OverlayLayer(...)` instances for every surviving layer above `settledSlot`. Because each fork receives distinct `OverlayLayer` object instances for the surviving common prefix (slots 2 and 3), subsequent calls to `minCommonSettledSlot()` and `settleTo(...)` find zero shared `OverlayLayer` references above slot 1 and permanently refuse to advance settlement past slot 1 while both forks remain live.
  - Impact: After any partial settlement (`settleTo` / `foldThrough`) while multiple forks share uncommitted common-prefix layers above `settledSlot`, `MultiForkUtxo.minCommonSettledSlot()` loses track of the shared prefix and `settleTo` stays wedged at the first partial settlement slot.
  - Hunter evidence: Live JDK 25 probe (`ForkProbe.java` -> `verified-result.log`) confirmed that with two forks sharing slots `1..3`, `minCommonSettledSlot()` is initially `3`, but after `settleTo(1)`, `minCommonSettledSlot()` drops to `1` and `settleTo(3)` remains stuck at `1` (`remaining depth = 2`).
  - Verifier `storage/src/main/java/com/zw3rk/bean/storage/MultiForkUtxo.java:149-157,176-233` and `storage/src/main/java/com/zw3rk/bean/storage/LedgerHandle.java:99-137,180-198`: Confirmed `LedgerHandle.foldThrough` and `LedgerHandle.reanchorAbove` allocate new `OverlayLayer` instances per handle without sharing rebuilt layers that originated from the same pre-reanchor `OverlayLayer` instance.
  - Reason: Sharing rebuilt `OverlayLayer` instances across `selected` and all sibling forks in `MultiForkUtxo.foldThrough(long settledSlot)` via a shared `IdentityHashMap<OverlayLayer, OverlayLayer>` (mapping each surviving old `OverlayLayer` reference to a single rebuilt `OverlayLayer` chain) preserves `==` reference identity across forks for all surviving shared-prefix layers.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

---

# Round 6 Follow-Up Audit Findings (2026-10-23)

Independent double-verified findings from the Round 6 follow-up audit pass (Kimi K3-256k 3-shard scout pass, cross-checked against `cardano-bean` `master @ 4b1d311b5` and pinned upstream `cardano-ledger-505fa722`, `plutus 1.71.0.0`, `ouroboros-consensus-5cc95f4c`, and `ouroboros-network-96ee6e0e`).

## Section 14 — Round 6 Plutus, Conway & Dijkstra Ledger (`PLT6-1`–`PLT6-3`)

- [x] `PLT6-1` · **High** · **Confirmed** · Shard: `ledger-conway` / `ledger-dijkstra`
  - **Location**: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:214-225,838-840,3956-3964`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptPurposePlan.java:429-449,547-594,611-621`, `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraLedgerValidator.java:977-978,1022-1023,1405-1495`
  - **Symbol**: `LedgerValidator.setPlutusV4WitnessScripts`, `ScriptPurposePlan.build`, `ScriptPurposePlan.deferPlutusV4Runs`, `DijkstraLedgerValidator.validateWithSubTransactions`
  - **Failure**: `LedgerValidator.setPlutusV4WitnessScripts(Collection<WitnessSet.PlutusScript> scripts)` (`LedgerValidator.java:838-840`) extracts only the 28-byte script hashes for `WitnessValidator` and discards the `WitnessSet.PlutusScript` bodies, and `DijkstraLedgerValidator.validateWithSubTransactions` does not forward `setPlutusV4WitnessScripts` to `subValidator`. Consequently, `ScriptPurposePlan.suppliedScripts` (`ScriptPurposePlan.java:611-621`) only inspects `ws.plutusScripts()` (witness-set keys 3, 6, and 7) plus reference inputs and never sees witness-set key-8 PlutusV4 scripts, failing with `MissingScripts` (`"missing script ..."`) whenever `scriptPlanEnforce` is enabled for a transaction or sub-transaction supplying a PlutusV4 witness script in key 8. In addition, `ScriptPurposePlan.deferPlutusV4Runs` (`ScriptPurposePlan.java:429-449`) unconditionally throws `"Plutus V4 evaluation not yet validated (deferred)"` for any non-`GUARD` PlutusV4 script purpose (`SPEND`, `MINT`, `CERT`, `REWARD`, `VOTE`, `PROPOSE`), even when `LeiosPrototype.active().atLeast(LeiosPrototype.W41)` where `DijkstraPhase2` and `V4TxInfoBuilder` evaluate all PlutusV4 script purposes.
  - **Impact**: Consensus divergence (rejection of valid Dijkstra transactions and blocks supplying witness-set key-8 PlutusV4 scripts or running PlutusV4 scripts on non-guard purposes under W41/W42 when `scriptPlanEnforce` is enabled).
  - **Hunter evidence**: Kimi Round 6 `H1` + `H2` — upstream `getConwayScriptsProvided` (`Conway/UTxO.hs:89-105`) and `DijkstraTxWits` (`Dijkstra/TxWits.hs:477-490`) include all witness-set Plutus scripts through `eraMaxLanguage` (`PlutusV4`), and `collectPlutusScriptsWithContext` (`Alonzo/Plutus/Evaluate.hs:166-206`) evaluates PlutusV4 across all script purposes.
  - **Verifier `LedgerValidator.java:838-840`, `ScriptPurposePlan.java:429-449,611-621`**: Confirmed on `master @ 4b1d311b5`. Retaining `plutusV4WitnessScripts` in `LedgerValidator`, forwarding them on both top-level and sub-transaction validators in `DijkstraLedgerValidator`, passing them into `ScriptPurposePlan.enforce` / `ScriptPurposePlan.build` (for both `suppliedScripts` and `rejectExtraneousWitness`), and skipping `deferPlutusV4Runs` when `LeiosPrototype.active().atLeast(LeiosPrototype.W41)` (while preserving `deferPlutusV4Runs` when `LeiosPrototype.active() == NONE` so `Regression_x50_v4_reference_script_is_a_provider` remains green) resolves both defects.

- [x] `PLT6-2` · **Medium** · **Confirmed** · Shard: `ledger-dijkstra`
  - **Location**: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/SubTransaction.java:101-116`
  - **Symbol**: `SubTransaction.decodeOrderedSet`
  - **Failure**: `SubTransaction.decodeOrderedSet` checks duplicate sub-transactions in key 25 (`sub_transactions`) using only `seen.add(HEX.formatHex(rawSubTransaction))` over the full raw sub-transaction array (`[sub_transaction_body, witness_set, auxiliary_data]`). Upstream `subTransactionsDecoder` (`Cardano/Ledger/Dijkstra/TxBody.hs:472-476`) decodes `sub_transactions` into `OMap TxId (Tx SubTx era)` via `decodeNonEmptySetLikeEnforceNoDuplicatesAnn (flip (OMap.|>)) (\o -> (OMap.size o, o))`, where `OMap.HasOKey (Tx SubTx era) TxId` keys each sub-transaction by `txIdTxL` (`sub.body().txId()`). Two sub-transactions with identical `sub_transaction_body` bytes (and therefore identical `TxId`) but different `witness_set` or `auxiliary_data` bytes bypass `seen.add(HEX.formatHex(rawSubTransaction))`.
  - **Impact**: Deserialization conformance divergence against `cardano-ledger` at PV 12 (`DecoderErrorCustom "Duplicate elements in set-like structure"` on duplicate sub-transaction `TxId`).
  - **Hunter evidence**: Kimi Round 6 `M1` — traced `SubTransaction.decodeOrderedSet` (`SubTransaction.java:101-116`) against `Cardano/Ledger/Dijkstra/TxBody.hs:472-476`.
  - **Verifier `SubTransaction.java:101-116`**: Confirmed on `master @ 4b1d311b5`. Checking `!seenTxIds.add(HEX.formatHex(sub.body().txId()))` in `SubTransaction.decodeOrderedSet` alongside `seen` raw bytes aligns Bean with `OMap TxId (Tx SubTx era)`.

- [x] `PLT6-3` · **Medium** · **Confirmed** · Shard: `ledger-conway`
  - **Location**: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptPurposePlan.java:499-505,623-693`
  - **Symbol**: `ScriptPurposePlan.scriptNeeds`
  - **Failure**: `ScriptPurposePlan.scriptNeeds` collects required script purposes in the order `inputs` (`SPEND`), `policies` (`MINT`), `certs` (`CERT`), `withdrawals` (`REWARD`), `voters` (`VOTE`), `proposals` (`PROPOSE`), and `guards` (`GUARD`). Upstream `getConwayScriptsNeeded` (`Cardano/Ledger/Conway/UTxO.hs:67-73`) and `getDijkstraScriptsNeeded` (`Cardano/Ledger/Dijkstra/UTxO.hs:191-198`) concatenate script needs in the order `getSpendingScriptsNeeded <> getWithdrawingScriptsNeeded <> certifyingScriptsNeeded <> getMintingScriptsNeeded <> votingScriptsNeeded <> proposingScriptsNeeded <> guardingScriptsNeeded`.
  - **Impact**: `CollectErrors` diagnostic lists and `scriptsNeeded` ordering diverge from `cardano-ledger` whenever a transaction combines reward-withdrawal scripts with minting or certificate scripts.
  - **Hunter evidence**: Kimi Round 6 `M7` — compared `ScriptPurposePlan.scriptNeeds` (`ScriptPurposePlan.java:623-693`) against `Cardano/Ledger/Conway/UTxO.hs:67-73` and `Cardano/Ledger/Dijkstra/UTxO.hs:191-198`.
  - **Verifier `ScriptPurposePlan.java:623-693`**: Confirmed on `master @ 4b1d311b5`. Moving the `withdrawals` (`REWARD`) loop immediately after `inputs` (`SPEND`) and before `certs` (`CERT`) and `policies` (`MINT`) matches `spending -> withdrawing -> certifying -> minting -> voting -> proposing -> guarding`.

---

## Section 15 — Round 6 CBOR Deserialization & Auxiliary Data (`CBOR6-1`–`CBOR6-2`)

- [x] `CBOR6-1` · **Medium** · **Confirmed** · Shard: `ledger-conway`
  - **Location**: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:2261-2280,2397-2425`
  - **Symbol**: `ConwayTx.decodeWitnessSet`, `ConwayTx.decodeBootstrapWitnesses`
  - **Failure**: At protocol version `>= 12` (Dijkstra), `cardano-ledger-505fa722` tightens three witness-set CBOR decoders: (1) `nativeScriptsDecoder` (`Cardano/Ledger/Alonzo/TxWits.hs:700-715`) uses `noDuplicateNonEmptySetAsMapDecoderAnn`, rejecting duplicate native scripts by `hashScript` at `natVersion @12`; (2) `addrWitsSetDecoder` (`Cardano/Ledger/Alonzo/TxWits.hs:630-658`) uses `decodeNonEmptySetLikeEnforceNoDuplicates Set.insert` on key 2 (`bootstrap_witness`), where `Ord (BootstrapWitness)` compares `bootstrapWitKeyHash` (`addressRoot()`), rejecting duplicate bootstrap witness roots at `natVersion @12`; and (3) `DecCBOR ChainCode` (`Cardano/Ledger/Keys/Bootstrap.hs:79-85`) enforces `sizeofByteArray chainCode == 32` at `natVersion @12`. `ConwayTx.decodeWitnessSet` (`ConwayTx.java:2261-2280`) and `decodeBootstrapWitnesses` (`ConwayTx.java:2397-2425`) do not enforce these three checks when `protocolMajor >= 12`.
  - **Impact**: Deserialization conformance divergence at PV 12: Dijkstra transactions with duplicate native-script witnesses, duplicate bootstrap-witness address roots, or non-32-byte bootstrap `chain_code` values are accepted by `ConwayTx.decodeWitnessSet(..., 12)` instead of failing CBOR decoding as in `cardano-ledger`.
  - **Hunter evidence**: Kimi Round 6 `M2` + `M3` + `M4` — traced `ConwayTx.java:2261-2280,2397-2425` against `Alonzo/TxWits.hs:630-658,700-715` and `Keys/Bootstrap.hs:79-85`.
  - **Verifier `ConwayTx.java:2261-2280,2397-2425`**: Confirmed on `master @ 4b1d311b5`. Enforcing all three checks gated strictly on `protocolMajor >= 12` (`pv12`) matches `cardano-ledger` while preserving pre-PV12 behavior tested by `BootstrapWitnessMempoolTest` and `BlockValidatorBootstrapWitnessTest`.

- [x] `CBOR6-2` · **Medium** · **Confirmed** · Shard: `ledger-conway`
  - **Location**: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:246-265`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1860-1879`
  - **Symbol**: `ConwayTx.requireValidMetadata`, `LedgerValidator.requireAuxiliaryData`
  - **Failure**: In `#6.259({...})` map-form `auxiliary_data`, `ConwayTx.requireValidMetadata` (`ConwayTx.java:246-265`) validates key `0` (`metadata`) and silently skips any other integer key via `r.skipValue()`, while `LedgerValidator.requireAuxiliaryData` (`LedgerValidator.java:1860-1879`) checks only keys `1` (`native_scripts`) and `2..5` (`plutus_v1..v4_scripts`) without rejecting unknown map keys, duplicate map keys at `protocolMajor >= 12`, or key `5` (`plutus_v4_scripts`) prior to PV 12. Upstream `auxDataMapDecoder` (`Cardano/Ledger/Alonzo/TxAuxData.hs:226,258-301`) uses `decodeSparseKeyed "AuxiliaryData"`, which rejects any key outside `0..5` with `invalidField`, guards key `5` with `guardPlutus PlutusV4` (PV `>= 12`), and rejects duplicate keys at PV `>= 12`.
  - **Impact**: Transactions carrying `#6.259` auxiliary data with unknown map keys (or key `5` in Conway, or duplicate keys at PV `>= 12`) are accepted instead of being rejected at CBOR/auxiliary-data validation.
  - **Hunter evidence**: Kimi Round 6 `M6` — compared `ConwayTx.requireValidMetadata` (`ConwayTx.java:246-265`) and `LedgerValidator.requireAuxiliaryData` (`LedgerValidator.java:1860-1879`) against `Cardano/Ledger/Alonzo/TxAuxData.hs:226,258-301`.
  - **Verifier `ConwayTx.java:246-265`, `LedgerValidator.java:1860-1879`**: Confirmed on `master @ 4b1d311b5`. Rejecting `key < 0 || key > 5` in `ConwayTx.requireValidMetadata` (`case 6`) and rejecting unknown keys, `key == 5` when `protocolMajor > 0 && protocolMajor < 12`, and duplicate `#6.259` keys when `protocolMajor >= 12` in `LedgerValidator.requireAuxiliaryData` closes the gap.

---

## Section 16 — Round 6 Network Peer Selection (`NET6-1`)

- [x] `NET6-1` · **Medium** · **Confirmed** · Shard: `network-protocols`
  - **Location**: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/PeerSelectionLoop.java:329-340,413-419`
  - **Symbol**: `PeerSelectionLoop.submitActivate`, `PeerSelectionLoop.completeActivate`
  - **Failure**: In `PeerSelectionLoop.submitActivate` (`PeerSelectionLoop.java:329-340`), warm-to-hot promotion runs `safe(conn::activate)` and then unconditionally schedules `completeActivate(peer)` (`PeerSelectionLoop.java:413-419`), which adds `peer` to `active` even when `conn.activate()` threw an exception and failed to start hot mini-protocols.
  - **Impact**: A warm peer whose `activate()` throws is still promoted into `active`, permanently occupying a hot-peer slot until an external disconnect occurs and starving healthy warm peers from promotion toward `targetNumberOfActivePeers`.
  - **Hunter evidence**: Kimi Round 6 `M11` — traced `PeerSelectionLoop.submitActivate` (`PeerSelectionLoop.java:336-339`) and `completeActivate` (`PeerSelectionLoop.java:413-419`) against `Ouroboros/Network/PeerSelection/Governor/ActivePeers.hs:112-175`.
  - **Verifier `PeerSelectionLoop.java:329-340,413-419`**: Confirmed on `master @ 4b1d311b5`. Passing `boolean ok = safeBoolean(conn::activate)` into `completeActivate(peer, ok)` and demoting/closing the connection + recording `metrics.recordFailure(peer)` when `!ok` prevents broken peers from entering `active`.


---

## Section 17 — Round 7 Plutus Costing Polynomial Associativity (`PLT7-1`)

- [x] `PLT7-1` · **Medium** · **Confirmed** · Shard: `plutus-uplc`
  - **Location**: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CostingFun.java:142-243`
  - **Symbol**: `CostingFun.quadraticXY`, `CostingFun.quadratic`, `CostingFun.parse` (`with_interaction_in_x_and_y`, `exp_mod_cost`, `const_off_diagonal`, `quadratic_in_y_and_z`)
  - **Failure**: `SatInt` (`CostingInteger`) saturates at `[-2^63+1, 2^63-1]` (`CostingFun.SAT_INT_MIN..SAT_INT_MAX`) on every intermediate addition and multiplication (`PlutusCore/Evaluation/Machine/CostingFun/Core.hs:403-409`), so saturating addition and multiplication are not associative when signed polynomial coefficients are present. `CostingFun.java` right-associates `Sat.add` and `Sat.mul` in four costing shapes and omits two JSON costing shapes defined in `Core.hs`: (1) `quadraticXY` (`CostingFun.java:235-240`) nests `Sat.add(c00, Sat.add(Sat.mul(c10, x), ...))` from the right and right-associates `Sat.mul(c20, Sat.mul(x, x))` instead of upstream `evaluateTwoVariableQuadraticFunction` (`Core.hs:440`: `max minVal (c00 + c10 * x + c01 * y + c20 * x * x + c11 * x * y + c02 * y * y)` left-to-right: `Sat.add(Sat.add(Sat.add(Sat.add(Sat.add(c00, Sat.mul(c10, x)), Sat.mul(c01, y)), Sat.mul(Sat.mul(c20, x), x)), Sat.mul(Sat.mul(c11, x), y)), Sat.mul(Sat.mul(c02, y), y))`); (2) `with_interaction_in_x_and_y` (`CostingFun.java:163-164`) evaluates `c00 + ...` right-to-left instead of upstream `evaluateTwoVariableWithInteractionFunction` (`Core.hs:550`: `c10 * x + c01 * y + c11 * (x * y) + c00`, i.e. `Sat.add(Sat.add(Sat.add(Sat.mul(c10, x), Sat.mul(c01, y)), Sat.mul(c11, Sat.mul(x, y))), c00)`); (3) `exp_mod_cost` (`CostingFun.java:173-175`) right-associates `Sat.add` and `Sat.mul` instead of upstream `evaluateExpModCostingFunction` (`Core.hs:479`: `c00 + c11 * ee * mm + c12 * ee * mm * mm`, i.e. `Sat.add(Sat.add(c00, Sat.mul(Sat.mul(c11, ee), mm)), Sat.mul(Sat.mul(Sat.mul(c12, ee), mm), mm))`); (4) `quadratic` (`CostingFun.java:215-223`) right-associates `Sat.mul(c2, Sat.mul(x, x))` instead of upstream `scaleQuadratically` (`Core.hs:336-346`: `c0 + (c2 * x * x + c1 * x)`, i.e. `Sat.add(c0, Sat.add(Sat.mul(Sat.mul(c2, x), x), Sat.mul(c1, x)))`); and (5) `CostingFun.parse` omits `const_off_diagonal` (`Core.hs:688-695`: `sizes[0] != sizes[1] ? c : subFn.cost(new long[] {sizes[0]})`, mask `A0 | A1`) and `quadratic_in_y_and_z` (`Core.hs:810-814`: `quadraticYZ(args)` over `sizes[1], sizes[2]`, mask `A1 | A2`).
  - **Impact**: Consensus Plutus Phase-2 budget divergence under governance-updated `CostModels` with extreme signed polynomial coefficients (demonstrated by executable probe `CostAssociationProbe.java` producing `1,000,000` vs `100` for `divideInteger` at sizes `[1, 1]`).
  - **Hunter evidence**: Codex Round 7 (`GPT-6.1-Sol` + `GPT-6-Astra`) `R7-STATE-1` — traced `CostingFun.java:142-243` against `PlutusCore/Evaluation/Machine/CostingFun/Core.hs:332-347, 424-443, 460-480, 536-550, 688-695, 810-814` and reproduced with `CostAssociationProbe.java` and `FlatCostAssociationProbe.java`.
  - **Verifier `CostingFun.java:142-243`**: Confirmed on `master @ 4b1d311b5`. Aligning the `Sat.add` / `Sat.mul` parenthesization in `quadraticXY`, `with_interaction_in_x_and_y`, `exp_mod_cost`, and `quadratic` with `Core.hs` and adding `const_off_diagonal` and `quadratic_in_y_and_z` to `CostingFun.parse` resolves the divergence.

---

## Section 18 — Round 7 Leios EB Voting & Epoch Nonce Replay (`CON7-1`–`CON7-3`)

- [x] `CON7-1` · **High** · **Confirmed** · Shard: `node-localclient` / `node-leios`
  - **Location**: `node-app/src/main/java/com/zw3rk/bean/node/localclient/LedgerHandleTxApplier.java:219-285`, `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosEbValidatingGate.java:347-465`
  - **Symbol**: `LedgerHandleTxApplier.apply`, `LeiosEbValidatingGate.validateForVote`
  - **Failure**: Under `LeiosVoteClosureCheck.Mode.ENFORCE`, `LeiosEbValidatingGate.validateForVote` calls `txApplier.apply(rolling, txBytes, announceSlot)`. In `LedgerHandleTxApplier.apply` (`LedgerHandleTxApplier.java:257-263`), `validator.validate(decoded, slot)` runs only Phase-1 validation and then trusts the transaction's declared `boolean phase2Valid = decoded.valid()` flag without executing `DijkstraPhase2.evaluate` when the transaction or its sub-transactions use Plutus scripts. Upstream `ouroboros-consensus` Leios closure validation (`LeiosVoting.hs:362-369, 493-525`) applies transactions through full ledger rules (`applyTx`), which runs both Phase-1 and Phase-2 (`alonzoEvalScriptsTx`). Consequently, an EB closure containing a Plutus transaction with `is_valid = true` whose script fails (or with `CollectErrors`, or `is_valid = false` whose script succeeds) passes `validateForVote` under `ENFORCE` and receives a signed Leios vote.
  - **Impact**: Under `ENFORCE`, a producer signs and diffuses a Leios vote for an EB whose closure contains a Phase-2-contradictory Plutus transaction.
  - **Hunter evidence**: Codex Round 7 (`GPT-6.1-Sol` + `GPT-6-Astra`) `R7-LEIOS-2` — traced `LeiosEbValidatingGate.validateForVote` (`LeiosEbValidatingGate.java:347-465`) and `LedgerHandleTxApplier.apply` (`LedgerHandleTxApplier.java:219-285`) against `LeiosVoting.hs:362-369, 493-525`.
  - **Verifier `LedgerHandleTxApplier.java:219-285`**: Confirmed on `master @ 4b1d311b5`. In `LedgerHandleTxApplier.apply`, when `requireLiveState && decoded.body().prototype().atLeast(LeiosPrototype.W41)`, resolving the transaction hierarchy's inputs from `viewOf(state)` and, if `DijkstraPhase2.hasPlutus(decoded, resolvedUtxo)` is true, evaluating `DijkstraPhase2.Result r = DijkstraPhase2.evaluate(decoded, resolvedUtxo, pparams, SlotTime.forNetwork("leios"), TxEnvelope.DIJKSTRA_DECODER_VERSION);` and throwing `LedgerValidator.ValidationException` when `!r.collected()` or `r.valid() != decoded.valid()` closes the gap without affecting non-Plutus closure tests (`W42Dev6ClosureGateTest`).

- [x] `CON7-2` · **Medium** · **Confirmed** · Shard: `node-leios`
  - **Location**: `node-app/src/main/java/com/zw3rk/bean/node/leios/LeiosProducerService.java:2875-2895,3470-3605`
  - **Symbol**: `LeiosProducerService.startVotePulse`, `LeiosProducerService.tryVoteRespin`
  - **Failure**: In `LeiosProducerService.tryVoteRespin(long now)` (`LeiosProducerService.java:3470-3605`), `paramsAt(ctx.announceSlot).withinVoteWindow(ctx.announceSlot, now)` is checked at line 3470 before synchronous `closureCheckOnce(ctx)` runs under `ENFORCE` (`LeiosProducerService.java:3502-3517`). If `closureCheckOnce(ctx)` takes long enough for the live slot clock to cross `announceSlot + 3 * L_hdr + L_vote` (`+7`), `tryVoteRespin` does not re-read `currentSlot` and still reserves the durable vote guard, signs the vote, and diffuses it using the stale pre-check `now`.
  - **Impact**: A slow synchronous closure check under `ENFORCE` can cause a producer to sign and broadcast a Leios vote after the voting window has closed.
  - **Hunter evidence**: Codex Round 7 (`GPT-6.1-Sol` + `GPT-6-Astra`) `R7-LEIOS-3` — traced `LeiosProducerService.startVotePulse` (`:2875-2895`) and `tryVoteRespin` (`:3470-3605`) against `LeiosVoting.hs:310-317, 371-389`.
  - **Verifier `LeiosProducerService.java:2875-2895,3470-3605`**: Confirmed on `master @ 4b1d311b5`. Storing the `LongSupplier currentSlot` from `startVotePulse` in `private volatile LongSupplier voteCurrentSlot` (with a package-private `setVoteClock(LongSupplier)` setter for tests), re-reading `long postCheckNow = voteCurrentSlot != null ? Math.max(now, voteCurrentSlot.getAsLong()) : now;` after `closureCheckOnce(ctx)` succeeds, re-verifying `paramsAt(ctx.announceSlot).withinVoteWindow(ctx.announceSlot, postCheckNow)` before `reserveVote`, and using `postCheckNow` for the epoch check at line 3576 prevents post-deadline vote emission.

- [x] `CON7-3` · **Medium** · **Confirmed** · Shard: `node-app`
  - **Location**: `node-app/src/main/java/com/zw3rk/bean/node/FromGenesisEpochNonce.java:365-395,438-458,493-520,570-618`
  - **Symbol**: `FromGenesisEpochNonce.rebuild`, `FromGenesisEpochNonce.refoldFromStore`, `FromGenesisEpochNonce.maybeReconcileAtEpochRollover`, `FromGenesisEpochNonce.healFromStore`
  - **Failure**: Unlike `SettledNonceCheckpointer.advance` (`SettledNonceCheckpointer.java:186-205`), which refuses a from-genesis fold when `b.blockNo() != 0 || !chainDb.holdsGenesis()`, `FromGenesisEpochNonce.rebuild(ChainDb)` (`FromGenesisEpochNonce.java:365-395`) and `refoldFromStore()` (`FromGenesisEpochNonce.java:570-618`) call `chainDb.next(null)` on a front-pruned `ChainDb` (`!chainDb.holdsGenesis()` or `cursor.get().blockNo() != 0`) and fold the surviving suffix directly onto `η₀` (`shelleyGenesisHash`) without recording a hole, leaving `holes.isEmpty() == true` and serving an incorrect epoch nonce for block forging (`PrunedReplayProbe.java`). In addition, `maybeReconcileAtEpochRollover` (`FromGenesisEpochNonce.java:438-458`) and `healFromStore` (`FromGenesisEpochNonce.java:493-520`) invoke `refoldFromStore()` even after `--history-retention` has pruned the genesis prefix from `ChainDb`, overwriting valid live in-memory nonce state.
  - **Impact**: On a front-pruned `ChainDb` without a settled nonce checkpoint (or after runtime history pruning across an epoch rollover), `FromGenesisEpochNonce` computes a wrong epoch nonce without recording a hole, causing forged headers to use an invalid VRF nonce.
  - **Hunter evidence**: Codex Round 7 (`GPT-6.1-Sol` + `GPT-6-Astra`) `R7-RUNTIME-1` — traced `FromGenesisEpochNonce.java:365-618` against `SettledNonceCheckpointer.java:186-205` and reproduced with `PrunedReplayProbe.java`.
  - **Verifier `FromGenesisEpochNonce.java:365-395,438-458,493-520,570-618`**: Confirmed on `master @ 4b1d311b5`. Recording `recordHole(0L, UNKNOWN_STABILITY_WINDOW, "front-pruned store starts at block " + cursor.get().blockNo())` in `rebuild(ChainDb)` and `refoldFromStore()` whenever `cursor.isPresent() && (cursor.get().blockNo() != 0 || !chainDb.holdsGenesis())`, and skipping `refoldFromStore()` in `maybeReconcileAtEpochRollover()` and `healFromStore()` when `!chainDbForRefold.holdsGenesis()`, prevents silent mis-folding on front-pruned stores.

---

# Round 8 Follow-Up Audit Findings (2026-10-23)

Independent double-verified findings from the Round 8 `GPT-6-Astra` (`xhigh`) 3-subagent specification-conformance and differential audit pass (cross-checked against `cardano-bean` `master @ 38abb7076`, local executable serialization checks in `Round8CodecCheck.java`, and pinned upstream `cardano-ledger-505fa722`, `plutus 1.71.0.0`, `ouroboros-consensus-5cc95f4c`, `ouroboros-network-96ee6e0e`, and `mithril-upstream`).

## Section 18 — Round 8 Plutus, Conway & Dijkstra Ledger (`PLT8-1`, `CBOR8-1`, `LED8-1`–`LED8-2`)

- [x] `PLT8-1` · **High** · **Confirmed** · Shard: `ledger-conway` / `ledger-dijkstra`
  - **Location**: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ScriptContextBuilder.java:302-327,1285-1315`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/HardForkApplyTxErrCodec.java:2447-2496`, `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraPhase2.java:438-515,762-780`
  - **Symbol**: `ScriptContextBuilder.txInfoV3`, `ScriptContextBuilder.ContextError.Reason`, `HardForkApplyTxErrCodec.conwayContextError`, `DijkstraPhase2.TopContext.arguments`, `DijkstraPhase2.encodeConwayContextError`
  - **Failure**: At `protocolMajor >= 11`, `ScriptPurposePlan.build` (`ScriptPurposePlan.java:529-544`) intentionally stops rejecting overlapping spending inputs and reference inputs at Phase-1 (`BabbageNonDisjointRefInputs` is gated to PV 9 and PV 10), because upstream moves the check into PlutusV3 context translation (`checkReferenceInputsNotDisjointFromInputs` in `Cardano/Ledger/Conway/TxInfo.hs:510-512,825-836` at `pvMajor >= 11` and unconditionally in `Cardano/Ledger/Dijkstra/TxInfo.hs:447-449`, producing `ReferenceInputsNotDisjointFromInputs` — Conway `ContextError` tag `15`). While `V4TxInfoBuilder.requireDisjoint` (`V4TxInfoBuilder.java:374,578-590`) implements this check for PlutusV4, `ScriptContextBuilder.txInfoV3` (`ScriptContextBuilder.java:1285-1315`) and `DijkstraPhase2.TopContext.arguments` (`DijkstraPhase2.java:762-780`) omit it completely for PlutusV3, and neither `HardForkApplyTxErrCodec.conwayContextError` nor `DijkstraPhase2.encodeConwayContextError` encodes Conway `ContextError` tag `15` (`[15, nonEmptySet<TxIn>]`).
  - **Impact**: Consensus divergence at PV 11+ and in Dijkstra: transactions with overlapping spending and reference inputs that execute a PlutusV3 script are evaluated instead of failing Phase-2 context collection with `CollectErrors [BadTranslation (ReferenceInputsNotDisjointFromInputs ...)]` on both `is_valid=true` and `is_valid=false` branches.
  - **Hunter evidence**: Codex Round 8 (`GPT-6-Astra`) `PLT8-1` — traced `ScriptContextBuilder.txInfoV3` (`ScriptContextBuilder.java:1289-1295`), `ScriptPurposePlan.java:529-544`, and `DijkstraPhase2.java:762-777` against `Cardano/Ledger/Conway/TxInfo.hs:268-269,510-512,825-836` and `Cardano/Ledger/Dijkstra/TxInfo.hs:447-449`.
  - **Verifier `ScriptContextBuilder.java:302-327,1285-1315`, `HardForkApplyTxErrCodec.java:2447-2496`, `DijkstraPhase2.java:438-515,762-780`**: Confirmed on `master @ 38abb7076`. Adding `REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS` (carrying the sorted non-empty overlapping `List<Tx.TxIn>`) to `ScriptContextBuilder.ContextError`, checking disjointness in `ScriptContextBuilder.txInfoV3` after resolving `inputsV2(tx.inputs(), utxo)` and `inputsV2(tx.referenceInputs(), utxo)` and before `outputsV2(tx.outputs())` whenever `protocolMajor >= 11` (and passing `protocolMajor >= 11` from `DijkstraPhase2` top-level V3 context translation), and encoding tag `15` (`[15, #6.258([...])]`) in `HardForkApplyTxErrCodec.conwayContextError` and `[16, [15, #6.258([...])]]` in `DijkstraPhase2.encodeConwayContextError` aligns Conway PV 11+ and Dijkstra V3 context translation with `cardano-ledger`.

- [x] `CBOR8-1` · **Medium** · **Confirmed** · Shard: `ledger-conway`
  - **Location**: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/HardForkApplyTxErrCodec.java:162-172,1738-1782,2077-2084,2500-2576`
  - **Symbol**: `HardForkApplyTxErrCodec.decodeFirst`, `HardForkApplyTxErrCodec.readTxInList`, `HardForkApplyTxErrCodec.readCredentialList`, `HardForkApplyTxErrCodec.readLanguageList`, `HardForkApplyTxErrCodec.readCollectErrors`, `HardForkApplyTxErrCodec.readDijkstraSubTxFailures`
  - **Failure**: `HardForkApplyTxErrCodec.beginColl` (`HardForkApplyTxErrCodec.java:2099-2110`) encodes collections with `> 23` elements as indefinite-length CBOR arrays (`0x9f ... 0xff`) matching `cardano-ledger-binary`'s `encodeFoldableEncoder` (`indefListLen = 23`). However, `HardForkApplyTxErrCodec.decodeFirst` (`HardForkApplyTxErrCodec.java:166`) checks `if (r.readArrayHeader() < 1) return Optional.empty()`. Because `CborReader.readArrayHeader()` returns `CborReader.INDEFINITE` (`-1`) for `0x9f`, `decodeFirst` treats every failure list with `>= 24` elements as empty (`Optional.empty()`). Likewise, inner collection decoders (`readTxInList`, `readCredentialList`, `readKeyHashList`, `readLanguageList`, `readCollectErrors`, `readPurposeList`, `readGovActionIdList`, `readSizedOutputs`, `readDijkstraSubTxFailures`) do `long n = r.readArrayHeader(); for (long i = 0; i < n; i++)`, reading `0` elements and failing on unconsumed bytes when `n == CborReader.INDEFINITE`.
  - **Impact**: `LedgerApplyTxErrorDecoder.decodeFirst` fails to decode any predicate-failure list or nested collection with `>= 24` entries produced by `HardForkApplyTxErrCodec` or an upstream Haskell node.
  - **Hunter evidence**: Codex Round 8 (`GPT-6-Astra`) `X8-1` — verified with executable check `Round8CodecCheck.java`: encoding 1, 23, and 24 `FeeTooSmallUTxO` failures for Conway and Dijkstra decoded as `present`, `present`, and `absent` respectively.
  - **Verifier `HardForkApplyTxErrCodec.java:162-172,1738-1782,2077-2084,2500-2576`**: Confirmed on `master @ 38abb7076`. Handling `CborReader.INDEFINITE` in `decodeFirst` (checking `r.isBreak()` for emptiness on indefinite outer lists) and in the inner collection readers (`while (!r.isBreak()) { ... } r.readBreak();`) restores full round-trip parity above 23 elements.

- [x] `LED8-1` · **Medium** · **Confirmed** · Shard: `ledger-conway`
  - **Location**: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/api/LedgerAccountingGovernanceState.java:364-373,554-571,809-911,1160-1190`
  - **Symbol**: `LedgerAccountingGovernanceState.fromSnapshot`, `LedgerAccountingGovernanceState.apply`, `LedgerAccountingGovernanceState.evolveCommittee`, `LedgerAccountingGovernanceState.encode`, `LedgerAccountingGovernanceState.decode`
  - **Failure**: In `Cardano/Ledger/Conway/Rules/GovCert.hs:197-208`, `AuthCommitteeHotKey` and `ResignCommitteeColdKey` are valid for any cold credential that is either a current committee member or a pending member proposed in an active `UpdateCommittee` governance action (`proposalsAddVoteCommitteeColdCreds`), and their authorization/resignation is stored in `csCommitteeCreds` (`VState`), which is then intersected with `committeeMembers` upon enactment (`Conway/Rules/Epoch.hs:423-427`). In `LedgerAccountingGovernanceState`, authorizations and resignations are stored only inside `Map<Credential, Member> committeeMembers`: `fromSnapshot` (`:364-373`) discards `committeeAuthorizations` entries for non-seated cold keys, `apply` (`:554-571`) ignores `CommitteeHotAuthorized` and `CommitteeColdResigned` when `nextMembers.get(cold) == null`, and `evolveCommittee` (`:1178-1185`) initializes newly seated members with `Optional.empty()` and `resigned = false`.
  - **Impact**: A pending committee member who authorizes a hot key or resigns before the epoch boundary that enacts their `UpdateCommittee` proposal loses that authorization or resignation in `LedgerAccountingGovernanceState`, causing subsequent accounting committee tallies and health checks to miscount the member.
  - **Hunter evidence**: Codex Round 8 (`GPT-6-Astra`) `L8-1` — traced `LedgerAccountingGovernanceState.java:364-372,558-569,1178-1184` against `Conway/Rules/GovCert.hs:197-208`, `Conway/Rules/Enact.hs:108-134`, and `Conway/Rules/Epoch.hs:423-427`.
  - **Verifier `LedgerAccountingGovernanceState.java:364-373,554-571,809-911,1160-1190`**: Confirmed on `master @ 38abb7076`. Retaining pending authorizations/resignations (`Map<Credential, Optional<Credential>> pendingAuthorizations` for cold credentials not yet in `committeeMembers` that are either seeded in `fromSnapshot` or authorized/resigned while present in `proposedCommitteeAdditions(nextGov)`), consulting and pruning `pendingAuthorizations` in `evolveCommittee` (matching `Map.intersection csCommitteeCreds (committeeMembers committee)` at `Epoch.hs:423-427`), and persisting non-empty `pendingAuthorizations` in `encode()`/`decode()` while keeping the 15-element v4 encoding byte-identical when `pendingAuthorizations` is empty fixes the state loss without breaking existing checkpoint tests.

- [x] `LED8-2` · **Low** · **Confirmed** · Shard: `ledger-conway`
  - **Location**: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/CertState.java:248-258,463-490`
  - **Symbol**: `CertState.applyPoolRegisterCert`, `CertState.encode`, `CertState.decode`
  - **Failure**: First, in `CertState.applyPoolRegisterCert` (`CertState.java:248-258`), `boolean isNewPool = !poolDeposits.containsKey(poolIdHex)` is computed, but `put(poolDeposits, poolIdHex, deposit)` unconditionally overwrites the pool's recorded deposit even on re-registration (`!isNewPool`), whereas `Cardano/Ledger/Shelley/Rules/Pool.hs:262-306` records `sppDeposit` only when `isNewPool` and preserves the original deposit on re-registration. Second, `CertState.encode()` (`CertState.java:463-472`) and `CertState.decode()` (`CertState.java:476-490`) serialize only the 5 original maps and drop `poolVrfKeyHashes` and `poolFutureVrfKeyHashes`, losing all active and staged VRF ownership claims across a `CertState.encode()`/`decode()` round-trip.
  - **Impact**: `CertState.poolDeposit(poolIdHex)` returns the updated protocol parameter instead of the historical deposit after pool re-registration across a `poolDeposit` change, and `CertState.decode(state.encode())` drops active and future pool VRF key hash ownership maps used by `UniquePoolVrf`.
  - **Hunter evidence**: Codex Round 8 (`GPT-6-Astra`) `L8-2` + `L8-3` — traced `CertState.java:248-258,463-490` against `Cardano/Ledger/Shelley/Rules/Pool.hs:262-306`.
  - **Verifier `CertState.java:248-258,463-490`**: Confirmed on `master @ 38abb7076`. Preserving `poolDeposits` when `!isNewPool` in `applyPoolRegisterCert` (leaving `registerPool(String, long)` direct setter behavior intact for existing callers) and emitting an 8-element CBOR array in `CertState.encode()` when `poolVrfKeyHashes` or `poolFutureVrfKeyHashes` is non-empty (while keeping the 6-element v2 array when both VRF maps are empty so `CertStateTest` remains byte-identical) fixes both issues cleanly.

---

## Section 19 — Round 8 Network Protocols & Mithril (`NET8-1`–`NET8-2`, `CON8-1`)

- [x] `NET8-1` · **Medium** · **Confirmed** · Shard: `network-protocols`
  - **Location**: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/HandshakeServer.java:238-240`, `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/HandshakeClient.java:148-199`
  - **Symbol**: `HandshakeServer.decide`, `HandshakeClient.negotiate`, `HandshakeClient.validateAccepted`
  - **Failure**: In `HandshakeServer.decide` (`HandshakeServer.java:238-240`), accepting a peer's version constructs `VersionData ours = new VersionData(networkMagic, false, peerSharing, false)` from the server's local configuration alone and sends and returns `ours`, ignoring `offered.initiatorOnly()` and `offered.peerSharing()`. In `Cardano/Network/NodeToNode/Version.hs:129-143` and `Ouroboros/Network/PeerSelection/PeerSharing.hs:29-32`, `acceptVersion` computes the negotiated `VersionData`: `diffusionMode = InitiatorOnlyDiffusionMode` if either side is initiator-only (`ours.initiatorOnly() || offered.initiatorOnly()`), and `peerSharing = PeerSharingEnabled` only if both sides enable peer sharing (`peerSharing == Handshake.PEER_SHARING_ENABLED && offered.peerSharing() == Handshake.PEER_SHARING_ENABLED ? Handshake.PEER_SHARING_ENABLED : Handshake.PEER_SHARING_DISABLED`).
  - **Impact**: When a peer proposes `initiatorOnly = true` or `peerSharing = PEER_SHARING_DISABLED` to a listener configured with `peerSharing = PEER_SHARING_ENABLED`, `HandshakeServer` sends and returns `initiatorOnly = false` and `peerSharing = PEER_SHARING_ENABLED` instead of the negotiated intersection (`initiatorOnly = true`, `peerSharing = PEER_SHARING_DISABLED`).
  - **Hunter evidence**: Codex Round 8 (`GPT-6-Astra`) `NM8-1` — compared `HandshakeServer.java:238-240` against `Cardano/Network/NodeToNode/Version.hs:129-143` and `Ouroboros/Network/PeerSelection/PeerSharing.hs:29-32`.
  - **Verifier `HandshakeServer.java:238-240`, `HandshakeClient.java:148-199`**: Confirmed on `master @ 38abb7076`. Computing `VersionData agreed = new VersionData(networkMagic, offered.initiatorOnly(), (peerSharing == Handshake.PEER_SHARING_ENABLED && offered.peerSharing() == Handshake.PEER_SHARING_ENABLED) ? Handshake.PEER_SHARING_ENABLED : Handshake.PEER_SHARING_DISABLED, false)` in `HandshakeServer.decide` (and intersecting `initiatorOnly` and `peerSharing` in `HandshakeClient.negotiate` when local `initiatorOnly` is `true` or local `peerSharing` is `PEER_SHARING_DISABLED`) matches `acceptVersion` while keeping `HandshakePeerSharingTest` and `HandshakeServerTest` green.

- [x] `NET8-2` · **Medium** · **Confirmed** · Shard: `network-protocols`
  - **Location**: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/DemoLeiosFetch.java:513,589-601,646-663`, `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/DemoLeiosNotify.java:395-400,430-434,485-496`, `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/demo/DemoPoint.java:46-51`
  - **Symbol**: `DemoLeiosFetch.decodeW41`, `DemoLeiosFetch.readBlock`, `DemoLeiosNotify.decode`, `DemoLeiosNotify.decodeW41`, `DemoLeiosNotify.readVotes`, `DemoPoint.decode`
  - **Failure**: First, in `DemoLeiosFetch.decodeW41` (`DemoLeiosFetch.java:513`), `case 4` (`MsgLeiosBlockTxs`) calls `readBlockTxs(r, WireGeneration.W41)` directly instead of `readPublishedBlockTxs` (`:589-601`), omitting the check that the transaction list length equals the number of set bits in the reply bitmaps (`LeiosDemoOnlyTestFetch.hs:378-385`). Second, at the CBOR decoding boundaries for `DemoPoint.decode` (`DemoPoint.java:46-51`), `DemoLeiosNotify.readVotes` (`DemoLeiosNotify.java:485-496`), `DemoLeiosFetch.readBlock` (`DemoLeiosFetch.java:646-647`), and `DemoLeiosNotify` `BlockOffer` (`DemoLeiosNotify.java:395-400,430-434`), `DemoPoint.decode` discards `r.readArrayLen()` without requiring `2` and does not check `ebHash.length == 32`; `readVotes` discards `r.readArrayLen()` without requiring `3`, does not check `rbHash.length == 32` or `sig.length == 48`, and only bounds `voterId` to Java `int` instead of `Word16` (`0..65535`); and EB reference sizes and `BlockOffer` sizes are read as unchecked `uint64` instead of `Word32` (`0..0xFFFF_FFFFL`) per `LeiosDemoTypes.hs:200-203,1272-1281,1350-1355` and `LeiosDemoOnlyTestNotify.hs:375-378`.
  - **Impact**: Malformed W41 `MsgLeiosBlockTxs` replies whose transaction count disagrees with their bitmaps are accepted by the W41 decoder (and truncated via `Math.min` in `LeiosEbFollower`), and malformed `LeiosPoint`, `Vote`, `TxRef`, and `BlockOffer` wire payloads outside the pinned Haskell `Word16`/`Word32`/fixed-byte domains are accepted without decoder rejection.
  - **Hunter evidence**: Codex Round 8 (`GPT-6-Astra`) `NM8-2` + `NM8-3` — compared `DemoLeiosFetch.java`, `DemoLeiosNotify.java`, and `DemoPoint.java` against `LeiosDemoOnlyTestFetch.hs:369-387`, `LeiosDemoOnlyTestNotify.hs:375-378`, and `LeiosDemoTypes.hs:200-203,1272-1281,1350-1355`.
  - **Verifier `DemoLeiosFetch.java:513,589-601,646-663`, `DemoLeiosNotify.java:395-400,430-434,485-496`, `DemoPoint.java:46-51`**: Confirmed on `master @ 38abb7076`. Enforcing the bitmap popcount check in `DemoLeiosFetch.decodeW41` (`case 4`), requiring array length `2` and `ebHash.length == 32` in `DemoPoint.decode(DemoCbor)` (leaving the `DemoPoint` record constructor permissive for unit-test stubs like `LeiosClosureSourcesTest`), requiring array length `3`, `rbHash.length == 32`, `voterId` in `0..0xFFFF`, and `sig.length == 48` in `DemoLeiosNotify.readVotes`, and requiring `Word32` (`0..0xFFFF_FFFFL`) on decoded EB reference sizes and `BlockOffer` sizes aligns the Leios wire decoders with `ouroboros-consensus`.

- [x] `CON8-1` · **Low** · **Confirmed** · Shard: `node-diagnostics`
  - **Location**: `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilStmVerifier.java:262-281`, `node-diagnostics/src/main/java/com/zw3rk/bean/diagnostics/mithril/MithrilCertificate.java:149,165-168,188-193`
  - **Symbol**: `MithrilStmVerifier.bytesOf`, `MithrilStmVerifier.asLong`, `MithrilCertificate.parse`, `MithrilCertificate.cardanoDatabaseBeacon`, `MithrilCertificate.intOf`
  - **Failure**: `DiagnosticsJson.number()` (`DiagnosticsJson.java:190-198`) parses integral JSON numbers in `Long` range as `Long` and fractional or overflowing JSON numbers as `Double`. However, `MithrilStmVerifier.asLong(Object)` (`MithrilStmVerifier.java:279-281`) calls `((Number) n).longValue()`, silently truncating fractional `Double` values or clamping overflowing `Double` values to `Long.MAX_VALUE`/`Long.MIN_VALUE`, and `MithrilStmVerifier.bytesOf` (`:262-269`) casts `(byte) asLong(arr.get(i))` without checking `0..255`. Similarly, `MithrilCertificate.parse` (`:149`), `cardanoDatabaseBeacon` (`:165-168`), and `intOf` (`:188-193`) convert `epoch`, `immutable_file_number`, `k`, and `m` through `Number.doubleValue()` / `Number.longValue()` without requiring an integral `Long` or checking `int` bounds.
  - **Impact**: Malformed Mithril certificate or STM proof JSON containing fractional numbers, overflowing integers, or out-of-range byte values (`< 0` or `> 255`) is silently coerced instead of being rejected at the parser boundary as in Rust `serde`.
  - **Hunter evidence**: Codex Round 8 (`GPT-6-Astra`) `NM8-4` — compared `MithrilStmVerifier.java:262-281` and `MithrilCertificate.java:147-193` against `mithril-stm` Rust `serde::Deserialize` types (`u8`, `u64`, `usize`).
  - **Verifier `MithrilStmVerifier.java:262-281`, `MithrilCertificate.java:149,165-168,188-193`**: Confirmed on `master @ 38abb7076`. Requiring `n instanceof Long l` in `MithrilStmVerifier.asLong`, checking `0 <= v && v <= 255` in `MithrilStmVerifier.bytesOf`, and requiring `Long` (with `Math.toIntExact` in `intOf`) for `epoch`, `immutable_file_number`, `k`, and `m` in `MithrilCertificate` rejects non-integral and out-of-domain JSON numbers cleanly.


## Round 9 Audit Findings (Codex GPT-6-Astra Conformance & Security Pass — 2026-10-23)

### Ledger, Governance & Mempool (`LED9-1`–`LED9-3`, `MEM9-1`)

- [x] **LED9-1. [high] [security] `GovStateChecks.malformedParameterChange` checks only `govActionLifetime == 0` and `nOpt == 0`, omitting the empty-update check and the remaining 11 `ppuWellFormed` non-zero clauses**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/GovStateChecks.java:259-278`
  - Symbol: `GovStateChecks.malformedParameterChange`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:936-955`, `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:1149-1166`, invoked by `Rules/Gov.hs:393-399, 501-502`) defines `ppuWellFormed pv ppu` as the conjunction of: (a) `ppu /= emptyPParamsUpdate` (non-empty map), (b) ten ungated `/= 0` checks (`maxBBSize` key `2`, `maxTxSize` key `3`, `maxBHSize` key `4`, `maxValSize` key `22`, `collateralPercentage` key `23`, `committeeMaxTermLength` key `28`, `govActionLifetime` key `29`, `poolDeposit` key `6`, `govActionDeposit` key `30`, `drepDeposit` key `31`), (c) `coinsPerUTxOByte /= 0` (key `17`) outside Conway bootstrap (`protocolMajor != 9`), (d) `nOpt /= 0` (key `8`) from `protocolMajor >= 11`, and (e) in Dijkstra (`protocolMajor >= 12`), `eMax /= 0` (key `7`). `GovStateChecks.malformedParameterChange` (`GovStateChecks.java:259-278`) decodes via `EnactedParamUpdate.decode` and checks only `govActionLifetime == 0` (key `29`) and `protocolMajor >= 11 && nOpt == 0` (key `8`), accepting empty `{}`/`bf ff` `ParameterChange` maps and zero values for the other 11 required non-zero fields.
  - Impact: Both mempool admission (`LedgerValidator.applyTransaction`) and block validation (`LedgerValidator.applyBlockTransaction`) accept `ParameterChange` governance proposals that upstream `cardano-ledger` rejects in Phase 1 with `MalformedProposal` (`ConwayGovPredFailure` tag 1).
  - Hunter evidence: Source differential against `Conway/PParams.hs:936-955` and `Dijkstra/PParams.hs:1149-1166` (`codex-round9-astra-conformance.md` `R9-L1`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/GovStateChecks.java:259-278`: Confirmed lines 269–277 check only `govActionLifetime` and `nOpt` while lines 251–252 note that the remaining `ppuWellFormed` clauses were not yet implemented.
  - Reason: Reading `change.protocolParamUpdate()` with `PParamUpdateGrammar.read(new CborReader(MemorySegment.ofArray(raw)), PParamUpdateGrammar.storedRules(), sink)` in `GovStateChecks.malformedParameterChange`, rejecting an empty map (`len == 0` or `len < 0 && head.tryReadBreak()`), and rejecting `value == 0` in `sink.word(key, value)` for keys `2, 3, 4, 6, 22, 23, 28, 29, 30, 31`, key `17` when `protocolMajor != 9`, key `8` when `protocolMajor >= 11`, and key `7` when `protocolMajor >= 12` enforces the complete Conway and Dijkstra `ppuWellFormed` predicate.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **LED9-2. [high] [security] `LedgerValidator.readsDRepRegistrations`, `drepCredentials`, and `requireDRepRegistrations` omit `Cert.UpdateDRep` membership checks against `vsDReps`**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1065-1074,1105-1113,5284-5326`
  - Symbol: `LedgerValidator.readsDRepRegistrations`, `LedgerValidator.drepCredentials`, `LedgerValidator.requireDRepRegistrations`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:255-258`, delegated by `Dijkstra/Rules/GovCert.hs:116`) requires `Map.member cred (certState ^. certVStateL . vsDRepsL) ?! ConwayDRepNotRegistered cred` for `ConwayUpdateDRep cred mAnchor` (certificate tag 18). In `LedgerValidator.java`, `readsDRepRegistrations` (`:1071`), `drepCredentials` (`:1106-1112`), and `requireDRepRegistrations` (`:5298-5325`) handle `Cert.RegDRep` and `Cert.UnRegDRep` but ignore `Cert.UpdateDRep`.
  - Impact: An armed validator (`enforceRegistrationRules`) accepts a transaction containing `Cert.UpdateDRep` for an unregistered DRep (or for a DRep deregistered by an earlier `UnRegDRep` certificate in the same transaction), whereas `cardano-ledger` rejects it with `ConwayDRepNotRegistered`.
  - Hunter evidence: Source differential against `Conway/Rules/GovCert.hs:255-258` (`codex-round9-astra-conformance.md` `R9-L2`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:1065-1074,1105-1113,5284-5326`: Confirmed `readsDRepRegistrations`, `drepCredentials`, and `requireDRepRegistrations` only match `Cert.RegDRep` and `Cert.UnRegDRep`.
  - Reason: Including `Cert.UpdateDRep` in `readsDRepRegistrations` (`:1071`) and `drepCredentials` (`:1109`), and adding a `case Cert.UpdateDRep u ->` branch in `requireDRepRegistrations` (`:5321`) that checks `Boolean inTx = registeredInTx.get(u.drep()); if (!(inTx != null ? inTx : drepRegistrations.isRegistered(u.drep())))` and throws `ValidationException` with `new ConwayApplyTxErr.DRepNotRegistered(wireCredential(u.drep()))` (without mutating `registeredInTx`) aligns DRep update validation with `GovCert.hs:255-258`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **LED9-3. [medium] [security] `ProtocolParams.minUtxo` and `LedgerValidator.requireMinUtxo` use signed 64-bit arithmetic and comparison instead of unsigned `Word64` / `BigInteger`**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ProtocolParams.java:658-661`, `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:2982-3013`
  - Symbol: `ProtocolParams.minUtxo`, `LedgerValidator.requireMinUtxo`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:678-686`, `Babbage/Rules/Utxo.hs:318-337`) computes the minimum UTxO coin as `Coin ((160 + sizedSize txOut) * unCoin (unCoinPerByte coinsPerUTxOByte))` over arbitrary-precision `Integer` and compares against the unsigned `Word64` output coin. In `cardano-bean`, `LedgerValidator.requireMinUtxo` (`LedgerValidator.java:2983`) skips the check when `pparams.coinsPerUtxoByte() <= 0` (treating unsigned `Word64` values with bit 63 set as disabled), `ProtocolParams.minUtxo(long)` (`ProtocolParams.java:659-661`) multiplies `(MIN_UTXO_OVERHEAD + serializedSize) * coinsPerUtxoByte` in signed 64-bit `long` (which can overflow), and `LedgerValidator.java:2997` compares `output.value().coin() < minCoin` as signed `long`.
  - Impact: Large unsigned `Word64` values of `coinsPerUtxoByte` or `output.value().coin()` either bypass `requireMinUtxo`, overflow the `minUtxo` product, or miscompare high-bit output coins as negative.
  - Hunter evidence: Source differential against `Babbage/TxOut.hs:678-686` and `Babbage/Rules/Utxo.hs:318-337` (`codex-round9-astra-conformance.md` `R9-L3`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ProtocolParams.java:658-661` and `LedgerValidator.java:2982-3013`: Confirmed signed `<= 0` guard, signed `long` multiplication, and signed `<` coin comparison.
  - Reason: Adding `ProtocolParams.minUtxoExact(long serializedSize)` returning the exact `BigInteger` product of `160 + serializedSize` and the unsigned `Word64` magnitude of `coinsPerUtxoByte`, changing the guard at `LedgerValidator.java:2983` to `pparams.coinsPerUtxoByte() == 0`, and comparing the unsigned `Word64` magnitude of `output.value().coin()` against `minUtxoExact` eliminates signed overflow and signed comparison mismatches.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **MEM9-1. [low] [security] `Mempool.measures` computes `reference_scripts_bytes` against the post-replay `this.working` UTxO view after spending inputs have already been removed**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:6119-6123`
  - Symbol: `Mempool.measures`
  - Confirming reads: 2
  - Failure: Upstream `ouroboros-consensus-5cc95f4c` (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:772-776`, `Ouroboros/Consensus/Mempool/Update.hs:355,438`) computes each mempool transaction's `reference_scripts_bytes` measure (`txNonDistinctRefScriptsSize` over `inputs ∪ referenceInputs`) against the UTxO state *before* the transaction's inputs are consumed, and sums the stored per-tx measures for `LocalTxMonitor` `MsgReplyGetMeasures`. In `Mempool.measures(Collection<Tx> txs)` (`Mempool.java:6119-6123`), `validator.referenceScriptsSize(level.conway())` queries `this.working`, from which every accepted transaction's spending inputs (`tx.inputs()`) have already been removed by `applyDelta` / `spendAndProduce` (`Mempool.java:4755, 5229`).
  - Impact: Reference scripts carried on spending inputs of held mempool transactions (or on reference inputs consumed as spending inputs by later held transactions) are omitted from `reference_scripts_bytes.size` reported by `Mempool.measures` / `LocalTxMonitor`.
  - Hunter evidence: Source differential against `Shelley/Ledger/Mempool.hs:772-776` and `Mempool/Update.hs:355` (`codex-round9-astra-conformance.md` `R9-NET-1`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:4731-4756,5227-5235,6105-6136`: Confirmed `this.working` removes `tx.inputs()` on admission and revalidation, so `validator.referenceScriptsSize(level.conway())` in `measures(Collection<Tx>)` sees `null` for any spent input.
  - Reason: Evaluating `referenceScriptsSize` in `Mempool.measures(Collection<Tx> txs)` over a progressive `OverlayUtxoMap` rooted at `validationBase != null ? validationBase : base` (falling back to `working.get(in)` if an ancestor is not in `txs`) and calling `applyDeltaTo(measureUtxo, level.conway())` after measuring each transaction preserves each transaction's pre-spend input and reference-input scripts.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



### Consensus & Network Protocols (`CON9-1`, `NET9-1`, `NET9-2`)

- [x] **CON9-1. [low] [security] `LeiosCert` enforces no upper bound on `signers` bitfield byte length (`maxLeiosCertSignersBytes = 8192`) and rejects indefinite-length 2-element CBOR arrays**
  - Status: Open — Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosCert.java:58-69,148-156`
  - Symbol: `LeiosCert.<init>`, `LeiosCert.decode`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:715-728`, `eras/dijkstra/impl/cddl/data/dijkstra.cddl:937`) decodes `LeiosCert` via `decodeRecordNamed "LeiosCert" (const 2)` (which accepts both definite 2-element arrays and indefinite arrays closed by a break after 2 elements) and caps the `signers` bitfield at `maxLeiosCertSignersBytes = 8192` bytes. `LeiosCert.java:58-69, 148-156` enforces no `<= 8192` upper bound on `signers.length` and rejects `n == CborReader.INDEFINITE` (`-1`) in `LeiosCert.decode(CborReader)`.
  - Impact: `LeiosCert.decode` accepts arbitrarily large `signers` byte strings up to the enclosing frame limit while rejecting valid indefinite-length 2-element `LeiosCert` CBOR records accepted by `cardano-ledger`.
  - Hunter evidence: Source differential against `DecCBOR.hs:715-728` and `dijkstra.cddl:937` (`codex-round9-astra-conformance.md` `R9-CON-2`).
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosCert.java:58-69,148-156`: Confirmed `LeiosCert` has no `MAX_SIGNERS_BYTES = 8192` check and `decode(CborReader)` requires `n == 2`.
  - Reason: Enforcing `signers.length <= MAX_SIGNERS_BYTES` (`8192`) in `LeiosCert` (while preserving the existing `signers.length == 0` rejection tested by `LeiosCertTest`) and accepting `n == 2 || n == CborReader.INDEFINITE` (requiring `r.tryReadBreak()` after the 2 elements when indefinite) in `LeiosCert.decode(CborReader)` aligns `LeiosCert` with `DecCBOR.hs:715-728`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **NET9-1. [low] [security] `Mux.readSdu` accepts inbound 0-length SDU frames (`sdu.length() == 0`) that `ouroboros-network` rejects as `SDUDecodeError "short SDU"`**
  - Status: Open — Confirmed
  - Shard: `network-mux`
  - Location: `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:968-981`
  - Symbol: `Mux.readSdu`
  - Confirming reads: 2
  - Failure: Upstream `ouroboros-network-96ee6e0e` (`network-mux/src/Network/Mux/Codec.hs:61-72`) requires `mhLength > 0` in `decodeMuxSDUHeader` and fails with `SDUDecodeError "short SDU"` when an inbound SDU header advertises `mhLength == 0`. In `Mux.readSdu` (`Mux.java:968-981`), only `sdu.length() > sduCap` is rejected; when `sdu.length() == 0`, `readSdu` allocates `new byte[0]`, skips `bearer.readFully`, and returns an empty `Sdu`.
  - Impact: A remote peer can send 8-byte zero-length SDU headers that `ouroboros-network` immediately rejects at the mux framing layer, causing `Mux.readLoop` to allocate and dispatch empty SDU payloads without advancing mini-protocol CBOR decoding.
  - Hunter evidence: Source differential against `Network/Mux/Codec.hs:61-72` (`codex-round9-astra-conformance.md` `R9-NET-2`).
  - Verifier `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:968-981`: Confirmed `Mux.readSdu` permits `sdu.length() == 0` and skips `bearer.readFully` when `sdu.length() == 0`.
  - Reason: Rejecting `sdu.length() == 0` with `throw new MuxException("short SDU: SDU length must be > 0 for mini-protocol " + protocolId);` in `Mux.readSdu` before payload allocation matches `Network/Mux/Codec.hs:61-72` while keeping `SduHeader` unit tests unchanged.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **NET9-2. [low] [security] `LocalTxMonitor.decodeRest` ignores nested CBOR tuple arities in `ReplyGetSizes` and `ReplyGetMeasures` and does not bound `Word32` size/count fields**
  - Status: Open — Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitor.java:190-211`
  - Symbol: `LocalTxMonitor.decodeRest`
  - Confirming reads: 2
  - Failure: Upstream `ouroboros-network-96ee6e0e` (`cardano-diffusion/protocols/cddl/specs/local-tx-monitor.cddl:33,35` and `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalTxMonitor/Codec.hs:99-106,158-166`) defines `msgReplyGetSizes = [10, [word32, word32, word32]]` (3-element tuple of `Word32` values) and `msgReplyGetMeasures = [12, word32, { * text => [integer, integer] }]` (`Word32` `txCount` and 2-element `[size, capacity]` tuples). In `LocalTxMonitor.decodeRest` (`LocalTxMonitor.java:190-211`), `case 10` calls `r.readArrayHeader()` without checking that the inner tuple length is `3` and reads `capacity`, `size`, and `numberOfTxs` via unchecked 64-bit `r.readUInt()`, and `case 12` reads `txCount` via unchecked 64-bit `r.readUInt()` and calls `r.readArrayHeader()` on each measure entry without checking that the inner pair length is `2`.
  - Impact: `LocalTxMonitor.decode` accepts malformed nested tuple arities (`!= 3` in `ReplyGetSizes`, `!= 2` in `ReplyGetMeasures`) and out-of-range `Word32` size/count values (`< 0 || > 0xFFFF_FFFFL`) that violate `local-tx-monitor.cddl:33,35` and `LocalTxMonitor/Codec.hs:159-166`.
  - Hunter evidence: Source differential against `local-tx-monitor.cddl:33,35` and `LocalTxMonitor/Codec.hs:99-106,158-166,204-215` (`codex-round9-astra-conformance.md` `R9-NET-3` and `R9-UP-NET-1`).
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localtxmonitor/LocalTxMonitor.java:190-211`: Confirmed lines 192 and 207 discard the return value of `r.readArrayHeader()`, and lines 193 and 201 read `Word32` fields via `r.readUInt()` without a `0..0xFFFF_FFFFL` check.
  - Reason: Checking `tupleLen == 3` in `case 10`, `pairLen == 2` in `case 12`, and enforcing `0 <= v && v <= 0xFFFF_FFFFL` (throwing `ProtocolException`) on the four `Word32` fields (`capacity`, `size`, `numberOfTxs` in `case 10` and `txCount` in `case 12`) enforces the `LocalTxMonitor` CDDL and `Word32` bounds.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



---

## Round 10 Audit Findings (Codex GPT-6-Astra Conformance & Security Pass — 2026-10-23)

### Plutus, Phase-2 & Ledger Queries (`PLT10-1`, `PLT10-2`, `NET10-1`, `LED10-1`)

- [x] **PLT10-1. [medium] [security] `UplcFlatDecoder.FlatReader.readNaturalWord64` checks only `n.bitLength() > 64` after an unbounded `readNatural()`, accepting >10-chunk overlong `Word64` constructor tags that `PlutusCore.Flat` `dWord64` rejects**
  - Status: Open — Confirmed
  - Shard: `plutus-uplc`
  - Location: `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java:334-340,459-471`
  - Symbol: `UplcFlatDecoder.FlatReader.readNaturalWord64`
  - Confirming reads: 2
  - Failure: Upstream `plutus 1.71.0.0` (`plutus-core/untyped-plutus-core/src/UntypedPlutusCore/Core/Type.hs:100-101`, `UntypedPlutusCore/Core/Instance/Flat.hs:167-180`, `plutus-core/flat/src/PlutusCore/Flat/Instances/Base.hs:399-402`, `PlutusCore/Flat/Decoder/Strict.hs:165-184,227-239`) decodes the UPLC `Constr` tag (`Word64`) with fixed-width `dWord64`, which executes at most 9 `wordStep`s (`shl = 0, 7, ..., 56`) followed by a terminal `lastStep 63` that rejects any continuation bit (`tw /= w`) or payload `> 1` (`countLeadingZeros w < 63`) on the 10th 8-bit group. In `UplcFlatDecoder.java:334-340`, `readNaturalWord64()` delegates to the unbounded `readNatural()` (`:295-325`) and checks only `n.bitLength() > 64`, accepting constructor tags encoded with 11 or more 8-bit continuation groups (e.g. trailing zero chunks) whose numeric value still fits in 64 bits.
  - Impact: `UplcFlatDecoder` accepts non-conformant Flat-encoded PlutusV3/V4 scripts with >10-group `Constr` tags that upstream `PlutusCore.Flat` `dWord64` rejects during script deserialization.
  - Hunter evidence: Source differential against `PlutusCore/Flat/Decoder/Strict.hs:165-184,227-239` (`codex-round10-astra-conformance.md` `R10-PLT-1`).
  - Verifier `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/UplcFlatDecoder.java:295-340,459-471`: Confirmed `readNaturalWord64()` calls `readNatural()` and checks only `n.bitLength() > 64`, discarding the chunk count `n`.
  - Reason: Implementing `readNaturalWord64()` with a bounded 10-step loop matching `dWord64` (up to 9 `wordStep`s at shifts `0..56`, plus a 10th terminal step at shift `63` that throws `IllegalArgumentException("flat: natural too large for an unsigned 64-bit field")` if `more` is set or the 7-bit payload exceeds `1`) enforces the exact `dWord64` wire-width and magnitude constraints while preserving non-minimal ≤10-group encodings accepted upstream.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **PLT10-2. [low] [security] `DijkstraPhase2.collectLevel` continues evaluating `hasCostModel` and `context.arguments` for subsequent same-level scripts after a collection error has already occurred**
  - Status: Open — Confirmed
  - Shard: `ledger-dijkstra`
  - Location: `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraPhase2.java:483-544`
  - Symbol: `DijkstraPhase2.collectLevel`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:165-166,213-217`, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:139-182`) collects each level's scripts via `merge apply (map getScriptWithRedeemer (ltiScriptsUsed lti)) (Right [])`. Once the accumulator `zs` is `Left cs` (any `NoRedeemer`, `NoCostModel`, or `BadTranslation` has occurred in that level), `gg (Right _) (Left cs) = Left cs` (`Evaluate.hs:180`) skips `apply` (cost-model lookup and `mkPlutusWithContext` translation) for all subsequent scripts in that level that have redeemers, while `gg (Left a) (Left cs) = Left $ NonEmpty.cons a cs` (`:181`) still records subsequent `NoRedeemer` failures. In `DijkstraPhase2.collectLevel` (`DijkstraPhase2.java:483-544`), the loop continues running `hasCostModel` and `context.arguments(script, redeemer)` for every subsequent script in the level, which can append extra `NO_COST_MODEL` or `BAD_TRANSLATION` errors and cause `DijkstraTxAdmission.structuredCollectError` (`DijkstraTxAdmission.java:500-514`) to report a later `BadTranslation` after an earlier `NoRedeemer` or `NoCostModel` in the same level.
  - Impact: When a level's earlier script fails with `NO_REDEEMER` or `NO_COST_MODEL` and a later script in the same level has a context-translation error, `DijkstraPhase2` and `DijkstraTxAdmission` compute and surface a `BadTranslation` diagnostic that upstream `cardano-ledger` never evaluates.
  - Hunter evidence: Source differential against `Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:139-182` (`codex-round10-astra-conformance.md` `R10-PLT-2`).
  - Verifier `ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraPhase2.java:483-544`: Confirmed `collectLevel` runs `hasCostModel` and `context.arguments` for every script with a redeemer even when `errors` is already non-empty for that level.
  - Reason: Tracking `boolean levelFailed = false` inside `DijkstraPhase2.collectLevel` (set to `true` whenever `errors.add(...)` is called in that level) and skipping `hasCostModel` and `context.arguments` once `levelFailed` is `true` (while still recording `NO_REDEEMER` when `redeemer == null`) matches `Evaluate.hs:175-182`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **NET10-1. [medium] [security] `LocalStateQuery` omits `MsgAcquireImmutableTip` (`[10]`) and `MsgReAcquireImmutableTip` (`[11]`) required by Node-to-Client versions 16–23**
  - Status: Open — Confirmed
  - Shard: `network-protocols`
  - Location: `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localstatequery/LocalStateQuery.java:29-126`, `LocalStateQueryMessage.java:41-77`, `LocalStateQueryHandler.java:58-68`, `LocalStateQueryServer.java:86-99,128-129`, `node-app/src/main/java/com/zw3rk/bean/node/localclient/LocalStateQueryDispatcher.java:1031-1058`
  - Symbol: `LocalStateQuery.decode`, `LocalStateQueryMessage.Acquire`, `LocalStateQueryMessage.ReAcquire`, `LocalStateQueryHandler.acquireImmutableTip`, `LocalStateQueryDispatcher.acquireImmutableTip`
  - Confirming reads: 2
  - Failure: Upstream `ouroboros-network-96ee6e0e` (`ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalStateQuery/Codec.hs:61,89-96,130-137,159-160,187-188`, `cardano-diffusion/protocols/cddl/specs/local-state-query.cddl:24-34`) defines `msgAcquire = [0, point] / [8] / [10]` (`[10]` = `MsgAcquire ImmutableTip`) and `msgReAcquire = [6, point] / [9] / [11]` (`[11]` = `MsgReAcquire ImmutableTip`) for all N2C versions `>= 16` (`LocalStateQuery_V2`). `NodeToClientHandshake.java:54-59` advertises N2C versions `16..23`, but `LocalStateQuery.decode` (`LocalStateQuery.java:80-125`) handles only tags `0, 8` and `6, 9`, throwing `ProtocolException("unknown LocalStateQuery message tag 10")` (or `11`) and tearing down the N2C connection whenever a client sends `MsgAcquire ImmutableTip` or `MsgReAcquire ImmutableTip`.
  - Impact: Any N2C v16+ client that sends `[10]` (`Acquire ImmutableTip`) or `[11]` (`ReAcquire ImmutableTip`) suffers an immediate fatal protocol exception and connection disconnect instead of receiving a valid `MsgAcquired` / `MsgFailure` response.
  - Hunter evidence: Source differential against `Ouroboros/Network/Protocol/LocalStateQuery/Codec.hs:61,89-96,130-137,159-160,187-188` and `local-state-query.cddl:24-34` (`codex-round10-astra-conformance.md` `R10-QN-1`).
  - Verifier `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/localstatequery/LocalStateQuery.java:29-126` and `LocalStateQueryDispatcher.java:1031-1058`: Confirmed tags `10` and `11` are missing from `LocalStateQuery`, `LocalStateQueryMessage`, `LocalStateQueryHandler`, `LocalStateQueryServer`, and `LocalStateQueryDispatcher`.
  - Reason: Adding `acquireImmutableTip()` (`[10]`) and `reAcquireImmutableTip()` (`[11]`) to `LocalStateQuery`, `boolean immutableTip` (with `Acquire.immutableTip()` / `ReAcquire.immutableTip()` and backward-compatible 1-arg constructors) to `LocalStateQueryMessage`, `default AcquireOutcome acquireImmutableTip()` to `LocalStateQueryHandler`, routing `immutableTip` in `LocalStateQueryServer`, and implementing `LocalStateQueryDispatcher.acquireImmutableTip()` (returning `ACQUIRED` when `state.tip().isEmpty()` at origin where immutable tip == volatile tip, and `POINT_TOO_OLD` when the chain has advanced past origin since the dispatcher retains only the volatile tip's state) brings `LocalStateQuery` into full N2C v16+ conformance.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **LED10-1. [medium] [security] `SnapshotNodeQueryState.stakeSnapshots` ignores protocol version (`pvMajor < 11` vs `pvMajor >= 11`) when filtering zero-stake and explicitly requested absent pools**
  - Status: Open — Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java:534-590`
  - Symbol: `SnapshotNodeQueryState.stakeSnapshots`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query.hs:724-766`) defines `queryStakeSnapshots` with protocol-version-dependent pool membership: (a) for `version < 11`, when an explicit filter `Just ids` is supplied, the output domain is `ids` (including requested pools absent from `mark`/`set`/`go` with `[0, 0, 0]` stake), and when `Nothing` is supplied, the domain is pools with `spssNumDelegators > 0` across `mark`/`set`/`go`; (b) for `version >= 11`, `mkStakeSnapshotMaybe` retains only pools with positive stake in at least one of the three snapshots (`fold [markPoolStake, setPoolStake, goPoolStake] > Just mempty`). `SnapshotNodeQueryState.stakeSnapshots` (`SnapshotNodeQueryState.java:557-590`) always takes `union(mark.keySet(), set.keySet(), go.keySet())` intersected with `filter`, omitting explicitly requested absent pools when `protocolMajor < 11` and retaining zero-stake `(0, 0, 0)` delegated pools when `protocolMajor >= 11`.
  - Impact: `GetStakeSnapshots` (query tag 20) omits requested zero-stake/absent pools prior to protocol version 11 and includes zero-stake `(0, 0, 0)` pools at protocol version 11+.
  - Hunter evidence: Source differential against `Cardano/Ledger/Api/State/Query.hs:724-766` and probe `Round10QueryProbe.java` (`codex-round10-astra-conformance.md` `R10-QN-3`).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/localclient/SnapshotNodeQueryState.java:534-590`: Confirmed `stakeSnapshots` ignores `protocolMajor` (available from `rawPParams` via `SnapshotLoader.protocolParamsFromArray(rawPParams).protocolMajor()`), drops `filter` entries absent from `mark`/`set`/`go` before PV 11, and keeps `(0, 0, 0)` entries at PV >= 11.
  - Reason: Resolving `int protocolMajor` from `rawPParams` (defaulting to `10` when `rawPParams == null` or `protocolMajor() <= 0`) and in `stakeSnapshots`: when `protocolMajor < 11`, using `filter` directly as the pool set when `filter != null` (else `mark ∪ set ∪ go`); when `protocolMajor >= 11`, filtering out rows where `markStake == 0 && setStake == 0 && goStake == 0` while keeping `markTotal`, `setTotal`, and `goTotal` over the full snapshots matches `Query.hs:724-766` (and preserves the 2-arg `stakeSnapshots(LedgerState, Set<String>)` helper for existing reflective callers).
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



### From-Genesis Replay Conformance (`CON10-1`–`CON10-4`)

- [x] **CON10-1. [low] [security] `GenesisStakingReplay.foldPreConwayUpdates` folds `update` proposals from phase-2-invalid (`is_valid = false`) Alonzo/Babbage transactions**
  - Status: Open — Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisStakingReplay.java:392-408`
  - Symbol: `GenesisStakingReplay.foldPreConwayUpdates`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:159,220,229-245`) runs `PPUP` only on the `isValid == True` branch and leaves `pup` unchanged when a transaction is phase-2-invalid (`isValid == False`). In `GenesisStakingReplay.foldPreConwayUpdates` (`GenesisStakingReplay.java:392-408`), every transaction body in `block.transactionBodies()` (segment 0) is decoded for key 6 (`update`) without skipping the block's invalid transaction indices in segment 3 (`ConwayTx.decodeInvalidTransactions(segments.get(3))`, which `MultiEraStakingReplay.java:258-260` already uses).
  - Impact: During from-genesis replay of Alonzo/Babbage blocks, a phase-2-invalid transaction carrying a protocol-parameter update proposal is erroneously counted toward the genesis quorum (or overwrites a valid proposal from the same genesis key).
  - Hunter evidence: Source differential against `Cardano/Ledger/Alonzo/Rules/Utxos.hs:159,220,229-245` (`codex-round10-astra-conformance.md` `R10-CON-1`).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisStakingReplay.java:392-408`: Confirmed `foldPreConwayUpdates` iterates `block.transactionBodies()` without checking `block.segments().get(3)`.
  - Reason: Decoding `Set<Integer> invalid = segments.size() > 3 ? ConwayTx.decodeInvalidTransactions(segments.get(3)) : Set.of();` in `foldPreConwayUpdates` and skipping `if (invalid.contains(i)) continue;` matches `MultiEraStakingReplay.java:258-268` and `Alonzo/Rules/Utxos.hs:229-245`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **CON10-2. [low] [security] `PreConwayPParamUpdate.quorumWinner` groups genesis parameter-update votes by raw CBOR wire bytes instead of canonical semantic parameter-map values**
  - Status: Open — Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/replay/PreConwayPParamUpdate.java:151-163`
  - Symbol: `PreConwayPParamUpdate.quorumWinner`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-227`, `libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:230-239,264-299`) decodes each genesis key's proposal into a typed `PParamsUpdate era` value and groups votes by value equality (`Map.elems pup`), which is independent of CBOR map-key order or non-canonical integer widths. `PreConwayPParamUpdate.quorumWinner` (`PreConwayPParamUpdate.java:151-163`) groups proposals by `HEX.formatHex(ppupdate)` (the raw CBOR bytes), splitting a valid quorum whenever two genesis keys propose the same parameter map with different CBOR key orderings (e.g. `{0: 1, 1: 2}` vs `{1: 2, 0: 1}`).
  - Impact: Equivalent pre-Conway parameter-update proposals with different CBOR map key orders or integer encodings fail to reach quorum in `PreConwayPParamUpdate.quorumWinner`.
  - Hunter evidence: Source differential against `Shelley/Rules/Ppup.hs:214-227` and probe `EquivalentPpupProbe.java` (`codex-round10-astra-conformance.md` `R10-CON-2`).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/replay/PreConwayPParamUpdate.java:151-163`: Confirmed `quorumWinner` keys `votes` and `byHex` on `HEX.formatHex(ppupdate)` without canonicalizing CBOR maps or values.
  - Reason: Canonicalizing each `ppupdate` CBOR value recursively (sorting map entries by canonicalized key bytes and re-encoding integers, tags, arrays, and maps in canonical deterministic CBOR) to form the grouping key in `PreConwayPParamUpdate.quorumWinner` (while returning the first-seen representative `byte[] ppupdate`) ensures semantically identical parameter updates count toward the same quorum.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **CON10-3. [low] [security] `GenesisStakingReplay.runEnactment` does not prune enacted/expired proposals from `governance` or return deposits for expired/sibling-removed proposals**
  - Status: Open — Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisStakingReplay.java:1106-1155`
  - Symbol: `GenesisStakingReplay.runEnactment`, `GenesisStakingReplay.settleEnacted`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:318-333`) calls `proposalsApplyEnactment` at each epoch boundary to remove enacted proposals, expired proposals, and competing sibling subtrees from `Proposals`, and returns deposits for the entire removed set (`enacted ∪ expired ∪ removedDueToEnactment`). In `GenesisStakingReplay.runEnactment` (`GenesisStakingReplay.java:1106-1125`), `outcome = GovernanceEnactment.enactForEpoch(...)` is computed, but `governance` is never pruned via `governance.pruneRatified(...)` and `settleEnacted` (`:1143-1145`) returns deposits only for `outcome.enactedIds()`, leaving enacted `TreasuryWithdrawals` (which have no `GovRelation` prev-action pointer) and sibling-removed proposals tabled in `governance.govState()` across subsequent boundaries.
  - Impact: In from-genesis replay, enacted `TreasuryWithdrawals` remain tabled in `governance.govState()` and can be re-enacted at subsequent epoch boundaries, and sibling proposals removed due to enactment do not have their deposits settled immediately.
  - Hunter evidence: Source differential against `Cardano/Ledger/Conway/Rules/Epoch.hs:318-333` (`codex-round10-astra-conformance.md` `R10-CON-3`).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisStakingReplay.java:1106-1155`: Confirmed `runEnactment` never calls `governance.pruneRatified` or removes `idsRemovedByEnactment` from `governance`, and `settleEnacted` passes only `enactedIds` to `ledgerState.returnEnactedProposalDeposits`.
  - Reason: Computing `Set<GovActionId> removed = governance.govState().idsRemovedByEnactment(outcome.enactedIds(), outcome.expiredIds())` in `runEnactment` after reading `enacted` actions, pruning `governance` (and `tablingEpoch` / `proposalExpiresAfter`) for `removed`, and settling proposal deposits in `ledgerState.returnEnactedProposalDeposits` for all `removed` IDs (`removed.isEmpty() ? outcome.enactedIds() : new ArrayList<>(removed)`) aligns replay boundary enactment with `Conway/Rules/Epoch.hs:318-333`.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test



- [x] **CON10-4. [low] [security] `GenesisStakingReplay.expiresAfter` recomputes existing proposals' expiry using the current `govActionLifetime` instead of the lifetime in force at admission**
  - Status: Open — Confirmed
  - Shard: `node-app`
  - Location: `node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisStakingReplay.java:479-498,1037-1040,1058`
  - Symbol: `GenesisStakingReplay.recordProposalTabling`, `GenesisStakingReplay.expiresAfter`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:409-417,562`) computes `gasExpiresAfter = currentEpoch + (pp ^. ppGovActionLifetimeL)` once when a proposal is admitted (`govAddProposal`) and stores that fixed expiry epoch in `GovActionState`. In `GenesisStakingReplay.java`, `recordProposalTabling` (`:479-489`) stores only `tablingEpoch`, and `runEnactment` (`:1058`) calls `bestEffortInputs(ratifyExpiryLifetime(), ...)` which evaluates `expiresAfter(id, govActionLifetime)` (`:495-498`) as `tabledAt + govActionLifetime` using the *current* enacted `ratifyExpiryLifetime()`, retroactively lengthening or shortening the expiry of proposals tabled before a `govActionLifetime` parameter change.
  - Impact: Enacting a `ParameterChange` that modifies `govActionLifetime` (key 29) retroactively alters the expiry epoch of already-tabled governance proposals in `GenesisStakingReplay`.
  - Hunter evidence: Source differential against `Cardano/Ledger/Conway/Rules/Gov.hs:409-417,562` (`codex-round10-astra-conformance.md` `R10-CON-4`).
  - Verifier `node-app/src/main/java/com/zw3rk/bean/node/replay/GenesisStakingReplay.java:479-498,1037-1058`: Confirmed `recordProposalTabling` records only `tablingEpoch` and `expiresAfter` adds the caller-supplied `govActionLifetime` on every query.
  - Reason: Recording each proposal's admission-time expiry in `proposalExpiresAfter.putIfAbsent(id, epoch + lifetimeAtTabling)` inside `recordProposalTabling` whenever `long lifetimeAtTabling = ratifyExpiryLifetime(); lifetimeAtTabling > 0` (and consulting `ledgerState.proposalDeposits().get(id)` / `proposalExpiresAfter.get(id)` in `expiresAfter(id, govActionLifetime)` before falling back to `tabledAt + govActionLifetime` when unseeded) freezes existing proposals' expiry at admission while applying enacted `govActionLifetime` changes to newly tabled proposals.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

---

## Round 11 Audit Findings (Codex GPT-6-Astra Conformance & Security Pass — 2026-10-23)

### Byron Bootstrap Address Decoding & Governance Tracker Boundary Handling (`LED11-1`, `CON11-1`)

- [x] **LED11-1. [medium] [security] `Addresses.bootstrapNetworkId` and `bootstrapAttributesSize` accept Byron bootstrap addresses whose key-1 `HDAddressPayload` attribute is not a canonical single byte string**
  - Status: Open — Confirmed
  - Shard: `ledger-conway`
  - Location: `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Addresses.java:278,295-314,365-390`
  - Symbol: `Addresses.bootstrapNetworkId`, `Addresses.derivationPathPayloadLength`
  - Confirming reads: 2
  - Failure: Upstream `cardano-ledger-505fa722` (`libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:655-660,695-703`, `eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:172-179`, `eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrAttributes.hs:121-138,178-179`) decodes every Byron bootstrap address with `decodeFull' byronProtVer`, which requires attribute key `1` (`aaVKDerivationPath`) to decode via `fromCBOR :: Decoder s HDAddressPayload` = `HDAddressPayload <$> decodeBytesCanonical` consuming the entire attribute value. In `Addresses.java`, `bootstrapNetworkId` (`:295-314`) validates the inner CBOR of attribute key `2` (`NetworkMagic`) but performs no inner validation of attribute key `1`, and `derivationPathPayloadLength` (`:378-390`) falls back to `return value.length;` when key `1` is not a single byte string, allowing a Byron output address with a non-bytestring or non-canonical key-1 payload (`<= 64` bytes) to pass both `outputAddressViolation` and `bootstrapAttributesSize`.
  - Impact: `LedgerValidator.requireOutputAddresses` accepts transaction outputs and collateral returns paying to Byron addresses with malformed or non-canonical key-1 derivation-path attributes that upstream `cardano-ledger` rejects during address deserialization.
  - Hunter evidence: Source differential against `Cardano/Chain/Common/AddrAttributes.hs:121-138,178-179` (`codex-round11-astra-conformance.md` `R11-LED-1`).
  - Verifier `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Addresses.java:278,295-314,365-390`: Confirmed `bootstrapNetworkId` validates only `key == 2` and ignores `key == 1`, while `derivationPathPayloadLength` catches `RuntimeException` and falls back to `value.length`.
  - Reason: Validating `key == 1` inside `Addresses.bootstrapNetworkId` as a single canonical definite-length CBOR byte string (`decodeBytesCanonical` with no trailing bytes, throwing `IllegalStateException("invalid bootstrap derivation-path attribute")` otherwise) ensures `decodeBootstrapAddress` returns `PaymentAddress.Malformed` and `outputAddressViolation` rejects any Byron output address with a malformed or non-canonical key-1 attribute.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test

- [x] **CON11-1. [low] [security] `GovernanceTracker` exempts pre-tick EB closure committee authorizations from epoch-boundary pruning and lacks the seeded parent epoch for the first post-seed EB closure**
  - Status: Open — Confirmed
  - Shard: `consensus`
  - Location: `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:489-503,704-730,1240-1267,1344-1347,1485-1505`, `node-app/src/main/java/com/zw3rk/bean/node/GovernanceBoot.java:802-815`, `node-app/src/main/java/com/zw3rk/bean/node/LedgerStage.java:172-180`
  - Symbol: `GovernanceTracker.foldChecked`, `GovernanceTracker.pruneCommitteeHotKeys`, `GovernanceTracker.seedPoint`
  - Confirming reads: 2
  - Failure: Upstream `ouroboros-consensus-5cc95f4c` (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Leios.hs:178-205`) and `cardano-ledger-505fa722` (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs:203-207`, `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:423-427`) apply a ranking block's certified EB closure to the parent's unticked state (at the parent's tip slot/epoch) *before* running the `EPOCH` transition (`updateCommitteeState = Map.intersection creds members`), and then apply the ranking block's own transactions after `EPOCH`. In `GovernanceTracker.java`: (1) `foldChecked` (`:715-730`) records pre-tick EB closure committee touches into the same `pendingCommitteeHot` undo map as post-tick ranking-block touches, so `pruneCommitteeHotKeys` (`:1485-1496`) treats `newest.priorCommitteeHot().keySet()` as post-tick touches and exempts pre-tick EB closure authorizations for non-members from epoch-boundary pruning; and (2) right after seeding (`currentPoint == null`), `foldChecked` (`:707`) substitutes the incoming block's `point.slot()` for `parentSlot` instead of using the seeded parent checkpoint/snapshot epoch when folding a boundary-crossing first EB closure.
  - Impact: On a boundary-crossing ranking block with an EB closure (historical W36 mode), pre-tick EB committee authorizations for non-members survive the epoch-boundary committee prune, and on the first block after a seed, the closure's `gasProposedIn`/`gasExpiresAfter` metadata and DRep activity epoch use the child block's epoch instead of the seeded parent epoch.
  - Hunter evidence: Source differential against `Ouroboros/Consensus/Shelley/Ledger/Leios.hs:178-205` and `Conway/Rules/Epoch.hs:423-427` (`codex-round11-astra-conformance.md` `R11-CS-1`, `R11-CS-2`).
  - Verifier `consensus/src/main/java/com/zw3rk/bean/consensus/runtime/GovernanceTracker.java:704-730,1240-1267,1344-1347,1485-1505`: Confirmed `pendingCommitteeHot` does not separate pre-tick closure touches from post-tick ranking-block touches, and `foldChecked` uses `point.slot()` when `currentPoint == null`.
  - Reason: Recording post-tick ranking-block committee touches in a separate `postTickCommitteeHot` set on `Checkpoint` (used as `crossingBlock` in `pruneCommitteeHotKeys` while keeping the full `priorCommitteeHot` map for rollback) and resolving the pre-tick closure's parent epoch from `currentPoint`, `seedPoint` (wired from `ledgerResume.get().settledPoint()` in `GovernanceBoot` and `LedgerStage`), or `snapshotPulserEpoch` before falling back to `point.slot()` fixes both boundary-closure discrepancies.
  - Work:
    - [x] Confirm the cited lines still match the current source
    - [x] Fix the defect
    - [x] Add a failing test and a passing test


---

## 10. Round 12 Findings (`codex` GPT-6-Astra Conformance & Defensive Security Pass — 2026-10-23)

- [x] `LED12-1` (**MEDIUM** / `ledger-conway`): `LedgerAccountingSnapshotSeed.fromSnapshot` (`LedgerAccountingSnapshotSeed.java:149-160`) and `LedgerAccountingGovernanceState` (`LedgerAccountingGovernanceState.java:364-420,686-695`) recompute `GovernanceEnactment.enactForEpoch` at the first post-snapshot epoch boundary using the snapshot point's live `VState` committee authorizations and `PState` pool reward accounts instead of adopting the completed `DRComplete` `RatifyState` (`SnapshotGovStateLoader.decodeRatifyState`) serialized in `ConwayGovState[6]` (`DRepPulser.hs:468-516`, `Epoch.hs:300-319`).
  - **Impact**: If a committee hot-key authorization/resignation or pool reward-account vote delegation changed during the snapshot's epoch after the pulser was created, the public accounting provider (`LedgerAccountingProvider.fromSnapshotState`) can compute a different first post-snapshot ratification verdict than `GovernanceBoot` (`GovernanceBoot.java:952-955`) and upstream `cardano-ledger`.
  - **Remediation**: In `LedgerAccountingSnapshotSeed.fromSnapshot`, attempt `SnapshotGovStateLoader.decodeRatifyState(rawConwayGovState)` (falling back to the existing `Pulser` tallying when `RatifyState` is `null`/unreadable in synthetic test fixtures), pass the optional `DecodedRatifyState` into `LedgerAccountingGovernanceState.fromSnapshot`, consume it once at the first `enact(...)` boundary (clearing it on the resulting post-boundary state), and persist/restore any pending `DecodedRatifyState` in `LedgerAccountingGovernanceState.encode()`/`decode()`.
- [x] `LED12-2` (**HIGH** / `ledger-conway` & `node-diagnostics`): `SnapshotLoader.loadRewardParams` (`SnapshotLoader.java:353-363`) reads only `ConwayGovState` field 3 (`cgsCurPParams`, current epoch `E`) and both `SnapshotLedgerStateFactory.fromSnapshotState` (`SnapshotLedgerStateFactory.java:236-240`) and `LedgerAccountingSnapshotSeed.fromSnapshot` (`LedgerAccountingSnapshotSeed.java:80`) seed it directly via `ledger.seedRewardParams(...)` without loading field 4 (`cgsPrevPParams`, previous epoch `E-1`) or staging field 3 at `epoch` (`E`), violating `Cardano.Ledger.Shelley.LedgerState.PulsingReward` (`PulsingReward.hs:120`, `prevPParamsEpochStateL`).
  - **Impact**: When a reward-relevant protocol parameter (`rho`, `tau`, `a0`, `nOpt`) changed at the boundary into the snapshot's epoch `E`, the first reward calculation at `E -> E+1` (which queries `rewardParamsInForce(E - 1)` at `LedgerState.java:3414`) uses `cgsCurPParams` one epoch early instead of `cgsPrevPParams`, diverging on treasury/reserves and stake-pool rewards.
  - **Remediation**: Add `SnapshotLoader.loadPreviousRewardParams(byte[] stateBytes, LedgerState.RewardParams fallback)` reading `ConwayGovState` field 4 (`cgsPrevPParams`), and in both `SnapshotLedgerStateFactory.fromSnapshotState` and `LedgerAccountingSnapshotSeed.fromSnapshot` seed `prevRewardParams` into `ledger.seedRewardParams(prevRewardParams)` and call `ledger.stageRewardParams(epoch, curRewardParams)`.
- [x] `CON12-1` (**HIGH** / `node-app`): `RatifyMonitor.postEnact` (`RatifyMonitor.java:1523-1529`) and `RatifyMonitor.assemble` (`RatifyMonitor.java:1587-1630`) compute `CommitteeState.healthy()` against the immutable boot-time `this.committeeMinSize` scalar (`RatifyMonitor.java:599`) instead of reading `committeeMinSize` (Conway `PParams` index 24, unsigned `Word64`) from the active protocol parameters `pp` (`Cardano.Ledger.Conway.Governance.Internal.hs:439,467`).
  - **Impact**: After an enacted `ParameterChange` modifies `committeeMinSize`, subsequent epoch boundaries in `RatifyMonitor` continue evaluating constitutional committee health against the stale boot-time `committeeMinSize`, over-ratifying or under-ratifying governance actions in later epochs.
  - **Remediation**: Add a helper `committeeMinSizeOf(byte[] pp, long fallback)` in `RatifyMonitor` that reads index 24 of the Conway `PParams` CBOR array (falling back to `this.committeeMinSize` when `pp` is null, short, or unreadable) and use `Long.compareUnsigned(active, effectiveMinSize) >= 0` in both `RatifyMonitor.postEnact` and `RatifyMonitor.assemble`.
- [x] `CON12-2` (**HIGH** / `node-app`): `MultiPeerFollowBoot` (`MultiPeerFollowBoot.java:80-104,993`) wires a slot-unaware `LongSupplier maxBlockBodySize` (reading the currently served tip `protocolParametersCbor`) into `MultiPeerFollower` (`MultiPeerFollower.java:5776-5782`), which passes `maxBlockBodySize.getAsLong()` to `FetchedBlockVerifier.verify`, whereas single-peer `NodeFollower` (`NodeFollower.java:1839`) resolves the slot-specific limit via `BlockValidator.maxBlockBodySizeAt(slot)`.
  - **Impact**: When `maxBlockBodySize` increases at an epoch boundary, `MultiPeerFollower` rejects valid first-epoch or prefetched blocks whose body size exceeds the prior epoch's `maxBlockBodySize` before the block can be applied to advance the tip, disconnecting the peer and stalling multi-peer synchronization.
  - **Remediation**: Add a slot-aware `LongUnaryOperator maxBlockBodySizeForSlot` to `MultiPeerFollower` (defaulting to `slot -> maxBlockBodySize.getAsLong()`), wire `BlockValidator::maxBlockBodySizeAt` (falling back to the served pparams supplier) in `MultiPeerFollowBoot`, and evaluate `maxBlockBodySizeForSlot.applyAsLong(h.slot())` in `MultiPeerFollower` before calling `FetchedBlockVerifier.verify`.
- [x] `NET12-1` (**HIGH** / `network-protocols`): `LeiosEbFollower.followIntoImpl` (`LeiosEbFollower.java:1939,2102`) records a received `DemoLeiosNotify.BlockAnnouncement` in the per-peer `LeiosOfferDiscipline.OfferReceiver` (`offerReceiver.onAnnouncement(a)`) without validating announcement eligibility or publishing the announcement to `LeiosRelayStore.putAnnouncement(a)` (`LeiosRelayStore.java:1274,1299`).
  - **Impact**: Remotely acquired W41/W42 EndorseBlocks are never re-offered to downstream W41/W42 subscribers because `LeiosRelayStore` suppresses EB offers until the corresponding `BlockAnnouncement` has been published (`announcedToPeer`), and unvalidated announcements open peer EB acquisition without a pluggable announcement admission gate.
  - **Remediation**: Add a configurable `Predicate<DemoLeiosNotify.BlockAnnouncement> announcementValidator` to `LeiosEbFollower` (defaulting to `a -> LeiosOfferDiscipline.announcedPoint(a).isPresent()`), reject announcements failing the predicate with `OfferProtocolViolation` before `offerReceiver.onAnnouncement(a)`, and publish accepted W41+ announcements via `store.putAnnouncement(a)` before returning from the `BlockAnnouncement` branch in `followIntoImpl`. Also update `MuxConnectionManager.connect` (`MuxConnectionManager.java:61`) to call `HandshakeClient.negotiateWithPeerSharing` so outbound connections negotiate `peerSharing` capability cleanly with `NET8-1`.
- [x] `NET12-2` (**MEDIUM** / `network-protocols`): `LeiosEbFollower.checkW41Body` (`LeiosEbFollower.java:1451-1482`) and `LeiosRelayStore.putEb` (`LeiosRelayStore.java:448`) do not reject an EndorseBlock body whose `eb.references()` list contains duplicate transaction hashes, violating `LeiosDemoLogic.hs:946-960` (`Set.size txIds /= length txs`).
  - **Impact**: A peer can serve an invalid W41/W42 EB body with duplicate transaction references that Bean caches in `LeiosRelayStore`, pulls closures for, and serves on direct fetch requests.
  - **Remediation**: In `LeiosEbFollower.checkW41Body`, verify that all `EndorseBlock.TxReference.txHash()` entries in `eb.references()` are distinct (using a `HashSet<ByteBuffer>` over the 32-byte hashes) and throw `w41BodyRejected(peer, ebPoint, "EB references duplicate transaction hash ...")` before storing the EB body or pulling its closure.
- [x] `NET12-3` (**MEDIUM** / `network-protocols`): `LeiosEbFollower` closure acquisition (`acceptW41Closure`, `acceptW42Closure`, `acceptPublishedClosure` at `LeiosEbFollower.java:2309-2395`) verifies transaction hashes against `eb.references()` but does not verify that each fetched batch's actual serialized byte sum matches the committed sum of `eb.references().get(idx).txSize()` for the batch (`LeiosDemoLogic.hs:1357-1367,1452-1464`, `checkJobSize`), nor that the completed closure's actual byte total stays within `maxClosureBytes`.
  - **Impact**: A peer can misdeclare `txSize()` in `eb.references()` to bypass the pre-pull `checkW41Body` `maxClosureBytes` check while serving closure transactions whose actual serialized sizes differ from the EB's committed `txSize` declarations.
  - **Remediation**: In `LeiosEbFollower`'s closure batch acceptance (`acceptW41Closure`, `acceptW42Closure`, `acceptPublishedClosure`), compare the sum of `txBytes.length` across each batch against the sum of `Byte.toUnsignedLong` / `Integer.toUnsignedLong(eb.references().get(idx).txSize())` for those indices (and enforce `maxClosureBytes` on the completed actual byte total), throwing `w41BodyRejected` on any mismatch before storing the closure.


---

## 11. Round 13 Findings (`codex` GPT-6-Astra Conformance & Defensive Security Pass — 2026-10-23)

- [x] `LED13-1` (**MEDIUM** / `ledger-conway`): `LedgerStateEventProjection.fromBody` (`LedgerStateEventProjection.java:85,209-215`) and `LedgerGovernanceProjection.fromBody` (`LedgerGovernanceProjection.java:69,212-218`) validate input consumption via `requireSingleCborItem` (`reader.readRawItem()`), which rejects valid pre-PV12 header-first `RecD` record encodings (`80 ...`, e.g., Mary output values or unit intervals) that `LedgerTransactionProjection.fromBody` (`LedgerTransactionProjection.java:166,271-277`) accepts via `TxPartGrammar.read(reader, TxPartGrammar.Part.BODY, ConwayBlockBody.CONWAY_DECODER_VERSION)`. In addition, `LedgerStateEventProjection.fromStandalone` (`LedgerStateEventProjection.java:96-97`) calls `LedgerTransactionProjection.fromStandalone(snapshot)` (Conway decoder version 9) and then re-reads with `ConwayTx.decodeTransaction(snapshot)` (era-neutral version 12) instead of `ConwayTx.decodeConwayTransaction(snapshot)`.
  - **Impact**: Public event and governance projections reject historical or Conway transactions containing pre-PV12 `RecD` records that `LedgerTransactionProjection` and `ConwayTx` accept.
  - **Remediation**: Replace `reader.readRawItem()` in `LedgerStateEventProjection.requireSingleCborItem` and `LedgerGovernanceProjection.requireSingleCborItem` with `TxPartGrammar.read(reader, TxPartGrammar.Part.BODY, ConwayBlockBody.CONWAY_DECODER_VERSION)` and call `ConwayTx.decodeConwayTransaction(snapshot)` in `LedgerStateEventProjection.fromStandalone`.
- [x] `LED13-2` (**HIGH** / `ledger-conway`): Pre-Conway (Shelley–Babbage) historical accounting in `LedgerAccountingProvider` (`LedgerAccountingProvider.java:217,629,697,819`), `LedgerState` (`LedgerState.java:577,1642,1747,3957`), and `IncrementalStake` (`IncrementalStake.java:67`) uses Conway's pointer-free stake model (`Addresses.stakeCredentialOf` only), ignoring pointer-address (`0100`/`0101`) UTxO coin (`sisPtrStake`) and certificate registration pointers (`saPtrs`: `Ptr(slot, txIx, certIx) -> Credential`), violating `Cardano.Ledger.Shelley.State.Stake.resolveShelleyInstantStake` (`Stake.hs:134,158`) and `Cardano.Ledger.State.SnapShots` (`SnapShots.hs:649`).
  - **Impact**: Historical Shelley–Babbage stake snapshots and reward calculations in `LedgerAccountingProvider` omit lovelace held at pointer addresses whose `(slot, txIx, certIx)` resolves to a registered and delegated staking credential.
  - **Remediation**: Track pointer-address UTxO coin (`byPointer` and `pointerIndex`) in `IncrementalStake` (keeping `byCredential` and `index` strictly for inline credentials), record certificate indices in `StakeDelegationCerts.StakeRegistration`, maintain `Ptr -> Credential` mappings in `LedgerState` when `applyStakeCerts(certs, slot, txIx)` is called, resolve active pointer stake in `LedgerState.freezeLiveSnapshot()` while `pointerStakeActive` is enabled (`protocolMajor < 9`), and disable pointer stake resolution at the Conway transition boundary (`preConwayBoundary.conwayReached()`).
- [x] `STO13-1` (**HIGH** / `storage`): `CollateralFeeStore.open` (`CollateralFeeStore.java:126-137`) sets `store.complete = Files.exists(dir.resolve(COMPLETE_FILE), LinkOption.NOFOLLOW_LINKS)` even if `DATA_FILE` (`fees.log`) was missing before `openChannel` or if `scanTail()` truncated a corrupted/torn tail (`good < size`), and `CollateralFeeStore.record` (`CollateralFeeStore.java:181-185`) calls `scanTail()` instead of `scan()` when reopening after `ClosedChannelException`, leaving stale in-memory entries in `byBlock`.
  - **Impact**: A stale `complete-from-genesis` marker after data-file loss or tail truncation suppresses the startup collateral-fee backfill in `SnapshotBoot.java:532`, causing `LedgerStateTracker` to quarantine when replaying a block whose collateral fee was lost.
  - **Remediation**: In `CollateralFeeStore.open`, check whether `DATA_FILE` existed before `openChannel` and whether `scan()` truncated a torn tail; if `!dataExisted || truncatedTail`, delete any stale `COMPLETE_FILE` and set `store.complete = false`. In `CollateralFeeStore.record`, call `writeOffset = scan()` instead of `scanTail()` on `ClosedChannelException` recovery.
- [x] `CON13-1` (**MEDIUM** / `consensus`): `TPraosHeader.decode` (`TPraosHeader.java:84-135`) requires definite-length CBOR arrays (`r.readArrayHeader() == 2` and `r.readArrayHeader() == 15`), rejecting valid `decodeRecordNamed` indefinite-length outer or `header_body` encodings (`9f ... ff`) accepted by `Cardano.Protocol.TPraos.BlockHeader` (`BlockHeader.hs:197,242`, `Decoder.hs:655,690`), and does not verify `!r.hasRemaining()` after reading `kesSignature`.
  - **Impact**: Valid Shelley–Alonzo `TPraos` headers using indefinite-length CBOR record encoding are rejected by `TPraosHeader.decode`, while standalone `TPraosHeader.decode` calls accept trailing bytes after the 2-element header.
  - **Remediation**: Use `StrictCborReader.readRecordHeader(2)` / `readRecordEnd` for the outer array and `readRecordHeader(HEADER_BODY_FIELDS)` / `readRecordEnd` for the 15-field `header_body` in `TPraosHeader.decode`, and require `!r.hasRemaining()` at the end of `TPraosHeader.decode`.
- [x] `CON13-2` (**LOW** / `consensus`): `TPraosHeader.decode` (`TPraosHeader.java:110-111`) narrows `protocolMinor` via `Math.toIntExact(r.readUInt())`, and `HeaderFacts` (`HeaderFacts.java:163`) and `ConsensusHeaderProjection` (`ConsensusHeaderProjection.java:116`) reject `protocolMinor < 0`, rejecting valid `Word32` `pvMinor` values in `0x8000_0000..0xFFFF_FFFF` (`BaseTypes.hs:212,244`) that `PraosHeader` (`PraosHeader.java:77-92,145`) preserves as unsigned 32-bit `int` bit patterns.
  - **Impact**: Valid TPraos or Praos headers carrying a `Word32` `protocolMinor >= 2^31` throw `ArithmeticException` or `IllegalArgumentException` in `TPraosHeader.decode`, `HeaderFacts`, and `ConsensusHeaderProjection`.
  - **Remediation**: In `TPraosHeader.decode`, read `protocolMajor` and `protocolMinor` via `StrictCborReader.readUInt32Exact()`, store `protocolMinor` as `(int) minor` (with `protocolMinorWord32()` returning `Integer.toUnsignedLong(protocolMinor)`), and in `HeaderFacts` and `ConsensusHeaderProjection` check `protocolMajor < 0` without rejecting negative signed `int` bit patterns for `protocolMinor` (adding `protocolMinorWord32()` accessors).


---

## 12. Round 14 Findings (`codex` GPT-6-Astra & `kimi` K3-256k Conformance & Defensive Security Pass — 2026-10-24)

- [x] `STO14-1` (**MEDIUM** / `storage` & `node-app`): `ChainDbChainReader.rollbackPoint` (`ChainDbChainReader.java:213-232`) treats every absent non-origin cursor as displaced to `chainDb.immutable().tipParent()`. When a follower was at volatile block `A` at the time `ChainDb.switchToFork` / `rollbackTo` replaced `A` with branch `B` at common ancestor `I`, and branch `B` subsequently settled past `I`, `chainDb.immutable().tipParent()` points to a settled block on `B` that the follower never followed, violating `Ouroboros.Consensus.Storage.ChainDB.Impl.Follower` (`Follower.hs:116,236,540`, `RollBackTo ipoint`).
  - **Impact**: A slow ChainSync / BlockFetch follower whose volatile cursor block was evicted during a fork switch and followed by settlement on the winning fork receives `MsgRollBackward` to the new settled tip on `B` instead of the actual fork intersection `I`, silently skipping the blocks between `I` and the new settled tip.
  - **Remediation**: In `ChainDb`, maintain a bounded map (`evictedRollbackAnchors`, capped at 4,096 entries) populated under `synchronized (this)` whenever `rollbackTo` or `switchToFork` removes volatile blocks from `fragment`, mapping each evicted block hash to the rollback anchor `Parent` (`Optional.empty()` when rolled back to origin) and updating any existing entry whose recorded anchor has `blockNo > newAnchor.blockNo` when a deeper rollback occurs. Expose `Optional<Optional<Parent>> rollbackAnchorFor(byte[] evictedHash)` on `ChainDb` and consult it first in `ChainDbChainReader.rollbackPoint`, falling back to `chainDb.immutable().tipParent()` when absent (preserving `ChainDbChainReaderTest` expectations for arbitrary unknown points).
- [x] `STO14-2` (**MEDIUM** / `storage`): `ChainDb.next` (`ChainDb.java:1669-1672`) and `ChainDb.nextHeader` (`ChainDb.java:1696-1697`) resolve `afterHash` via `blockNumberOf(afterHash)` (releasing `synchronized (this)` at `ChainDb.java:1723`) and then call `atNumber(fromNo + 1)` / `atNumberHeader(fromNo + 1)` under a separate `synchronized (this)` acquisition (`ChainDb.java:1910,1927`).
  - **Impact**: A concurrent `switchToFork` between the two lock acquisitions can pair `afterHash` on old branch `A` at height `n` with new branch `B`'s block at height `n + 1`, serving a discontinuous successor across forks (`Follower.hs:236,428`).
  - **Remediation**: In `ChainDb.next(byte[] afterHash)` and `ChainDb.nextHeader(byte[] afterHash)`, acquire `synchronized (this)` once to inspect `StoredBlock v = fragment.byHash(afterHash)`: if `v != null` and `v.blockNo() + 1 > immutable.tipNumber().orElse(Long.MIN_VALUE)`, return `Optional.ofNullable(fragment.byNumber(v.blockNo() + 1))` (or `.map(ChainDb::headerOf)` in `nextHeader`) inside that same lock acquisition; otherwise resolve from the immutable store.
- [x] `MEM14-1` (**LOW** / `ledger-conway`): `Mempool.incrementalDropReason` (`Mempool.java:4914,4946`) calls `validator.requireValidityInterval(levelTx, now)` during incremental `revalidate`, but omits `validator.requirePoolRetirementEpoch(levelTx, now)` (`LedgerValidator.java:4486,4524`), which full revalidation runs at `Mempool.java:6929` (`Shelley/Rules/Pool.hs:307`, `Shelley/API/Mempool.hs:313`).
  - **Impact**: On the incremental revalidation path (`revalidate(long currentSlot)`), a mempool transaction carrying a `PoolRetire(pool, e)` certificate whose retirement epoch `e <= currentEpoch` (or `e - currentEpoch > eMax`) after an epoch boundary survives incremental revalidation instead of being evicted with `PoolMedErrRetireWrongEpoch`.
  - **Remediation**: Invoke `validator.requirePoolRetirementEpoch(levelTx, now)` immediately after `validator.requireValidityInterval(levelTx, now)` at both the single-level (`Mempool.java:4914`) and multi-level (`Mempool.java:4946`) branches of `Mempool.incrementalDropReason`.
- [x] `GEN14-1` (**MEDIUM** / `node-diagnostics` & `node-app`): `ShelleyGenesis` (`ShelleyGenesis.java:53,103,261`) parses `slotLength` via `Number.longValue()`, truncating fractional `NominalDiffTimeMicro` slot durations (`Shelley/Genesis.hs:262,316,506`) in `FullNodeMain.slotTimeFromGenesis` (`FullNodeMain.java:1046`), `BootConfigStage.java:257`, and `BootServices.java:177`; `DiagnosticsJson.number()` (`DiagnosticsJson.java:170-198`) parses fractional numbers via `Double.parseDouble`, rounding high-precision decimals before `ConwayGenesis.unitInterval` (`ConwayGenesis.java:317-331`) or `ShelleyGenesis.exactRatio` (`ShelleyGenesis.java:208-212`); and `ShelleyGenesis` rejects `{numerator, denominator}` JSON-object rationals (`BaseTypes.hs:438-456`).
  - **Impact**: Subsecond (`0.1`, `0.5`) or non-integral (`1.5`) Shelley `slotLength` values truncate or fail boot; high-precision (>15–17 digit) rational decimals in `ShelleyGenesis` or `ConwayGenesis` lose precision through `Double.parseDouble`; and `ShelleyGenesis` files encoding rationals as `{"numerator": n, "denominator": d}` fail to parse.
  - **Remediation**: Return `BigDecimal` for non-integral JSON number tokens (and `BigInteger` when an integral token overflows `long`) in `DiagnosticsJson.number()`; add `long slotLengthMillis()` and `long slotLengthMicros()` on `ShelleyGenesis` wired into `FullNodeMain.slotTimeFromGenesis`, `BootConfigStage`, and `BootServices`; and parse `activeSlotsCoeff`, `decentralisationParam`, `rho`, `tau`, and `a0` in `ShelleyGenesis` via an exact rational helper that accepts both `Number` (`BigDecimal`) and `{numerator, denominator}` `Map` (exposing `Ratio activeSlotCoeffRatio()` and `Ratio decentralisationRatio()` while preserving all existing constructors and accessors).
- [x] `N2C14-1` (**MEDIUM** / `node-app`): `LocalStateQueryDispatcher.genesisConfig()` (`LocalStateQueryDispatcher.java:805-825`) hardcodes `activeSlotsCoeff = 1/20`, `slotsPerKESPeriod = 129_600`, `maxKESEvolutions = 62`, `slotLength = 1_000_000`, `updateQuorum = 5`, `maxLovelaceSupply = 45_000_000_000_000_000L`, and Preview's `GenesisConfigConstants` table even when a custom `ShelleyGenesis` is loaded in `LocalServicesStage.java:93` and wired via `N2cWiring.java:139` (`Ouroboros/Consensus/Shelley/Ledger/Query.hs:383,996`).
  - **Impact**: On custom devnets or private networks, N2C `GetGenesisConfig` (`CompactGenesis`) returns Preview's hardcoded constants instead of the node's loaded `ShelleyGenesis`.
  - **Remediation**: Pass the optional loaded `ShelleyGenesis` from `LocalServicesStage` through `N2cWiring.buildQueryDispatch` into `LocalStateQueryDispatcher` (keeping existing constructors delegating with `null`) and encode `CompactGenesis` from the loaded `ShelleyGenesis` when non-null (falling back to `GenesisConfigConstants` when `shelleyGenesis == null`).
- [x] `DJK14-1` (**MEDIUM** / `ledger-dijkstra` & `ledger-conway`): `DijkstraLedgerValidator.requireBatchWithinOriginalBalances` (`DijkstraLedgerValidator.java:1955-1985`) and `Mempool.requireHierarchyWithdrawalBounds` (`Mempool.java:5059-5090`) skip accounts where `!original.isRegistered(e.getKey())`, allowing a non-legacy top-level transaction to withdraw from a reward account that was unregistered before the transaction and registered only mid-batch by a sub-transaction's `SUBCERTS`, violating `Cardano.Ledger.Dijkstra.Rules.Entities.validateWithdrawalsAgainstOriginalAccounts` (`Entities.hs:341-375`, `WithdrawalAccountsMissingFromOriginal`).
  - **Impact**: A Dijkstra top-level transaction withdrawing `0` lovelace from an account registered mid-batch by a sub-transaction is accepted by `DijkstraLedgerValidator` and `Mempool` while rejected by `cardano-ledger` with `WithdrawalAccountsMissingFromOriginal`.
  - **Remediation**: In `DijkstraLedgerValidator.requireBatchWithinOriginalBalances` (`DijkstraLedgerValidator.java:1969-1971`) and `Mempool.requireHierarchyWithdrawalBounds` (`Mempool.java:5075-5077`), replace `if (!original.isRegistered(e.getKey())) { continue; }` with throwing `ValidationException` (`WithdrawalAccountsMissingFromOriginal`).
- [x] `BYR14-1` (**MEDIUM** / `ledger-byron`): `ByronTx.decodeWitnesses` (`ByronTx.java:118-130`) silently skips unknown witness tags (`tag != 0 && tag != 2`) instead of throwing `CborException` (`TxWitness.hs:118-128`, `DecoderErrorUnknownTag`) and does not enforce 2-element `[key, sig]` arity or key/signature byte lengths (`VerificationKey.hs:88-97`); `ByronWitness.verifySignature` (`ByronWitness.java:81-96`) silently zero-pads/truncates keys via `Arrays.copyOf(key, 32)` instead of rejecting `key.length != (redeem ? 32 : 64) || sig.length != 64`; and `ByronTx.decodeTx` (`ByronTx.java:139-194`) does not enforce 3-element outer `[inputs, outputs, attributes]` arity (`Tx.hs:110-113`), non-empty `inputs`/`outputs` (`decodeNonEmptyList`, `DecCBOR.hs:455-456`), or consume the 3rd element (`attributes`).
  - **Impact**: Malformed Byron transactions with unknown witness tags, short/overlong keys or signatures, empty inputs/outputs, or wrong outer array arity are accepted or mis-paired during Byron decoding and verification.
  - **Remediation**: In `ByronTx.decodeWitnesses`, require `tag == 0 || tag == 2`, require `innerLen == 2`, and require `key.length == (tag == 2 ? 32 : 64)` and `sig.length == 64` (throwing `CborException` otherwise). In `ByronWitness.verifySignature`, return `false` if `key == null || sig == null || sig.length != 64 || key.length != (redeem ? 32 : 64)`. In `ByronTx.decodeTx`, require `txLen == 3`, require at least 1 input and at least 1 output (`!inputs.isEmpty() && !outputs.isEmpty()`), and consume the 3rd element (`r.skipItem()`) after reading outputs. (Do not enforce `ByronAddress.decode` inside `ByronTx.decodeTx` so synthetic unit-test fixtures with short stand-in address bytes remain compatible.)
- [x] `NET14-1` (**LOW** / `network-protocols`): `EndorserBlock.decode(CborReader)` (`EndorserBlock.java:131-140`) rejects `pairs < 0` and `pairs > MAX_REFERENCES`, but allows `pairs == 0` (an empty EndorserBlock with zero transaction references), which upstream `LeiosDemoTypes.hs` `decodeLeiosEb` rejects (`n < 1`).
  - **Impact**: A peer can send a 0-reference `EndorserBlock` CBOR payload that passes `EndorserBlock.decode` instead of failing at the wire codec boundary.
  - **Remediation**: In `EndorserBlock.decode(CborReader)`, reject `pairs < 1` (`if (pairs < 1 || pairs > MAX_REFERENCES)`) with `CborException`.

---

## 13. Round 15 Findings (`kimi` K3-256k Conformance & Defensive Security Pass — 2026-10-24)

- [x] `LED15-1` (**LOW** / `ledger-conway` & `node-app`): `SnapshotGovStateLoader.buildInputs` (`SnapshotGovStateLoader.java:765,781-782`) and `GovernanceBoot.buildRatifySeed` (`GovernanceBoot.java:1610-1613`) derive `elected` from `!seed.committeeMembers().isEmpty()` instead of reading `seed.committeeElected()` (`isSJust ensCommittee`, `Conway/Governance/Internal.hs:371,505-508`), and `SnapshotGovStateLoader.buildInputs` hardcodes `VoteTally.DefaultVote.NO` for every pool instead of accepting a pool default-vote resolver derived from each pool's reward-account DRep delegation (`Conway/Rules/Ratify.hs:216-224`).
  - **Impact**: When a snapshot has an elected-but-empty constitutional committee (`SJust (Map.empty, threshold)`), `SnapshotGovStateLoader.buildInputs` and `GovernanceBoot.buildRatifySeed` misclassify the committee as unelected (`NoConfidence` state), selecting no-confidence thresholds instead of normal thresholds; and on the `GovernanceEnactor` fallback recompute path, non-voting pools whose reward accounts delegate to `AlwaysAbstain` or `AlwaysNoConfidence` are tallied as `DefaultVote.NO`.
  - **Remediation**: Use `seed.committeeElected()` (and `Long.compareUnsigned(activeCount, committeeMinSize) >= 0`) in `SnapshotGovStateLoader.buildInputs` and `GovernanceBoot.buildRatifySeed`, add a 6-arg `SnapshotGovStateLoader.buildInputs` overload accepting `Function<Credential, VoteTally.DefaultVote> poolDefaultVote` (with the 5-arg overload delegating with `pool -> VoteTally.DefaultVote.NO`), and wire pool default-vote resolution in `GovernanceEnactor` and `GovernanceBoot`.

---

## 14. Round 16 Findings (`kimi` K3-256k Conformance & Defensive Security Pass — 2026-10-24)

- [x] `LED16-1` (**LOW** / `node-app`): `GenesisStakingReplay.runEnactment` (`GenesisStakingReplay.java:642-672,1076-1180`) passes the live `governance.govState()` directly to `GovernanceEnactment.enactForEpoch` at epoch boundary `epoch`, tallying proposals tabled and votes cast during the epoch `epoch - 1` that just ended instead of the proposal/vote snapshot frozen into the DRep pulser at the previous boundary (`Conway/Rules/Epoch.hs:308-318,376`, `DRepPulser.hs:417`, `Conway/Governance.hs:510`).
  - **Impact**: During offline genesis staking replay (`GenesisStakingReplay`), a governance action tabled or voted on during epoch `E - 1` can be ratified at the `E - 1 -> E` boundary one epoch earlier than upstream `cardano-ledger`'s DRep pulser model.
  - **Remediation**: In `GenesisStakingReplay`, snapshot `frozenProposals = governance.govState()` and `frozenProposalsEpoch = ledgerState.currentEpoch()` at the end of each epoch-boundary iteration in `advanceEpochTo`, and in `runEnactment(long epoch)` tally `frozenProposals` when `frozenProposals != null && frozenProposalsEpoch == epoch - 1` (falling back to `governance.govState()` for direct unit-test calls) while excluding any proposal whose `tablingEpoch.get(id) >= epoch - 1`.
- [x] `LED16-2` (**LOW** / `node-app`): `PreConwayPParamUpdate.decode` (`PreConwayPParamUpdate.java:123-149`) and `PreConwayPParamUpdate.scalarDelta` (`PreConwayPParamUpdate.java:265-279`) iterate `for (long i = 0; i < n; i++)` over `readMapHeader()`, silently dropping indefinite-length CBOR maps or arrays (`n == -1`), whereas `PreConwayPParamUpdate.costModelsDelta` (`:370-382`) and `UpdateProposals.decodeParamsUpdate` handle indefinite-length CBOR framing (`Shelley/PParams.hs:728-765`).
  - **Impact**: In `GenesisStakingReplay`, a pre-Conway transaction body or `ppupdate` map encoded with indefinite-length CBOR framing (`bf ... ff` or `9f ... ff`) is silently skipped by `PreConwayPParamUpdate.decode` / `scalarDelta`.
  - **Remediation**: Handle `n < 0` (`!r.tryReadBreak()`) in `PreConwayPParamUpdate.decode` (for the outer body map, the `[proposals, epoch]` array, and the `proposers` map) and in `PreConwayPParamUpdate.scalarDelta`, matching `costModelsDelta`.
- [x] `NET16-1` (**LOW** / `network-protocols`): `KeepAliveServer.run` (`KeepAliveServer.java:52-70`) and N2N `ChainSyncResponder.run` (`ChainSyncResponder.java:126-144` / `ChainSyncServer.java`) call untimed `channel.receive(...)` when waiting in client-agency states (`SingClient` / `SingIdle`), instead of enforcing configurable N2N responder idle timeouts (`KeepAlive` `SingClient = 97_000L` ms per `Ouroboros.Network.Protocol.KeepAlive.Codec:110-122`; N2N `ChainSync` `SingIdle = 3_373_000L` ms per `Cardano.Network.Diffusion.Configuration:80-81`, keeping `0L` / `noTimeLimits` on N2C `LocalChainSyncServer`).
  - **Impact**: A remote N2N peer that completes the handshake and then remains silent in `KeepAlive` `SingClient` or `ChainSync` `SingIdle` holds its responder virtual thread and mux channel open indefinitely instead of timing out after the upstream agency limit.
  - **Remediation**: Add configurable `idleTimeoutMillis` (defaulting to `97_000L` ms on `KeepAliveServer` via `-Dcardano.bean.keepalive.serverIdleTimeoutMillis` and `3_373_000L` ms on N2N `ChainSyncResponder` / `ChainSyncServer` via `-Dcardano.bean.chainsync.serverIdleTimeoutMillis`, while keeping `0L` on N2C `LocalChainSyncServer` where `answerInitialTipProbe == true`) and call `channel.receive(..., idleTimeoutMillis)` when `idleTimeoutMillis > 0`.

---

## 15. Round 17 Findings (`kimi` K3-256k Conformance & Defensive Security Pass — 2026-10-24)

- [x] `CON17-1` (**LOW** / `consensus`): `SegwitBlock.decode` (`SegwitBlock.java:99-160`) enforces era segment counts and rejects Byron/unknown arms (`blockArm < 2 || blockArm > 8`) only when `eraBlock` is an indefinite-length array (`elements < 0`); on definite-length arrays (`elements >= 0`) it checks only `elements >= 1`, allowing Byron/unknown arms, `elements == 1` zero-segment blocks that crash `transactionBodies()` with `IndexOutOfBoundsException`, wrong era segment counts (`Shelley/Block.hs:42`, `Alonzo/Block.hs:42`, `Babbage/BlockBody.hs:52`, `Conway/BlockBody.hs:52`, `Dijkstra/Block.hs:39`), and trailing bytes after the outer 2-element array.
  - **Impact**: Malformed definite-length era blocks with Byron/unknown arms, zero segments (`elements == 1`), mismatched segment counts, or trailing outer bytes pass `SegwitBlock.decode` and can throw `IndexOutOfBoundsException` when callers access `transactionBodies()`.
  - **Remediation**: In `SegwitBlock.decode`, validate `blockArm` (`2..8`) and the era's valid segment count on definite-length era blocks (`3` for arms `2..4`, `4` for arms `5..6`, `4` or `6` for arm `7`, and `1`, `4`, or `6` for arm `8`), and require `!r.hasRemaining()` after reading the era block.

---

## 16. Round 18 Findings (`kimi` K3-256k Conformance & Defensive Security Pass — 2026-10-24)

- [x] `LED18-1` (**MEDIUM** / `ledger-conway`): `LedgerStateCheckpointCodec.writeOptionalRewardParams` (`LedgerStateCheckpointCodec.java:457-488`) and `readOptionalRewardParams` (`LedgerStateCheckpointCodec.java:955-984`) encode and decode only the 5 pre-Dijkstra `RewardParams` components (`rho, tau, a0, nOpt, d`), silently dropping the 6th component `maxPledgeLeverage` (`RewardParams.java:31-32`, Dijkstra CIP-50 protocol-parameter key 38, `SnapShots.hs:141-166`, `Rewards.hs:361,385`).
  - **Impact**: When a Dijkstra-era node with a non-null `maxPledgeLeverage` (`ppMaxPledgeLeverage`) cuts a ledger-accounting checkpoint and resumes via `LedgerCheckpointResume.restoreLedgerState`, `maxPledgeLeverage` is restored as `null` in both current and staged `RewardParams`, uncapping pool relative stake `sigma'` in `Rewards.optimalRewardExact` (`Rewards.java:232-233`) and diverging from upstream `cardano-ledger` reward calculations after restart.
  - **Remediation**: In `LedgerStateCheckpointCodec.writeOptionalRewardParams` and `readOptionalRewardParams`, preserve the exact existing 5/6-element encoding whenever `maxPledgeLeverage == null` (so all existing v8–v14 checkpoints remain byte-identical), and when `maxPledgeLeverage != null` write it as a 2-element `Ratio` array immediately after `d` (outer array length `6` with `MajorType.ARRAY` at element 5 when `staged.isEmpty()`, or length `7` when `!staged.isEmpty()`; staged entry array length `6` when `stagedEntry.maxPledgeLeverage() != null`), decoding `MajorType.ARRAY` at element 5 (when `n == 6 && staged != null`) or element 5 of `n == 7` (and `entryLen == 6` in staged entries) back into `new RewardParams(rho, tau, a0, nOpt, d, maxPledgeLeverage)`.
- [x] `NET18-1` (**MEDIUM** / `network-protocols`): `OutboundN2nCaptureTransport.RealLink.follow` (`OutboundN2nCaptureTransport.java:1034-1040`) queries `peerTip(client)` (`findIntersect([ORIGIN])`, which moves the remote peer's server-side cursor to `ORIGIN`) and then calls `client.findIntersect(List.of(start))`; if that returns `IntersectNotFound`, it retries `start = peerTip(client).point(); client.findIntersect(List.of(start));` and discards the second `findIntersect` result (`ChainSync/Server.hs:103-146`).
  - **Impact**: A malicious or rapidly-forking capture peer that replies `IntersectNotFound` twice leaves its server-side cursor at `ORIGIN` (`ChainSyncResponder.java:96,235-245`) while `RealLink.follow()` enters the `requestNext()` loop, allowing the remote peer to stream the entire chain history from genesis (`~12M` headers) into the capture consumer.
  - **Remediation**: In `OutboundN2nCaptureTransport.RealLink.follow`, check the return value of the retry `client.findIntersect(List.of(start))` and throw `new ProtocolException("peer refused tip intersection twice")` if it is not an `IntersectFound`, routing through the existing `Event.Violation(..., FailureKind.PROTOCOL, ...)` + `initiateClose` handler (`OutboundN2nCaptureTransport.java:1024-1030`).

---

## 17. Round 19 Findings (`kimi` K3-256k Conformance & Defensive Security Pass — 2026-10-24)

- [x] `CON19-1` (**HIGH** / `node-app`): `SinglePeerValidationWindow.prepare` (`SinglePeerValidationWindow.java:113-118`) invokes `headers.validateCandidate(anchor, candidateHeaders)` without catching `HeaderValidationException`. Because `HeaderMonitor.validateCandidate` (`HeaderMonitor.java:1239-1241`) copies `enforce` (`HeaderMonitor.java:530`, defaulting to `true` in `NodeConfig.java:409` / `SnapshotBoot.java:868`), any invalid header on a candidate fork branch throws `HeaderValidationException` out of `SinglePeerValidationWindow.prepare` and `SinglePeerForkReorg.offer` (`SinglePeerForkReorg.java:309-313, 399-413`), bypassing `reset()`, `publishBufferedTip()`, and `rejectedBranchTipHash` memoization (`ChainSel.hs:1677-1680`).
  - **Impact**: On a single-peer `--target` producer, a single rejected header on a competing fork branch escapes `forkReorg.offer` into `NodeFollower`'s generic reconnect catch (`NodeFollower.java:964-993, 1310-1311`), causing an infinite reconnect/re-fetch loop; and if an earlier shorter block on the branch had already published `bufferedBranchTipBlockNo >= 0`, `forgeShouldDeferToNetworkBranch()` remains `true`, permanently stalling block production.
  - **Remediation**: In `SinglePeerValidationWindow.prepare`, catch `HeaderValidationException` around `headers.validateCandidate(anchor, candidateHeaders)` and return `Prepared.invalid()` (keeping `HeaderMonitor.validateCandidate` throwing when called directly, preserving `Regression_c26_header_monitor_absent_issuer_at_a_coefficient_of_one.java:249-256`); and in `SinglePeerForkReorg.decide` (`SinglePeerForkReorg.java:406-413`), capture `byte[] rejectedTip = branch.isEmpty() ? null : branch.getLast().stored().hash();` before `reset()` and return `rejectWithoutRetention(rejectedTip, Result.REJECTED_INVALID)` when `prepared.verdict() == SinglePeerValidationWindow.Verdict.INVALID`.
- [x] `CON19-2` (**LOW** / `node-app`): `HeaderMonitor.check` (`HeaderMonitor.java:912-913, 941-951, 983-1035, 1105-1107, 1184-1187`) mutates `maxProtocolMajor` (`:950`) and `ocertCounters` (`:985, 1033`) before the Praos crypto/leadership checks (`:1077-1192`), and its enforce-mode refusal unwind (`:1017-1018, 1106-1107, 1185-1186`) restores only `nonces` and `currentEpoch`, leaving `ocertCounters` and `maxProtocolMajor` mutated as if the refused header had been accepted (`Praos.hs`, `TPraos.hs`).
  - **Impact**: When `HeaderMonitor.check` refuses a header in enforce mode after advancing `ocertCounters` (e.g., on a Praos crypto or leadership failure), the issuer's operational-certificate counter remains advanced in `ocertCounters`, causing a subsequent valid header from that issuer with its previous counter to be falsely rejected under the `m <= n <= m + 1` rule.
  - **Remediation**: Snapshot `long preCheckMaxProtocolMajor = maxProtocolMajor;` and `Long preCheckOcertCounter = ocertCounters.get(issuerHex);` before mutating them in `HeaderMonitor.check`, and restore `maxProtocolMajor` and `ocertCounters` alongside `nonces` and `currentEpoch` on every enforce-mode unwind path (`:1017-1018, 1106-1107, 1185-1186`).

---

## 18. Round 20 Findings (`kimi` K3-256k Conformance & Defensive Security Pass — 2026-10-24)

- [x] `CON20-1` (**MEDIUM** / `consensus`): `EbCertVerifier.verifyFa` (`EbCertVerifier.java:235, 248`) and `FaEbCertifier.addNonPersistent` (`FaEbCertifier.java:121-122`) pass `registry.committeeSize()` (the total committee target size `n`) to `LeiosSortition.isEligible(...)` instead of `registry.committeeSize() - registry.persistentCount()` (the non-persistent committee seat count `n - n_persistent`), diverging from upstream `ouroboros-leios` `crypto-benchmarks.rs/src/vote.rs:123, 146` (`let nonpersistent_voters = reg.voters - reg.persistent_id.len(); ... voter_check(nonpersistent_voters, &s, &p) > 0`).
  - **Impact**: Passing `n` instead of `n - n_persistent` inflates `x = votes * s` in `LeiosSortition.voterCheck`, making non-persistent voter sortition strictly more permissive and causing `EbCertVerifier.verifyFa` and `FaEbCertifier.addVote` to accept non-persistent signers whose `sigma_eid` wins `voterCheck(n, s, p)` (`> 0`) but loses `voter_check(n - n_persistent, s, p)` (`== 0`).
  - **Remediation**: In `EbCertVerifier.verifyFa` (`EbCertVerifier.java:235`) and `FaEbCertifier.addNonPersistent` (`FaEbCertifier.java:121-122`), pass `registry.committeeSize() - registry.persistentCount()` to `LeiosSortition.isEligible`.
- [x] `DJK20-1` (**LOW** / `ledger-dijkstra`): `DijkstraGuards.decode` (`DijkstraGuards.java:144-146`) throws `IllegalStateException("guards (body key 14) must be a non-empty set")` when `credentials.isEmpty()`, whereas upstream `Cardano/Ledger/Dijkstra/TxBody.hs:399-401` decodes body key 14 via `decodeGuards` (`decodeOSet` -> `decodeSetLikeEnforceNoDuplicates`) without `failOnNull` (`conformance/catalogue/15-cddl-vs-code.md` `CDL-06`, `MUST-INHERIT`, test vector `a40080018002000e80`).
  - **Impact**: Any Dijkstra transaction carrying an empty `guards` set (`14: []` or `14: #6.258([])`) that enters `DijkstraTxAdmission` (mempool admission) or `DijkstraTxLevels.requireEraDecodes` (any Dijkstra block transaction with keys `23..27` or sub-transactions carrying `14: []`) throws `IllegalStateException` and is rejected instead of decoded as an empty guard credential list.
  - **Remediation**: Remove the `if (credentials.isEmpty())` throw in `DijkstraGuards.decode` (`DijkstraGuards.java:144-146`) and update its Javadoc (`DijkstraGuards.java:83-85`) to cite `CDL-06` (`Cardano/Ledger/Dijkstra/TxBody.hs:399-401`), returning `new DijkstraGuards(credentials)` with an empty list when `14: []` is decoded.

---

## 19. Round 21 Findings (`kimi` K3-256k Conformance & Defensive Security Pass — 2026-10-24)

- [x] `MTH21-1` (**LOW** / `node-app`): `SnapshotDownloader.signedLedgerDir` (`SnapshotDownloader.java:172-179`) reads `dbRoot.resolve("ancillary_manifest.json")` using unbounded `Files.readAllBytes(...)` after `MithrilArchive.extractTarZst` extracts the ancillary archive under `ExtractLimits.defaults()` (`maxEntryBytes = 16 GiB`), whereas `MithrilSnapshotVerification.verify` (`MithrilSnapshotVerification.java:154-156`) bounds the manifest read via `MithrilArchive.readBoundedRegularFile(manifestFile, maxMetadataBytes(), MANIFEST)`.
  - **Impact**: A compromised or malicious Mithril aggregator/CDN serving an ancillary archive with an oversize `ancillary_manifest.json` causes `SnapshotDownloader.signedLedgerDir` to allocate an unbounded byte array (or throw `OutOfMemoryError` at `>= 2 GiB`) instead of failing fast at the 64 MiB `maxMetadataBytes()` ceiling.
  - **Remediation**: In `SnapshotDownloader.signedLedgerDir` (`SnapshotDownloader.java:173-175`), replace `Files.readAllBytes(dbRoot.resolve("ancillary_manifest.json"))` with `MithrilArchive.readBoundedRegularFile(dbRoot.resolve("ancillary_manifest.json"), MithrilSnapshotVerification.maxMetadataBytes(), "ancillary_manifest.json")`.
- [x] `MTH21-2` (**LOW** / `node-app` & `node-diagnostics`): `AncillaryManifest.decodeProtocolKeyHex` (`AncillaryManifest.java:199-206`) and `MithrilCertificateChain.decodeProtocolKeyHex` (`MithrilCertificateChain.java:238-246`) convert JSON array elements via `((Number) ...).intValue()`, which silently truncates fractional `BigDecimal` numbers (`5.9 -> 5`) and throws `ClassCastException` on non-numeric JSON elements, diverging from upstream `mithril-common` serde `Vec<u8>` deserialization and `MithrilStmVerifier.bytesOf` (`MithrilStmVerifier.java:262-273`).
  - **Impact**: Malformed JSON-hex protocol keys or signatures containing fractional numbers or non-numeric elements are either silently truncated to integers or throw `ClassCastException` instead of `IllegalArgumentException`.
  - **Remediation**: In both `AncillaryManifest.decodeProtocolKeyHex` and `MithrilCertificateChain.decodeProtocolKeyHex`, verify `elem instanceof Long || elem instanceof Integer` before extracting the integral value and checking `0..255`, throwing `IllegalArgumentException` otherwise.

---

## 20. Round 22 Findings (`codex` GPT-6-Astra Conformance & Defensive Security Pass — 2026-10-24)

- [x] `GOV22-1` (**HIGH** / `ledger-conway`): `LedgerValidator.requireGovernanceProposals` (`LedgerValidator.java:3458-3569`) validates `TreasuryWithdrawals` (`ZeroTreasuryWithdrawals`, `TreasuryWithdrawalsNetworkIdMismatch`) at lines 3536–3567, but has no branch for `Governance.GovAction.UpdateCommittee(prev, removed, added, quorum)` to check that the intersection of `removed` (`List<Credential>`) and `added` (`List<CommitteeMember>`, each carrying `CommitteeMember.coldCredential()`) is empty, diverging from upstream `cardano-ledger-505fa722` `Cardano/Ledger/Conway/Rules/Gov.hs:551-553` (`let conflicting = Set.intersection (Map.keysSet membersToAdd) membersToRemove in failOnNonEmptySet conflicting (injectFailure . ConflictingCommitteeUpdate)`).
  - **Impact**: A Conway or Dijkstra transaction proposing an `UpdateCommittee` that both removes and adds the same cold credential is accepted by `LedgerValidator.requireGovernanceProposals` (mempool admission, block forging, and block application) without raising `ConwayApplyTxErr.ConflictingCommitteeUpdate`, whereas upstream `cardano-node` unconditionally rejects it at proposal time (`GOV-34`, `GOV-69`).
  - **Remediation**: In `LedgerValidator.requireGovernanceProposals` (`LedgerValidator.java:3567`), add an `else if (proposal.action() instanceof Governance.GovAction.UpdateCommittee updateCommittee)` branch that computes the intersection of `updateCommittee.removed()` and `updateCommittee.added()` (`CommitteeMember::coldCredential`), orders any conflicting credentials by the ledger's `Ord Credential` (`ScriptHashObj` before `KeyHashObj`, then unsigned 28-byte hash), maps them via `wireCredential`, and throws `ValidationException` carrying `new ConwayApplyTxErr.ConflictingCommitteeUpdate(members)`.

---

## 21. Round 23 Findings (`codex` GPT-6-Astra Conformance & Defensive Security Pass — 2026-10-24)

- [x] `GOV23-1` (**HIGH** / `ledger-conway`): Outside Conway bootstrap (`protocolMajor != 9`), `LedgerValidator.requireGovernanceProposals` (`LedgerValidator.java:3529-3568`), `GovStateChecks` (`GovStateChecks.java:199-221`), and `CertStateSource.credentialsFor` (`CertStateSource.java:58-63`) check stake-account registration only for `proposal.rewardAccount()` (`ProposalReturnAccountDoesNotExist`), omitting the beneficiary accounts in `Governance.GovAction.TreasuryWithdrawals.rewardAccounts()` (`Cardano/Ledger/Conway/Rules/Gov.hs:509-520`, `TreasuryWithdrawalReturnAccountsDoNotExist`).
  - **Impact**: A post-bootstrap transaction proposing a `TreasuryWithdrawals` action with a registered deposit-return account but one or more unregistered beneficiary reward accounts is accepted by `LedgerValidator` (mempool admission, forge retention, and block validation), whereas upstream `cardano-node` rejects it with `TreasuryWithdrawalReturnAccountsDoNotExist`.
  - **Remediation**: Expand `CertStateSource.credentialsFor` (`CertStateSource.java:58-63`) to include `Addresses.rewardAccountCredential(target)` for every `target` in `TreasuryWithdrawals.rewardAccounts()`; add `GovStateChecks.unregisteredTreasuryWithdrawalAccounts(List<ProposalProcedure> proposals, CertState certState)` (null-tolerant when `certState == null`); and enforce it in `LedgerValidator.requireGovernanceProposals` when `returnAccountsJudged` is true, throwing `ValidationException` naming `TreasuryWithdrawalReturnAccountsDoNotExist`.
- [x] `GOV23-2` (**HIGH** / `ledger-conway`): `LedgerValidator.requireGovernanceProposals` (`LedgerValidator.java:3568-3592`) and `requirePoolRetirementEpoch` (`LedgerValidator.java:4511-4554`) do not check that each newly added committee member in `Governance.GovAction.UpdateCommittee.added()` has `Long.compareUnsigned(member.epoch(), currentEpoch) > 0`, diverging from upstream `Cardano/Ledger/Conway/Rules/Gov.hs:555-556` (`let invalidMembers = Map.filter (<= currentEpoch) membersToAdd in failOnNonEmptyMap invalidMembers (injectFailure . ExpirationEpochTooSmall)`).
  - **Impact**: When `epochOfSlot` and a validation slot are wired, `LedgerValidator` accepts `UpdateCommittee` proposals adding members whose term-end epoch is at or before `currentEpoch`, whereas upstream `cardano-node` rejects them at phase-1 admission/block application with `ExpirationEpochTooSmall`.
  - **Remediation**: Record the active `OptionalLong validationSlot` on `LedgerValidator` whenever `applyBlockTransaction`, `requireValidityInterval`, or `requirePoolRetirementEpoch` is called with a non-negative slot; add `requireCommitteeTermEpoch(Transaction tx, OptionalLong slot)` checking `Long.compareUnsigned(member.epoch(), currentEpoch) <= 0` when `epochOfSlot != null && slot.isPresent()`; and invoke it from both `requireGovernanceProposals` (using `validationSlot`) and `requirePoolRetirementEpoch(Transaction tx, OptionalLong slot)` (so mempool admission, incremental revalidation, forge retention, and block validation all enforce `ExpirationEpochTooSmall`).
- [x] `DJK23-1` (**MEDIUM** / `ledger-conway` & `ledger-dijkstra`): `LedgerValidator.setHierarchyScripts` (`LedgerValidator.java:775-777`) forwards the hierarchy-wide native-script map only to `WitnessValidator`, while `LedgerValidator.requireInputsAndWitnesses` (`LedgerValidator.java:4064-4079`) invokes `ScriptPurposePlan.enforce` with only the single level's `witnessSet` before checking `if (!witnesses.judgesHierarchyLevel())`. When `scriptPlanEnforce` is enabled on a hierarchy validator, `ScriptPurposePlan.build` (`ScriptPurposePlan.java:360-365, 386-393`) rejects cross-level native-script witnesses as locally extraneous or locally missing before `LedgerValidator.requireHierarchyScriptWitnesses` runs (`Cardano/Ledger/Dijkstra/Rules/Utxow.hs:252-277`, `SubUtxow.hs:231-260`).
  - **Impact**: Valid Dijkstra transaction hierarchies that place a native script witness at one level for an input/purpose at another level are falsely rejected with `ExtraneousScripts` or `MissingScripts` when `scriptPlanEnforce` is enabled.
  - **Remediation**: Retain `hierarchyScripts` on `LedgerValidator` in `setHierarchyScripts` and pass it to `ScriptPurposePlan.enforce` / `ScriptPurposePlan.build`; when `hierarchyNativeScripts != null`, skip the per-level `rejectExtraneousWitness` checks (which `requireHierarchyScriptWitnesses` judges across the whole hierarchy) and fall back to `hierarchyNativeScripts.get(hash)` when resolving a needed native script provider on that level.
- [x] `LED23-3` (**LOW** / `ledger-conway`): `ScriptPurposePlan.build` (`ScriptPurposePlan.java:459-462`) constructs `new ConwayApplyTxErr.RedeemerPointer(p.tag().ordinal(), p.index())` by widening `int p.index()` directly to `long` instead of `Integer.toUnsignedLong(p.index())`, sign-extending upper-half `Word32` redeemer indices (`0x8000_0000 .. 0xFFFF_FFFF`) into negative `long` values that `HardForkApplyTxErrCodec.java:1256` encodes as 8-byte `uint64` values outside `Word32` (`Cardano/Ledger/Conway/Scripts.hs:202-209`).
  - **Impact**: An `ExtraneousRedeemers` structured rejection for a redeemer with an upper-half `Word32` index encodes a 64-bit unsigned integer (`0xFFFF_FFFF_8000_0000 .. 0xFFFF_FFFF_FFFF_FFFF`) that upstream `DecCBOR` `Word32` decoders reject.
  - **Remediation**: Use `Integer.toUnsignedLong(p.index())` when constructing `ConwayApplyTxErr.RedeemerPointer` in `ScriptPurposePlan.java:461`.
- [x] `NET23-1` (**MEDIUM** / `network-protocols`): `DemoLeiosFetch.selectIndices` (`DemoLeiosFetch.java:327-341`) checks `index >= MAX_BLOCK_TRANSACTIONS` (`13_888`, the W36 limit) unconditionally, and `LeiosEbFollower.pullClosure` (`LeiosEbFollower.java:2237`) calls `DemoLeiosFetch.selectIndices(batch)` without passing `wire`, whereas `WireGeneration.W41` and `WireGeneration.W42` permit up to `W41_MAX_TXS_PER_EB = 17_142` references per EB (`LeiosDemoTypes.hs:2640-2650`).
  - **Impact**: Under W41/W42, a valid EB with `13,889 .. 17,142` transaction references decodes cleanly, but `LeiosEbFollower.pullClosure` throws `IllegalArgumentException` from `DemoLeiosFetch.selectIndices` whenever it requests any missing transaction at index `>= 13,888`.
  - **Remediation**: Add `DemoLeiosFetch.selectIndices(Collection<Integer> indices, WireGeneration wire)` bounding `index < 0 || index >= wire.maxTxsPerEb()` (with `selectIndices(indices)` delegating to `WireGeneration.W36`), and pass `wire` from `LeiosEbFollower.pullClosure` (`LeiosEbFollower.java:2237`).
- [x] `NET23-2` (**MEDIUM** / `network-protocols`): `LocalTxMonitorServer.serve` (`LocalTxMonitorServer.java:71-77`) handles `LocalTxMonitorMessage.Acquire` identically in `StIdle` (`MsgAcquire`) and `StAcquired` (`MsgAwaitAcquire`), calling `handler.snapshot()` and replying `MsgAcquired` immediately even when the mempool snapshot is unchanged, diverging from upstream `Ouroboros/Consensus/MiniProtocol/LocalTxMonitor/Server.hs:86-105` (`check (not (snapshot `isSameSnapshot` snapshot'))`).
  - **Impact**: A local N2C client sending `MsgAwaitAcquire` (`[1]`) while in `StAcquired` to block until the mempool changes receives an immediate `MsgAcquired` with the identical snapshot, causing busy-wait polling loops.
  - **Remediation**: Add `Snapshot.isSameSnapshot(Snapshot a, Snapshot b)` (comparing `slotNo` and the ordered `txIds`/`txs` byte arrays) and `default Snapshot awaitSnapshot(Snapshot previous) throws InterruptedException` on `LocalTxMonitorHandler` (polling `snapshot()` with a short sleep until `!Snapshot.isSameSnapshot(previous, current)`), and in `LocalTxMonitorServer.serve` call `acquired ? handler.awaitSnapshot(snapshot) : handler.snapshot()`, handling `InterruptedException` cleanly in `LocalTxMonitorServer.run`.
- [x] `NET23-3` (**LOW** / `network-protocols`): `LocalStateQuery.decode` (`LocalStateQuery.java:90-147`) narrows `long tag = r.readUInt()` via `switch ((int) tag)` without checking `Long.compareUnsigned(tag, 11) <= 0` and narrows the `Failure` reason `(int) r.readUInt()` at line 109 without validating that the reason is `0` (`AcquireFailurePointTooOld`) or `1` (`AcquireFailurePointNotOnChain`), diverging from upstream `Ouroboros/Network/Protocol/LocalStateQuery/Codec.hs:67-73, 148-204`.
  - **Impact**: `LocalStateQuery.decode` accepts 64-bit unsigned tags whose low 32 bits alias a valid tag `0..11` (e.g., `1L << 32` aliasing `Acquire`) and accepts out-of-domain `Failure` reason codes outside `{0, 1}`.
  - **Remediation**: In `LocalStateQuery.decode`, reject `Long.compareUnsigned(tag, 11) > 0` before switching on `(int) tag`, and in `case 2` (`Failure`) read `long reason = r.readUInt()`, reject `reason != 0 && reason != 1` with `ProtocolException`, and pass `(int) reason` to `LocalStateQueryMessage.Failure`.

---

## 22. Round 24 Findings (`codex` GPT-6-Astra Conformance & Defensive Security Pass — 2026-10-24)

- [x] `PLT24-1` (**HIGH** / `ledger-conway` & `plutus-uplc`): `Phase2Validator.evaluateScripts` (`Phase2Validator.java:198-248`), `Phase2Validator.logicallyValidCounting` (`Phase2Validator.java:511-542`), and `Phase2Validator.evaluateWithArguments` (`Phase2Validator.java:593-612`) apply the `ScriptContext` arguments to the decoded program and enter `CekMachine.evaluateWithinBudget` directly without running the static de Bruijn scope check (`UPLC.checkScope`), diverging from upstream `PlutusLedgerApi/Common/Eval.hs:108-132, 270-275` (`mkTermToEvaluate` -> `UPLC.checkScope appliedT`) and `UntypedPlutusCore/Check/Scope.hs:28-55`.
  - **Impact**: A Plutus validator containing an out-of-scope de Bruijn variable (or a non-zero binder index) inside an unevaluated `Lambda` or `Delay` branch is accepted by `Phase2Validator` when execution does not enter that branch, whereas upstream `cardano-node` (`mkTermToEvaluate`) rejects the script before CEK evaluation with `DeBruijnError (FreeIndex i)` (as pinned by `plutus-ledger-api/test/Spec/Eval.hs:109-122`).
  - **Remediation**: Add a stack-safe (iterative work-stack) `checkScope(UplcAst.Term term)` helper in `Phase2Validator` matching `UntypedPlutusCore/Check/Scope.hs:28-55` (`Variable`: `1 <= deBruijnIndex <= level`; `Lambda`: `!name.isDeBruijn() || name.deBruijnIndex() == 0`, recurse on `body` at `level + 1`; `Apply`: recurse on `function` and `argument` at `level`; `Force` / `Delay`: recurse on `body` at `level`; all other terms `Constant`, `Builtin`, `Error`, `Constr`, `Case`: no-op matching upstream `_ -> pure ()`), and invoke `checkScope(applied)` before `CekMachine.evaluateWithinBudget` in `evaluateScripts`, `logicallyValidCounting`, and `evaluateWithArguments`.
- [x] `CON24-1` (**MEDIUM** / `node-app`): Single-peer reorganization fails at the legal `k`-block rollback boundary (`maxRollbackDepth = k`) due to three interacting checks: (1) `HeaderMonitor.trimHistory` (`HeaderMonitor.java:1404-1408`) keeps only `maxHistory = k` post-header checkpoints instead of `k + 1` (the anchor plus `k` successors, matching `Ouroboros/Consensus/HeaderStateHistory.hs:89-97`), evicting the anchor checkpoint as soon as the `k`-th successor header is folded; (2) `SinglePeerForkReorg.retain` (`SinglePeerForkReorg.java:318-336`) and the default byte cap (`SinglePeerForkReorg.java:182`) cap the replacement suffix at `k` blocks instead of `k + 1` blocks, rejecting a strict-follower alternative branch that needs `k + 1` blocks to outgrow `k` local blocks (`Paths.hs:427-470`); and (3) `NodeFollower` (`NodeFollower.java:908-925`) rolls back `chainDb` and `ledger` before verifying that `headerMonitor` can rewind to the rollback point.
  - **Impact**: On the single-peer path, an honest `k`-block rollback or `k`-block fork with a `k + 1` replacement suffix fails `HeaderMonitor.rollbackTo`, `SinglePeerValidationWindow.prepare`, or `SinglePeerForkReorg.retain` (`REJECTED_TOO_DEEP` / `REJECTED_STATE_UNAVAILABLE`), and on a live `RollBackward` mutates `chainDb` and `ledger` before throwing `ProtocolException`.
  - **Remediation**: In `HeaderMonitor.trimHistory` (`HeaderMonitor.java:1404-1408`), retain `maxHistory + 1` checkpoints (`while (history.size() > maxHistory + 1)`) and add `synchronized boolean canRollbackTo(LedgerPoint point)` returning `lastFoldedSlot <= point.slot() || hasCheckpoint(point)`; in `NodeFollower` (`NodeFollower.java:908-925`), check `headerMonitor == null || rollBackward.point().isOrigin() || headerMonitor.canRollbackTo(...)` before mutating `chainDb` and `ledger`; and in `SinglePeerForkReorg` (`SinglePeerForkReorg.java:182, 319, 333`), allow up to `chainDb.maxRollbackDepth() + 1` blocks in `branch` (`branch.size() > chainDb.maxRollbackDepth()`) and scale the default `maxRetainedBytes` by `(long) chainDb.maxRollbackDepth() + 1L`.
- [x] `N2C24-1` (**LOW** / `node-app`): `StakingQueryCodec.decodeCredentialSet` (`StakingQueryCodec.java:113-131`) reads each credential entry with `r.readArrayHeader()`, `long credType = r.readUInt()`, and `new Credential(credType == 1, hash)` without verifying that the credential tuple is a 2-element array or that `credType` is `0` (`KeyHashObj`) or `1` (`ScriptHashObj`), silently coercing any unknown constructor tag (`2`, `99`, etc.) into a key-hash credential (`Cardano/Ledger/Credential.hs:319-350`).
  - **Impact**: Malformed N2C `LocalStateQuery` credential-set filters (`GetFilteredDelegationsAndRewardAccounts`, `GetStakeDelegDeposits`, `GetFilteredVoteDelegatees`) carrying an invalid credential constructor tag or tuple length are silently reinterpreted as key-hash credential queries instead of being rejected.
  - **Remediation**: In `StakingQueryCodec.decodeCredentialSet` (`StakingQueryCodec.java:125-128`), require `r.readArrayHeader() == 2` and `Long.compareUnsigned(credType, 1L) <= 0`, throwing `IllegalArgumentException` otherwise.

---

## 23. Round 25 & Round 27 Findings (`codex` GPT-6-Astra Conformance & Defensive Security Passes — 2026-10-24)

- [x] `STO25-1` (**MEDIUM** / `node-app`): In `LocalServicesStage` (`LocalServicesStage.java:183-207`), `needsLedgerState` requires `snapshotStateBytes != null` (`boolean needsLedgerState = ... && snapshotStateBytes != null`). When a node starts from genesis (`snapshotStateBytes == null`) with `--history-retention <epochs>`, `floorLedger` is `null` and `HistoryRetention.startPruner` (`HistoryRetention.java:128-140, 179-184`) treats `floorLedger == null` as no-op and prunes the genesis prefix from `ChainDb` without writing a `settled-ledger` checkpoint. Meanwhile, `FromGenesisCertStateReplay.rebuildThrough` (`FromGenesisCertStateReplay.java:203-213`) starts from `chainDb.atNumberHeader(0)` (`blockNo <= 0 ? chainDb.next(null) : ...`) without verifying `cursor.get().blockNo() == 0 && chainDb.holdsGenesis()`, silently folding a front-pruned suffix directly onto an empty `CertState`.
  - **Impact**: On a snapshot-less node running with `--history-retention`, pruning removes the genesis prefix without a `settled-ledger` checkpoint, and subsequent restart or `FromGenesisCertStateReplay.rebuildThrough` silently folds the surviving suffix onto an empty genesis `CertState`.
  - **Remediation**: In `FromGenesisCertStateReplay.rebuildThrough` (`FromGenesisCertStateReplay.java:203-213`), when `cursor.isPresent() && (cursor.get().blockNo() != 0 || !chainDb.holdsGenesis())`, skip the unanchored from-genesis fold (`return 0;`, matching `FromGenesisEpochNonce.java:371-376`); in `HistoryRetention.pruneOnce` (`HistoryRetention.java:179-184`), add an explicit `boolean allowUnanchoredChainPrune` guard so when `floorLedger == null && !allowUnanchoredChainPrune` it logs and skips `chainDb.pruneUpTo(pruneTargetSlot)` unless no ledger checkpoint is required; and in `LocalServicesStage.java:183-207`, ensure `HistoryRetention.startPruner` does not prune the genesis prefix when `floorLedger == null` on a node that requires ledger state.
- [x] `DJK27-1` (**HIGH** / `ledger-conway`, `ledger-dijkstra`, & `node-app`): `LedgerValidator.totalRefScriptSizeInBlock` (`LedgerValidator.java:2965-2976`) only calls `tally.add(bt.tx(), bt.valid())` when `bt.decoded()` is `true`, skipping raw-represented transactions (`!bt.decoded()`). In `BlockValidator.blockTxRepresentations` (`BlockValidator.java:1837`), Dijkstra transactions (`txBodyHasDijkstraKeys`, `redeemersHaveGuardTag`, or `witnessSetHasPlutusV4`) take the `BlockTransaction.raw(...)` path (`bt.decoded() == false`), so their top-level and sub-transaction reference scripts are excluded from `totalRefScriptSizeInBlock` (`TxMaxRefInputsSizeTooBig`) and from `RefScriptFeeTally.totalBytes()` before the transaction in the block (`Cardano/Ledger/Dijkstra/UTxO.hs:93-127`, `Cardano/Ledger/Conway/Rules/Ledger.hs:255-261`).
  - **Impact**: In Dijkstra blocks, raw-represented transactions carrying body keys `23..27`, tag-6 guarding redeemers, or Plutus V4 witnesses are omitted from `totalRefScriptSizeInBlock`, undercharging reference-script tiered fees for subsequent transactions in the same block and bypassing `maxRefScriptSizePerBlock` (`204,800` bytes).
  - **Remediation**: Add an optional `ObjIntConsumer<LedgerValidator.BlockTransaction>` fallback on `LedgerValidator.RefScriptFeeTally` (invoked in `totalRefScriptSizeInBlock` when `!bt.decoded()`); add `DijkstraTransaction.addRefScriptSizeToTally(byte[] txBytes, boolean valid, LedgerValidator.RefScriptFeeTally tally, UtxoView liveUtxo)` in `ledger-dijkstra` to decode the `DijkstraTransaction` and accumulate unique reference scripts across its sub-transactions and top-level body (`Cardano/Ledger/Dijkstra/UTxO.hs:93-127`); and wire the callback in `BlockValidator`.
- [x] `HDR27-1` (**HIGH** / `ledger-conway` & `node-app`): `SnapshotLoader.decodePParamsArray` (`SnapshotLoader.java:258`) skips `maxBlockHeaderSize` at positional index 4 (`r.skipValue()`), `ProtocolParams` (`ProtocolParams.java:44-67`) has no `maxBlockHeaderSize` field, and neither `PeerHeaderValidator.verify` (`PeerHeaderValidator.java:590-650`) nor `HeaderMonitor.check` (`HeaderMonitor.java:795-830`) enforces upstream's `HeaderSizeTooLarge` envelope check (`ehvHeaderSize <= ccMaxBHSize`, `Ouroboros/Consensus/Shelley/Ledger/Block.hs:305`: `fromIntegral $ Strict.length $ bsSL $ shelleyHeaderRaw hdr`, `Cardano/Protocol/TPraos/Rules/Tickn.hs` / `EnvelopeChecks.hs:74-91`).
  - **Impact**: A peer can advertise a Praos header with valid VRF/KES signatures whose serialized header size exceeds `maxBlockHeaderSize` (`1,100` bytes on mainnet) — e.g. via oversized CBOR integer/indefinite encodings inside the signed header body — and Bean's header validation and `HeaderMonitor` accept it while upstream `cardano-node` rejects it at ChainSync header validation with `HeaderSizeTooLarge`.
  - **Remediation**: Add `int maxBlockHeaderSize` to `ProtocolParams` (`0` when unset/unconfigured, preserving backward-compatible constructors) and decode it at positional index 4 in `SnapshotLoader.decodePParamsArray` (`SnapshotLoader.java:258`) and governance parameter updates (`LedgerState.java` / `LedgerAccountingGovernanceState.java`); and in `PeerHeaderValidator.verify` (`PeerHeaderValidator.java:590-650`) and `HeaderMonitor.check` (`HeaderMonitor.java:795-830`), when `maxBlockHeaderSize > 0` and `headerBytes.length > maxBlockHeaderSize`, reject with `HEADER_SIZE_TOO_LARGE` (`HeaderSizeTooLarge`).
- [x] `N2C27-1` (**LOW** / `node-app`): `LocalStateQueryDispatcher` (`LocalStateQueryDispatcher.java:430-454, 473-595, 696-712, 1085-1094`) narrows unsigned CBOR tags (`r.readUInt()`) via `(int)` without unsigned bounds checks (`Long.compareUnsigned`), does not enforce exact outer/inner array lengths in `answer`, `blockQuery`, `queryIfCurrent`, `queryHardFork`, and `getCbor`, and does not require `!r.hasRemaining()` at the `answer(byte[])` boundary (`Ouroboros/Consensus/Cardano/Node.hs`, `Ouroboros/Consensus/HardFork/Combinator/Node/InitStorage.hs`).
  - **Impact**: Malformed N2C `LocalStateQuery` payloads with trailing CBOR items, wrong array arities, or 64-bit unsigned tags whose low 32 bits alias a valid query tag are accepted and dispatched instead of returning a fail-closed decode error.
  - **Remediation**: In `LocalStateQueryDispatcher`, add a `readBoundedTag(CborReader r)` helper rejecting `Long.compareUnsigned(raw, Integer.MAX_VALUE) > 0`; enforce exact array headers in `answer`, `blockQuery`, `queryIfCurrent` (rejecting trailing elements inside the inner query array), `queryHardFork`, and `getCbor`; and require `!r.hasRemaining()` at the end of `answer(byte[])` before returning a successful result.


---

## 24. Round 26, 28, 30, 31 & 32 Findings (`kimi` K3.1 Pro & `codex` GPT-6-Astra Conformance & Defensive Security Passes — 2026-10-24)

- [x] `LED26-1` (**HIGH** / `ledger-conway`): In `LedgerState.tickEpoch` (`LedgerState.java:4196-4231`), pool deposit refunds (`unclaimedPoolRefunds`) for retiring pools whose reward account is unregistered are accumulated into `unclaimedPoolRefunds`, which is only added to `treasury` inside `if (epochRewards != null)`. When `epochRewards == null` (`maxSupply == 0`), `unclaimedPoolRefunds` is silently dropped instead of being added to `treasury` (`Cardano/Ledger/Shelley/Rules/PoolReap.hs:120-169`).
  - **Impact**: On any ledger configuration or test/replay path where `epochRewards == null`, retiring a pool whose reward account was deregistered destroys its `500 ADA` pool deposit from total ledger supply instead of transferring it to `treasury`.
  - **Remediation**: In `LedgerState.tickEpoch`, ensure `if (unclaimedPoolRefunds > 0 && potsPresent)` credits `unclaimedPoolRefunds` to `treasury` even when `epochRewards == null`.
- [x] `GOV26-2` (**MEDIUM** / `ledger-conway`): In `RatifyState.isCommitteeAccepted` (`RatifyState.java:903-923`), when `active == 0` (all CC members are expired or resigned), the method checks `return num <= 0 && den == 1;` instead of accepting any zero threshold `num <= 0` (`0 % d` for any positive denominator `d`), diverging from upstream `committeeAcceptedRatio = 0` (`Cardano/Ledger/Conway/Rules/Ratify.hs:139-145`: `r >= threshold` where `0 >= 0 % d` is `True`).
  - **Impact**: If a protocol parameter or constitution update encodes a zero committee threshold with a non-unit denominator while the active committee size is zero, Bean fails to ratify the governance action.
  - **Remediation**: In `RatifyState.isCommitteeAccepted`, return `num <= 0` whenever `active == 0`.
- [x] `MEM26-1` (**MEDIUM** / `ledger-conway`): In `Mempool.revalidate()` (`Mempool.java:3783-3871`), when incremental delta revalidation (`!fullRebuild`) rejects a held transaction (`!(r instanceof Result.Accepted)`), it appends `entry.tx` to `evicted` (`evicted.add(entry.tx)`) without removing it from `txs` or calling `rebuildAfterEvict()`.
  - **Impact**: On incremental mempool revalidation (`!fullRebuild`), transactions that become invalid at the new slot/epoch remain in `txs` and keep their inputs locked in `spentOutputs` despite being reported in `evicted`.
  - **Remediation**: When `!evicted.isEmpty()` on the incremental branch of `Mempool.revalidate()`, remove every evicted tx from `txs` and call `rebuildAfterEvict()`.
- [x] `FOR26-1` (**MEDIUM** / `node-app`): In `BlockPacker.pack` (`BlockPacker.java:196-247`), `long nextMem = usedMem + candidate.exUnitsMem()`, `long nextSteps = usedSteps + candidate.exUnitsSteps()`, and `totalFees += candidate.fee()` use unchecked signed `long` addition.
  - **Impact**: A candidate transaction with near-`Long.MAX_VALUE` execution units or fee can wrap `nextMem`, `nextSteps`, or `totalFees` negative, bypassing `maxBlockExUnits*` checks during block packing.
  - **Remediation**: Use saturating non-negative `long` addition for `nextMem`, `nextSteps`, and `totalFees` in `BlockPacker.pack`.
- [x] `NET26-1` (**LOW** / `network-protocols`): `KeepAliveServer.serve(MuxChannel)` (`KeepAliveServer.java:53-68`) loops unboundedly while `KeepAliveValidation.MAX_ROUNDS` (`KeepAliveValidation.java:29`) is never enforced in `KeepAliveServer.serve`.
  - **Impact**: A remote peer can stream back-to-back `MsgKeepAlive` requests in a tight loop without tripping the configured per-session round cap (`KeepAliveValidation.MAX_ROUNDS`).
  - **Remediation**: Enforce `KeepAliveValidation.MAX_ROUNDS` in `KeepAliveServer.serve`, throwing `ProtocolException` once `rounds >= KeepAliveValidation.MAX_ROUNDS`.
- [x] `DJK28-1` (**HIGH** / `ledger-dijkstra`): `DijkstraTx.decodeSubTxBody` (`DijkstraTx.java:810-917`) omits CBOR map key `5` (`withdrawals`) on `SubTxBody` (`Cardano/Ledger/Dijkstra/TxBody.hs:185, 290, 381`), and `DijkstraLedgerValidator.java` omits sub-transaction withdrawals from sub-level validation and value conservation (`Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:257`, `Val.inject wdrls`).
  - **Impact**: Valid Dijkstra sub-transactions carrying key `5` (`withdrawals`) are rejected as having an unknown sub-tx body key or fail value conservation, and sub-level withdrawals are not validated or drained across levels.
  - **Remediation**: Add `withdrawals` (key `5`) to `DijkstraTx.SubTxBody` and `decodeSubTxBody`, project it onto each sub-transaction level's synthetic `Transaction`, and validate, conserve, and drain sub-transaction withdrawals in `DijkstraLedgerValidator.java`.
- [x] `CON28-1` (**HIGH** / `consensus`): `EpochSchedule.ByronToShelley` (`EpochSchedule.java:103-147`) lacks `shelleyStartEpoch` and computes `shelleyEpoch = shelleyStartSlot / byronEpochLength + (slot - shelleyStartSlot) / shelleyEpochLength` and `firstSlotOfEpoch` using `shelleyStartSlot / byronEpochLength`.
  - **Impact**: On any chain or devnet where `shelleyStartEpoch * byronEpochLength != shelleyStartSlot`, every Shelley+ slot maps to the wrong epoch and wrong epoch-start slot.
  - **Remediation**: Add `long shelleyStartEpoch` to `EpochSchedule.ByronToShelley` (with a backward-compatible 3-arg constructor delegating with `shelleyStartSlot / byronEpochLength`) and compute `epochOf` and `firstSlotOfEpoch` relative to `shelleyStartEpoch` and `shelleyStartSlot`.
- [x] `FOR28-1` (**HIGH** / `node-app`): `ForgeRetention.retain` (`ForgeRetention.java:103-453`) re-checks `PoolRegister` certificates at the forging slot, but never calls `validator.requirePoolRetirementEpoch(tx, forgeEpoch)` for `PoolRetire` certificates (`Cardano/Ledger/Shelley/Rules/Pool.hs:198-206`: `cEpoch < rEpoch && rEpoch <= cEpoch + eMax`).
  - **Impact**: A `PoolRetire` transaction admitted in epoch `E` with `retireEpoch == E + 1` becomes illegal in epoch `E + 1` (`cEpoch < rEpoch` fails) and causes a forged block to be rejected by peers if forged at an epoch boundary before `Mempool.revalidate()` evicts it.
  - **Remediation**: In `ForgeRetention.retain` (and `ProducerWiring`), arm `validator.setMaxPoolRetirementEpoch(maxPoolRetirementEpoch)` and invoke `validator.requirePoolRetirementEpoch(tx, forgeEpoch)` across top-level and sub-transaction levels when `forgeEpoch >= 0 && maxPoolRetirementEpoch > 0`.
- [x] `SNAP30-1` (**MEDIUM** / `ledger-conway`): `SnapshotLoader.walkToSnapshot` (`SnapshotLoader.java:98-112`) and `extractPoolVrfs` (`:178-193`) assume `mark` (`idx 0`), `set` (`idx 1`), and `go` (`idx 2`) inside `SnapShots` are bare 2-field or 3-field `SnapShot` arrays (`[stake, delegations, poolParams]`), whereas pinned `cardano-ledger` (`505fa722` `Cardano/Ledger/State/SnapShots.hs:414-536, 576-583`) wraps them in `MarkSnapShot` (arity 4), `SetSnapShot` (arity 2 where element 0 is the nested `SnapShot` array), and `GoSnapShot` (arity 1 where element 0 is the nested `SnapShot` array).
  - **Impact**: Loading a `NewEpochState` snapshot written by the pinned Leios `cardano-ledger` schema fails to unwrap `MarkSnapShot` / `SetSnapShot` / `GoSnapShot`, breaking stake and VRF extraction.
  - **Remediation**: In `SnapshotLoader.walkToSnapshot` and `extractPoolVrfs`, detect when element 0 of the outer snapshot entry is itself a nested CBOR array (`MarkSnapShot` / `SetSnapShot` / `GoSnapShot`) and unwrap the nested `SnapShot` array while preserving compatibility with bare `SnapShot` fixtures.
- [x] `LEI30-1` (**MEDIUM** / `node-app`): `LeiosParamsSchedule` (`LeiosParamsSchedule.java:39-142`) parses key 47 (`maxEndorserBlockExecutionUnits`) into `LeiosGenesisParams`, but never exposes `maxEbExUnitsMemFor(long epoch)` / `maxEbExUnitsStepsFor(long epoch)` or wires them into `LeiosProducerService` / `LeiosProducerNotifier.forgeFrom` (`Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:846-873`).
  - **Impact**: Endorser blocks forged by Bean enforce `leiosMaxEbBytes` (`maxEndorserBlockBodySize`) but ignore `maxEndorserBlockExecutionUnits`, allowing forged EBs to exceed the protocol's per-EB Plutus execution-unit cap.
  - **Remediation**: Expose `maxEbExUnitsMemFor(long epoch)` and `maxEbExUnitsStepsFor(long epoch)` on `LeiosParamsSchedule`, wire them through `ProductionStage` and `LeiosProducerService` into `LeiosProducerNotifier.forgeFrom`, and bound cumulative EB `exUnitsMem` and `exUnitsSteps` with saturating addition.
- [x] `SDH30-1` (**LOW** / `ledger-conway`): `ScriptIntegrity.isEmptyContainer(byte[] raw)` (`ScriptIntegrity.java:339-346`) checks only `raw.length == 1 && (b0 == 0x80 || b0 == 0xA0)` and `raw.length == 2 && ((b0 == 0x9F || b0 == 0xBF) && b1 == 0xFF)`, returning `false` for non-canonical definite-length empty arrays/maps (`0x98 0x00`..`0x9B 0x00..00`, `0xB8 0x00`..`0xBB 0x00..00`) on pre-Conway historical transactions (`Cardano/Ledger/Alonzo/Tx.hs:302-329`).
  - **Impact**: A pre-Conway transaction encoding an empty witness `plutus_data` or `redeemers` container with a non-minimal definite length header is treated as non-empty during `script_data_hash` computation.
  - **Remediation**: Update `ScriptIntegrity.isEmptyContainer(byte[] raw)` to recognize definite-length empty arrays (`major == 4`) and maps (`major == 5`) with `ai` in `24..27` whose length argument bytes are all zero.
- [x] `PLT31-1` (**HIGH** / `plutus-uplc`): `UplcFlatDecoder` tolerates trailing bytes after the first valid CBOR `Data` item in a Flat `con data` constant (matching `FlatViaSerialise` / `Codec.Serialise.deserialiseOrFail`, pinned by `Regression_ar2_25_con_data_constant_validation:289`), but `BuiltinCbor.encodeCborConstr` / `copyDataCbor` (`BuiltinCbor.java:284-290`), `encodeCborMap` (`:292-315`), and `encodeCborList` (`:317-335`) copy `dv.cbor().length` verbatim into constructed `Constr`, `Map`, and `List` CBOR buffers.
  - **Impact**: Trailing bytes in a decoded `con data` constant are spliced into constructed `Constr`, `Map`, or `List` `Data` values as extra CBOR items, altering `unConstrData` / `unMapData` / `unListData` / `serialiseData` / `equalsData` evaluation relative to upstream `plutus-core`.
  - **Remediation**: In `BuiltinCbor.java`, determine the first CBOR item's byte length via `skipCborValue` (`firstItemLength(dv.cbor())`) and copy only that slice in `copyDataCbor`, `encodeCborMap`, and `encodeCborList`.
- [x] `NONCE31-1` (**LOW** / `consensus`): `PraosNonceCheckpoint.writeTo(Path)` (`PraosNonceCheckpoint.java:158-178`) invokes `ch.write(ByteBuffer.wrap(payload))` and `ch.write(ByteBuffer.wrap(digest))` once each without looping until `buf.hasRemaining()` is false before `ch.force(true)` and `Files.move(..., ATOMIC_MOVE)`.
  - **Impact**: A partial `FileChannel.write` replaces a valid Praos nonce checkpoint with a truncated file that fails strict resume on next boot.
  - **Remediation**: Add a `writeFully(WritableByteChannel, ByteBuffer)` loop in `PraosNonceCheckpoint` that drains each buffer completely and throws `IOException` on non-positive progress before `force(true)` and `ATOMIC_MOVE`.
- [x] `N2C32-1` (**LOW** / `network-protocols` & `node-app`): `LocalTxMonitor.decodeRest` (`LocalTxMonitor.java:190-192`) captures the `HasTx` argument with `r.readRawItem()`, and `LocalTxMonitorServer.serve` (`LocalTxMonitorServer.java:91-94, 147-153`) indexes and queries `Set<ByteBuffer>` using raw serialized CBOR `GenTxId` bytes instead of normalizing decoded `(eraIndex, txId)` value identity (`Ouroboros/Network/Protocol/LocalTxMonitor/Codec.hs:135-137`, `Ouroboros/Consensus/HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:371-374`).
  - **Impact**: A local client querying `HasTx` with an upstream-accepted alternate CBOR encoding of a held `(eraIndex, txId)` receives a false-negative `ReplyHasTx(false)`.
  - **Remediation**: Add a default `normalizeTxId(byte[] rawTxIdCbor)` method on `LocalTxMonitorHandler` (used by `LocalTxMonitorServer` when indexing and querying `txIdIndex`) and override it in `MempoolTxMonitor` via `GenTx.normalizeGenTxId(byte[])` so equivalent CBOR encodings of `[eraIndex, txId32]` normalize to the canonical key while keeping distinct era indices separate and preserving generic opaque-payload fixtures.
- [x] `NDC-CONFORMANCE` (`ndc/conformance` `1358c7d26` merged in `90a4a9aeb` + 9 remaining NDC items `NDC-A14`, `NDC-C10`, `NDC-B15`, `NDC-C7`, `NDC-G4`, `NDC-L1`, `NDC-FIX4-LOG`, `NDC-C6`, `NDC-B14` remediated in `03e044abe`, `db30f31e8`, and `d9985cff9`).

---

## 25. Round 33, 34, 35, 36, 37, 38, 39 & 40 Findings (`codex` GPT-6-Astra Conformance & Defensive Security Passes — 2026-10-24)

- [x] `CRY33-1` (**LOW** / `crypto-ffi-sodium` & `consensus`): `SodiumBlsVote.foldG1` (`SodiumBlsVote.java:441-449`, backing `aggregateSignatures`) and `SodiumBlsVote.foldG2` (`:451-461`, backing `aggregatePublicKeys`) check input elements for the compressed infinity flag (`(el[0] & INFINITY_FLAG) != 0`), but do not check whether the final aggregated point `acc` after `blst_p1_add_or_double_affine` / `blst_p2_add_or_double_affine` is the point at infinity (`(acc[0] & INFINITY_FLAG) != 0`), diverging from upstream `cardano-crypto-class` `blsAggregate` (`Cardano/Crypto/DSIGN/BLS12381/Internal.hs:569-571, 584-586`: `isInf <- blsIsInf aggrPoint; return $ if isInf then Nothing else Just aggrPoint`). In addition, `LeiosVoteTally.certificate` (`LeiosVoteTally.java:692-693, 764-768`) does not check for `null` returned from `aggregateSignatures` when valid non-infinity individual signatures cancel to the identity point.
  - **Impact**: Non-infinity G1/G2 inputs that sum to the identity point `O` return a compressed infinity byte array instead of `null` (`Nothing`), and `LeiosVoteTally.certificate` would construct a certificate with a `null` or infinity `ebSignature` instead of returning `Optional.empty()`.
  - **Remediation**: In `SodiumBlsVote.foldG1` and `foldG2`, return `null` when `(acc[0] & INFINITY_FLAG) != 0` after the fold loop; and in both `LeiosVoteTally.certificate` overloads (`LeiosVoteTally.java:692-693, 764-768`), return `Optional.empty()` when `aggSig == null`.
- [x] `LED34-1` (**MEDIUM** / `ledger-conway`): `LedgerValidator.requireCertificateDeposits` (`LedgerValidator.java:5094-5185`) guards stake-registration deposit equality (`RegStaking`, `RegDeleg`) and deregistration refund equality (`UnRegStaking`) on `keyDeposit > 0` instead of `keyDeposit >= 0` (`Cardano/Ledger/Conway/Rules/Deleg.hs:166-226`, `RUL-52`, `RUL-53`, `RUL-61`).
  - **Impact**: If governance sets `ppKeyDeposit == 0` (`keyDeposit == 0`), `RegStaking` and `RegDeleg` certificates declaring a non-zero `coin` deposit and `UnRegStaking` certificates declaring a wrong refund bypass `DepositIncorrectDELEG` / `RefundIncorrectDELEG` when `certState == null`, or bypass the check when `keyDeposit == 0`.
  - **Remediation**: In `LedgerValidator.requireCertificateDeposits` (`LedgerValidator.java:5111, 5133, 5163`), enforce `RegStaking` and `RegDeleg` deposit equality whenever `keyDeposit > 0 || (keyDeposit == 0 && certState != null)` (so synthetic deposit-unaware test `ProtocolParams` with `certState == null` remain unaffected while governed `keyDeposit == 0` with `certState != null` enforces `c == 0`), and for `UnRegStaking` check `recorded.isPresent()` unconditionally even when `keyDeposit == 0` (using `keyDeposit > 0` only as the fallback when `certState == null`).
- [x] `N2C34-1` (**LOW** / `node-app`): `SnapshotNodeQueryState.decodeGovActionIdSet` (`SnapshotNodeQueryState.java:826-843`) narrows `govActionIx` via `int ix = (int) r.readUInt()` without validating that each `GovActionId` entry is a 2-element array, that `txId` is 32 bytes, or that `govActionIx` fits in `Word16` (`0..65535`, `Cardano/Ledger/Conway/Governance/Procedures.hs:160-185`).
  - **Impact**: Malformed N2C `GetProposals` queries carrying a `GovActionId` with a 64-bit `govActionIx` whose low 32 bits alias a small index (or wrong tuple arity / non-32-byte `txId`) match a live proposal instead of failing closed.
  - **Remediation**: In `SnapshotNodeQueryState.decodeGovActionIdSet`, require `r.readArrayHeader() == 2`, `txId.length == 32`, and `Long.compareUnsigned(rawIx, 0xFFFFL) <= 0`, throwing `IllegalArgumentException` otherwise.
- [x] `N2C34-2` (**LOW** / `network-protocols`): `NodeToClientHandshake.decodeResponse` (`NodeToClientHandshake.java:310-337`) narrows `tag` and `version` via `(int) r.readUInt()` and masks `version & ~VERSION_FLAG` without requiring that the N2C version bit (`VERSION_FLAG = 0x8000`) is set or that upper bits above `0xFFFF` are zero (`Ouroboros/Network/NodeToClient/Version.hs:77-111`).
  - **Impact**: A malformed N2C handshake response carrying an N2N version number (missing `0x8000`) or high 64-bit integer bits is accepted as a valid N2C `Accepted` response.
  - **Remediation**: In `NodeToClientHandshake.decodeResponse`, check `Long.compareUnsigned(tagRaw, 2L) <= 0` and require `(versionRaw & ~0xFFFFL) == 0L && (versionRaw & VERSION_FLAG) != 0L`, throwing `CborException` otherwise.
- [x] `CBOR35-1` (**MEDIUM** / `ledger-conway` & `ledger-dijkstra`): `ConwayOutputCodec.decodeValue` / `decodeSizedOutput` (`ConwayOutputCodec.java:464-487, 508-565`) accepts `[coin, {}]` (`82 <coin> a0`) with an empty outer `MultiAsset` map at PV 12 (`word64RatioTerms == true` in `ConwayTx.decodeBody0` / `decoderVersion >= TxEnvelope.DIJKSTRA_DECODER_VERSION`), whereas pinned `cardano-ledger` (`Cardano/Ledger/Mary/Value.hs:334-353`, `CBOR-35`) allows `[coin, {}]` at PV 9..11 and rejects it at PV 12+ with `"Empty Assets are not allowed"`.
  - **Impact**: Dijkstra / PV 12 transactions containing outputs with `[coin, {}]` are accepted by Bean's CBOR decoder while upstream `cardano-ledger` rejects them at deserialization.
  - **Remediation**: Thread `boolean allowEmptyMultiAssetTop` (`!word64RatioTerms`, i.e., `true` for Conway PV 9..11 and `false` for Dijkstra PV 12+) into `ConwayOutputCodec.decodeSizedOutputs` / `decodeSizedOutput` / `decodeValue` / `decodeMultiAsset`, and throw `CborException("Empty Assets are not allowed")` when `!allowEmptyMultiAssetTop && policies.isEmpty()`.
- [x] `CBOR35-2` (**MEDIUM** / `ledger-conway`): `ConwayOutputCodec.decodeMultiAsset` (`ConwayOutputCodec.java:508-565`) does not enforce upstream's `isMultiAssetSmallEnough` decoder check (`44L * totalAssets + 28L * policies.size() <= 65535L`, `Cardano/Ledger/Mary/Value.hs:341, 743-745`, `FEE-09` / `RUL-26`) on transaction output `Value`s.
  - **Impact**: An output `MultiAsset` exceeding the `Word16` representation bound (`repOverhead = 44 * numAssets + 28 * numPolicies > 65535`) is accepted at CBOR decoding instead of failing with `CborException` as upstream `decodeMultiAsset` requires.
  - **Remediation**: In `ConwayOutputCodec.decodeMultiAsset`, after constructing the non-zero policy/asset maps, compute `long repOverhead = 44L * totalAssetCount + 28L * policies.size()` and throw `CborException("MultiAsset is too large: " + repOverhead)` when `repOverhead > 65535L`.
- [x] `HDR35-1` (**MEDIUM** / `node-app`): `NodeFollower.checkHeaderThenAdopt` (`NodeFollower.java:1394-1411`) only captures and restores `HeaderMonitor.Snapshot` when `chainDb.tip().isEmpty()`. When `chainDb` is non-empty and `headerMonitor.check(header, null)` advances `HeaderMonitor` for a fresh header (`chainDb.get(header.headerHash()).isEmpty()`), a subsequent refusal or exception in `adopt.run()` leaves `HeaderMonitor` mutated at the rejected header's slot, epoch, VRF nonce, and KES counter.
  - **Impact**: On the single-peer follow path (`NodeFollower`), a block with a valid header whose body fails adoption on a non-empty chain poisons `HeaderMonitor`'s live state (`lastSlot`, `vrfNonce`, `kesCounters`).
  - **Remediation**: In `NodeFollower.checkHeaderThenAdopt`, capture `HeaderMonitor.Snapshot before = headerMonitor.snapshot()` whenever `headerMonitor != null && chainDb.get(header.headerHash()).isEmpty()`, and restore `headerMonitor.restore(before)` inside `try`/`finally` whenever `chainDb.get(header.headerHash()).isEmpty()` after `adopt.run()`.
- [x] `LEI35-1` (**LOW** / `node-app`): In `LeiosProducerService` (`LeiosProducerService.java:3443, 3851`), delayed EB closure checks in `MONITOR` mode pass the announcer's captured `LedgerHandle` (UTxO view) to `LeiosEbValidatingGate.check(eb, closure, announcerLedger)` (`LeiosEbValidatingGate.java:373-416`), which pairs the historical announcer UTxO with live tip `protocolParams.get()`, `certState`, `govState.get()`, and `rewardAccounts`.
  - **Impact**: If a certificate, governance action, or reward withdrawal lands between the announcing RB and the delayed EB closure check, `LeiosEbValidatingGate.check` evaluates the EB against a mixed announcer-UTxO + live-tip certificate/governance/rewards state, producing false monitor divergences.
  - **Remediation**: Extend `LeiosProducerService.LedgerHandle` (or `LeiosEbValidatingGate`) to optionally snapshot the announcer's `ProtocolParams`, `CertState`, `GovState`, and `RewardAccounts` alongside the UTxO view (falling back to live suppliers when not captured), and use those captured views inside `LeiosEbValidatingGate.check(eb, closure, announcerLedger)`.
- [x] `CBOR36-1` (**MEDIUM** / `ledger-conway`): `MaryValueEncoder.encodeMultiAsset` (`MaryValueEncoder.java:92-108`, used by `LedgerValidator.requireOutputSize` at `LedgerValidator.java:3199-3219` for `OutputTooBigUTxO`) always writes definite map headers (`w.writeMapHeader(policies.size())` and `w.writeMapHeader(assets.size())`), whereas `cardano-ledger`'s `EncCBOR` for `Map` (`Cardano/Ledger/Binary/Encoding/Encoder.hs:402-407, 432-443`: `encodeMapSkel ... | len > 23 = encodeMapIndef ...`, `CBOR-01`, `FEE-08`, `RUL-26`) uses indefinite-length map framing (`0xbf ... 0xff`, 2 overhead bytes) whenever a map has `> 23` entries (`>= 256` entries costs 3 bytes in definite form vs 2 bytes in indefinite form).
  - **Impact**: For an output `MultiAsset` with `>= 256` policies or `>= 256` assets under one policy right at the `maxValSize` boundary, `MaryValueEncoder` overcounts the serialized `Value` byte length by 1 byte per `>= 256`-entry map and falsely rejects a valid output with `OutputTooBigUTxO`.
  - **Remediation**: In `MaryValueEncoder.encodeMultiAsset`, write indefinite map framing (`w.writeIndefiniteMapStart()` ... `w.writeBreak()`) when `policies.size() > 23` or `assets.size() > 23`, and definite `w.writeMapHeader(...)` when `<= 23`.
- [x] `LED36-1` (**MEDIUM** / `ledger-conway` & `node-app`): `LedgerValidator.requireExUnits` (`LedgerValidator.java:3303-3308`) and `BlockValidator.declaredExUnitsExceedMax` (`BlockValidator.java:3274-3305`) skip `maxTxExUnits` checks when `maxTxExUnitsMem == 0` or `maxTxExUnitsSteps == 0` (`maxMem > 0 && ...`, `maxSteps > 0 && ...`), whereas upstream `ExUnitsTooBigUTxO` (`Cardano/Ledger/Alonzo/Rules/Utxo.hs:464-479`: `pointWiseExUnits (<=) totExUnits maxTxExUnits`) enforces `0` limits when governed `maxTxExUnits` has a `0` component.
  - **Impact**: If governance sets `maxTxExUnits` memory or steps to `0` to halt Plutus execution, transactions declaring positive execution units bypass `ExUnitsTooBigUTxO` in `LedgerValidator.requireExUnits` and `BlockValidator.declaredExUnitsExceedMax`.
  - **Remediation**: Add `boolean maxTxExUnitsPresent` (or `MAX_TX_EX_UNITS_UNSET = -1L` sentinel on the convenience constructors) on `ProtocolParams` so convenience test constructors without `maxTxExUnits` remain unset while full `ProtocolParams` decoded by `SnapshotLoader.decodePParamsArray` (`fieldCount > 30`) or constructed with explicit `maxTxExUnits` enforce `maxMem >= 0` and `maxSteps >= 0` (including `0`) in `LedgerValidator.requireExUnits` and `BlockValidator.declaredExUnitsExceedMax`.
- [x] `CON36-1` (**MEDIUM** / `consensus`): `MultiPeerSelection.bestPeer` and `strictBestCandidate` (`MultiPeerSelection.java:109-158, 308-318`) rank candidate tips against each other using `this.order` (which uses `RestrictedWindow(vrfTiebreakerMaxSlotDistance)` when Praos restricted VRF tiebreaking is configured), whereas upstream `ouroboros-consensus` (`Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs` / `ChainSel.hs:1114-1117, 1482-1524`) uses restricted VRF preference only when comparing a candidate against our current selection (`preferAnchoredCandidate bcfg curChain candFragment`) and ranks eligible candidates against each other using unrestricted `compareAnchoredFragments`.
  - **Impact**: When multiple peers advertise equal-height candidate tips at slots more than `vrfTiebreakerMaxSlotDistance` apart that both beat `ourTip`, `MultiPeerSelection` fails to rank them deterministically by VRF tiebreaker and becomes dependent on peer iteration order.
  - **Remediation**: In `MultiPeerSelection.bestPeer` and `strictBestCandidate`, first filter candidates that strictly beat `ourTip` using `this.order.preferCandidate(ourTip, cand.tip)`, and rank eligible candidates against each other using an unrestricted `ChainOrder` (`new ChainOrder(new VrfTiebreakerFlavor.Unrestricted())`) when comparing two candidates (`bestPeer == null` vs `cand`).
- [x] `GOV36-1` (**LOW** / `ledger-conway` & `node-app`): `LiveRatifyInputs.assemble` (`LiveRatifyInputs.java:156-184`), `FullNodeMain` (`FullNodeMain.java:1147-1160`), and `LedgerAccountingGovernanceState` (`LedgerAccountingGovernanceState.java:1165-1174, 1207-1237, 2073-2077`) recompute total SPO voting stake by summing `poolStake` values and adding `proposalDepositsForPool` (`D`) without preserving `StakeSnapshots`'s minimum-`1` base pool stake denominator (`Cardano/Ledger/BaseTypes.hs` / `Stake.hs:156-160`, `DRepPulser.hs:221-228`), yielding `totalPoolStake = D` instead of `D + 1` when all pools have `0` base active stake and proposal deposits `D > 0` exist.
  - **Impact**: On a devnet or bootstrap epoch where base pool active stake is `0` and governance proposal deposits `D > 0` are delegated to a pool, `totalPoolStake` is `D` instead of `D + 1`, allowing a single deposit-backed pool to reach `100%` (`D / D`) instead of `D / (D + 1)`.
  - **Remediation**: When summing base pool stake before adding `proposalDepositsForPool` in `LiveRatifyInputs.assemble`, `FullNodeMain`, and `LedgerAccountingGovernanceState`, preserve the minimum base pool total of `1L` (`Math.max(1L, basePoolTotal) + proposalDepositsTotal`) whenever `basePoolTotal == 0 && proposalDepositsTotal > 0` (matching `StakeSnapshots`'s minimum-`1` base denominator).
- [x] `MTH37-1` (**MEDIUM** / `node-app`): `ImmutableBlock.fromStored` (`ImmutableBlock.java:80-82, 111-160`) and `ImmutableFileReconstructor` (`ImmutableFileReconstructor.java:119-153`) retain non-minimal outer HFC `[eraIdx, eraBlock]` envelopes received from the wire instead of canonicalizing Shelley+ blocks (`!isEbb`, outer 2-element array with `2 <= eraIdx <= 23`) to the canonical 2-byte `[0x82, (byte) eraIdx]` prefix followed by `eraBlock` (`Ouroboros/Consensus/Cardano/Node.hs:150-196, 255-263`).
  - **Impact**: If a peer serves a block whose outer HFC 2-element envelope uses a non-minimal array header (`0x98 0x02` or `0x9f ... 0xff`) or non-minimal `eraIdx` integer encoding (`0x18 0x07`), the inner `eraBlock` hash still validates, but `ImmutableFileReconstructor` writes the non-canonical outer wrapper into reconstructed `.chunk` files, diverging from upstream `cardano-node` Mithril chunk digests.
  - **Remediation**: In `ImmutableBlock.fromStored` (or a canonicalization helper invoked by `ImmutableBlock.fromStored`), when `!isEbb` and the outer CBOR envelope is a 2-element array with `2 <= eraIdx <= 23` whose prefix before `eraBlock` is not already `[0x82, (byte) eraIdx]` (or has trailing break byte `0xff` from an indefinite outer array), reconstruct `bytes` as `[0x82, (byte) eraIdx] + eraBlockSlice`.
- [x] `PLT37-1` (**LOW** / `ledger-conway`): `ConwayTx.decodeCertificates` (`ConwayTx.java:1394-1413`) skips pre-Conway `genesis_key_delegation` (tag 5) and `move_instantaneous_rewards` (tag 6) without adding `Cert` entries, and `ScriptContextBuilder` (`ScriptContextBuilder.java:685-690, 732-765, 1526-1531`) therefore omits `DCertGenesis` (`Constr 5 []`) and `DCertMir` (`Constr 6 []`) from Plutus V1/V2 `txInfoDCert` and shifts subsequent `Certifying` script purpose positions (`Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:359-366, 423-432`).
  - **Impact**: On historical Alonzo/Babbage transactions containing a tag-5 `GenesisDelegCert` or tag-6 `MIRCert` alongside Plutus V1/V2 scripts, `txInfoDCert` omits the certificate and shifts subsequent certificate indices.
  - **Remediation**: Add `Cert.GenesisDelegCert` and `Cert.MirCert` records to `Cert`, emit them in `ConwayTx.decodeCertificates` for tags 5 and 6 instead of skipping them, and encode them as `Constr(5, List.of())` and `Constr(6, List.of())` in `ScriptContextBuilder` Plutus V1/V2 `encodeDCert`.
- [x] `PLT37-2` (**LOW** / `ledger-conway`): `ScriptPurposePlan.scriptNeeds` (`ScriptPurposePlan.java:405-418, 807-813`) assigns fresh `CERT` redeemer indices to duplicate historical (Alonzo/Babbage, `protocolMajor > 0 && protocolMajor < 9`) certificates instead of reusing the first equal certificate's index as `Map.fromList` on `zip [0..] certs` does in upstream `shelleyRedeemerPointer` (`Cardano/Ledger/Alonzo/UTxO.hs:324-361`).
  - **Impact**: On a historical Alonzo/Babbage transaction (`protocolMajor < 9`) containing two identical script-witnessed certificates, `ScriptPurposePlan` expects redeemer pointer `(CERT, secondIndex)` instead of reusing `(CERT, firstIndex)`.
  - **Remediation**: In `ScriptPurposePlan.scriptNeeds` (`ScriptPurposePlan.java:405-418`), when `protocolMajor > 0 && protocolMajor < 9`, resolve the certificate's redeemer index as the index of the first structurally equal certificate in `tx.certificates()` (using a deep equality helper that compares `Cert.Delegatee` `byte[] poolId` via `Arrays.equals`).
- [x] `SNAP38-1` (**MEDIUM** / `ledger-conway`): `SnapshotLoader.readStakePoolStateParams`, `readStakePoolDeposit`, `stakePoolStateMetadata`, `stakePoolStateRelays`, and `stakePoolStateRawWire` (`SnapshotLoader.java:1302-1312, 1352-1362, 1406-1417, 1664-1700, 1759-1774`) assume `StakePoolState` (`PState.psStakePools`) rows have 10 fields (`[vrf, pledge, cost, margin, rewardAccount, owners, relays, metadata, deposit, futureOwners]`), omitting the 11th field `spsBlsKey` (`StrictMaybe BlsKeyState`, encoded as `[]` or `[blsKeyState]`, major type 4) at index 1 after `spsVrf` in pinned `cardano-ledger` (`505fa722` `Cardano/Ledger/State/StakePool.hs:162-184, 220-267`).
  - **Impact**: Loading `PState.psStakePools` from a `NewEpochState` snapshot written by the pinned 11-field `StakePoolState` encoder fails with a CBOR type mismatch when reading `pledge` (`readUInt`) at index 1 because index 1 is `StrictMaybe BlsKeyState` (CBOR array).
  - **Remediation**: In `SnapshotLoader.readStakePoolStateParams`, `readStakePoolDeposit`, `stakePoolStateMetadata`, `stakePoolStateRelays`, and `stakePoolStateRawWire`, when `fields >= 11` (or `r.peekMajorType() == 4` immediately after `spsVrf`), read/skip the `StrictMaybe BlsKeyState` slot (`readSnapshotBlsKeySlot(r)` / `r.skipValue()`) before reading `pledge`, `cost`, `margin`, `rewardAccount`, `owners`, `relays`, `metadata`, and `deposit`, while preserving compatibility with 10-field Conway `StakePoolState` rows.
- [x] `STO38-1` (**LOW** / `node-diagnostics`): `PulserFreezeSidecarStore.write` (`PulserFreezeSidecarStore.java:175-185`) invokes `ch.write(ByteBuffer.wrap(framed))` once without looping until the `ByteBuffer` is completely drained and without deleting the temporary file if `write`, `force`, or `move` fails.
  - **Impact**: A short `FileChannel.write` writes a truncated pulser-freeze sidecar with a mismatched CRC32 that fails to load on restart, and a failed write leaves an orphan `.tmp` file in the sidecar directory.
  - **Remediation**: In `PulserFreezeSidecarStore.write`, loop `ch.write(buf)` until `!buf.hasRemaining()` (throwing `IOException` on `<= 0` bytes written) and delete `tmp` in a `catch` / `finally` block if the move did not succeed.
- [x] `CBOR39-1` (**LOW** / `ledger-conway`): `HardForkApplyTxErrCodec.encodeLedgerFailure` (`HardForkApplyTxErrCodec.java:1507-1510`) and `decodeDelegFailure` (`:2011-2017`) encode and decode Conway `DelegDepositMismatch` (`DepositIncorrectDELEG`, constructor tag 7) as flattened 3-element `[7, provided, expected]` instead of nested 2-element `[7, [provided, expected]]` (`Mismatch Word64`, `Cardano/Ledger/Conway/Rules/Deleg.hs:143-157`).
  - **Impact**: Conway `DelegDepositMismatch` local-tx-submission error CBOR differs from upstream `cardano-ledger`'s `[7, [supplied, expected]]` encoding, and `decodeDelegFailure` rejects upstream's 2-element `[7, [supplied, expected]]` encoding.
  - **Remediation**: In `HardForkApplyTxErrCodec.encodeLedgerFailure`, encode `DelegDepositMismatch` as `[7, [provided, expected]]` via `writeMismatch(w, d.provided(), d.expected())`, and in `decodeDelegFailure` accept both `delegLen == 2` (`readMismatch(r)`) and `delegLen == 3` (`[7, provided, expected]`).
- [x] `CBOR39-2` (**LOW** / `ledger-conway`): `HardForkApplyTxErrCodec.readConwayContextError` / `readTxInSet` (`HardForkApplyTxErrCodec.java:966-994`) unconditionally calls `r.readTag()` (`258`), rejecting untagged `NonEmpty` CBOR lists (`major == 4`) produced by upstream `cardano-ledger` (`Cardano/Ledger/Conway/TxInfo.hs:197, 268-287`) for `ReferenceInputsNotDisjointFromInputs` (tag 15).
  - **Impact**: Decoding an upstream `ConwayContextError` `ReferenceInputsNotDisjointFromInputs` payload encoded as an untagged `NonEmpty TxIn` array throws `CborException` in `HardForkApplyTxErrCodec.readTxInSet`.
  - **Remediation**: In `HardForkApplyTxErrCodec.readTxInSet` (`HardForkApplyTxErrCodec.java:980-994`), accept both `r.peekMajorType() == 6` (consuming the set tag via `r.readTag()`) and `r.peekMajorType() == 4` (untagged `NonEmpty` list), while keeping `writeTxInSet` and `DijkstraPhase2.encodeConwayContextError` emitting tag `258` so existing regression tests (`Regression_plt8_1_v3_ref_inputs_disjoint`) remain unchanged.
- [x] `CON39-1` (**LOW** / `consensus`): `LedgerStateTracker.historyPinStale` (`LedgerStateTracker.java:1819-1832`) calls `ledgerState.journalRetains(point)` and `ledgerState.journalRetainsExactly(point)` (which iterate `LedgerState.history` `ArrayDeque`) without acquiring `synchronized (this)` on `LedgerStateTracker`, racing with `onBlockAdopted` and `onRollback` on the follower thread.
  - **Impact**: Concurrent evaluation of the `historyPinStale` supplier on the monitor worker while `onBlockAdopted` or `onRollback` mutates `LedgerState.history` can throw `ConcurrentModificationException` or read torn `ArrayDeque` state.
  - **Remediation**: Synchronize the lambda body in `LedgerStateTracker.historyPinStale` on `LedgerStateTracker.this` (`synchronized (this) { ... }`).
- [x] `LED40-1` (**MEDIUM** / `ledger-conway`, `ledger-dijkstra`, & `node-app`): `ProtocolParams` (`ProtocolParams.java:43-68, 512-514, 814-820, 878-887`) hardcodes `REF_SCRIPT_COST_STRIDE = 25_600` and `REF_SCRIPT_COST_MULTIPLIER = Ratio.of(6, 5)` and `SnapshotLoader.decodePParamsArray` (`SnapshotLoader.java:324-359`) stops reading Dijkstra `PParams` at index 32 (`maxRefScriptSizePerTx`), discarding governed Dijkstra `refScriptCostStride` (index 33, update key 36) and `refScriptCostMultiplier` (index 34, update key 37) (`Cardano/Ledger/Dijkstra/PParams.hs:826-850, 1196-1197`, `Conway/Tx.hs:114-147`).
  - **Impact**: If a Dijkstra parameter update or snapshot configures non-default `refScriptCostStride` or `refScriptCostMultiplier`, Bean continues pricing reference-script fee tiers using Conway's fixed `25,600` / `1.2` constants, diverging on `FeeTooSmallUTxO`.
  - **Remediation**: Add `long refScriptCostStride` and `Ratio refScriptCostMultiplier` to `ProtocolParams` (defaulting to `REF_SCRIPT_COST_STRIDE` and `REF_SCRIPT_COST_MULTIPLIER` in all existing constructors and when `<= 0` / `null`), decode positional indices 33 (`r.readUInt()`) and 34 (`readBoundedRatio(r)`) in `SnapshotLoader.decodePParamsArray` when `fieldCount > 34`, and use the instance's effective stride and multiplier in `ProtocolParams.minFeeExact`.
- [x] `STO40-1` (**LOW** / `node-app`): `ChainDbChainReader.findIntersect(List<Point>)` (`ChainDbChainReader.java:99-107`) maps offered non-origin `Point`s to `Point::hash`, discarding `Point::slotNo`, and reconstructs the returned `Point` from the stored block's header (`Ouroboros/Consensus/Storage/ChainDB/Impl/Follower.hs:444-525`, `Ouroboros/Network/AnchoredFragment.hs:452-466`).
  - **Impact**: If a peer offers a `Point(wrongSlot, knownHash)` alongside a valid fallback `Point`, `ChainDbChainReader.findIntersect` matches `knownHash` despite the wrong slot and returns `Point(actualSlot, knownHash)` (a point never offered by the client) instead of rejecting the mismatched slot and falling back to a valid offered point.
  - **Remediation**: In `ChainDbChainReader.findIntersect`, filter non-origin candidate points `p` using `chainDb.extensionParent(p.hash()).filter(e -> e.slotNo() == p.slotNo()).isPresent()` so only points whose `(slotNo, hash)` both match our chain are eligible, and construct the returned `Point` from `extensionParent` (`Point.at(e.slotNo(), e.hash())`).

---

## 26. Round 41–47 (`codex` GPT-6-Astra) & Round 29–30 Findings (`sec21` — 2026-10-24)

- [x] `PLT41-1` (**LOW** / `ledger-conway`, `cbor`, `plutus-uplc`): `ScriptWellFormedness.isWellFormed` (`ScriptWellFormedness.java:240-253`) and `TxAuxDataGrammar.scriptRefPayload` (`TxAuxDataGrammar.java:333-352`) accept `PlutusV3` reference scripts on historical Babbage blocks (`protocolMajor` 7 or 8) without checking `ledgerLanguageIntroducedIn` (`changPV = 9`, `PlutusLedgerApi/Common/SerialisedScript.hs:256-259`), treating `PlcVersionUnavailableException` (`Phase2DecodeFailure`) as well-formed (`true`).
  - **Impact**: Historical Babbage transactions (`protocolMajor` 7 or 8) embedding a `PlutusV3` `script_ref` with UPLC version `1.1.0` pass Phase-1 well-formedness instead of failing with `MalformedScriptWitnesses`.
  - **Remediation**: Reject `PlutusV3` reference scripts at `protocolMajor < 9` (`decoderVersion == TxEnvelope.BABBAGE_DECODER_VERSION`) in `TxAuxDataGrammar.scriptRefPayload` and `ScriptWellFormedness.isWellFormed`.
- [x] `MEM42-1` (**MEDIUM** / `ledger-conway`): `Mempool.resolves` (`Mempool.java:5591-5598`) in `admitWithEviction` (`Mempool.java:3735-3746`) checks only `externalReadInputs(tx)` instead of `adoptionInputs(tx)` (`Mempool.java:7939-7952`), omitting `collateral.inputs()`.
  - **Impact**: During replacement admission (`admitWithEviction`), a candidate transaction whose collateral input spends an output created by a mempool transaction being evicted by the replacement is not rejected by `resolves(tx, evictedSet)`.
  - **Remediation**: In `Mempool.resolves`, check `adoptionInputs(tx)` (or both `externalReadInputs(tx)` and `tx.collateral().inputs()`) against `evicted` and `utxo`.
- [x] `STO43-1` (**MEDIUM** / `storage`): `ImmutableDb.forceDirectory` (`ImmutableDb.java:1590-1596`) wraps both `FileChannel.open(directory, StandardOpenOption.READ)` and `channel.force(true)` in a single `catch (IOException | RuntimeException unsupported)`, silently swallowing operational `fsync` failures after a successful directory channel open.
  - **Impact**: If the platform supports opening directory channels and `channel.force(true)` fails due to an operational I/O error (`EIO`, `ENOSPC`), `forceDirectory` silently swallows the failure instead of propagating `UncheckedIOException`.
  - **Remediation**: Catch `IOException | RuntimeException` only around `FileChannel.open(directory, StandardOpenOption.READ)` (returning when opening a directory channel is unsupported), and propagate `IOException` from `channel.force(true)` as `UncheckedIOException`.
- [x] `NET43-1` (**LOW** / `node-app`, `node-diffusion`): `MultiPeerFollower.serveWhileConnected` (`MultiPeerFollower.java:4071-4119`) discards `ChainSyncPipeline` state on hot-to-warm demotion without draining in-flight `MsgRequestNext` responses before re-promotion invokes `openFragment`.
  - **Impact**: If a hot peer with pipelined `MsgRequestNext` messages in flight is demoted to warm and later re-promoted to hot on the same `Mux`, stale `MsgRollForward`/`MsgRollBackward` replies arrive when `openFragment`'s `findIntersect` expects `MsgIntersectFound`/`MsgIntersectNotFound`.
  - **Remediation**: Drain `pipeline.inFlight()` pending `ChainSync` replies on the channel before returning from `serveWhileConnected` on hot-to-warm demotion (or close the peer mux if draining fails).
- [x] `CBOR44-1` (**MEDIUM** / `ledger-conway`, `node-app`): `StockShapes.GOV_ACTION`, `PROPOSAL_PROCEDURE`, and `GOV_ACTION_STATE` (`StockShapes.java:144-195`) hardcode `PPARAMS_UPDATE` (tags `0..48`) instead of generation-aware `pparamsUpdate(generation)` (tags `49..56` on W42, `StockShapes.java:277-298`).
  - **Impact**: On W42, `Governance.proposalCanonicalKey` (`Governance.java:445-461`) fails to normalize parameter-update proposals carrying Leios tags `49..56` (falling back to raw wire bytes), and `StakingQueryCodec.rebuildGovActionState` (`StakingQueryCodec.java:759-775`) throws `IllegalArgumentException` during `GetProposals`.
  - **Remediation**: Add generation-aware `StockShapes.govAction(LeiosPrototype)`, `proposalProcedure(LeiosPrototype)`, and `govActionState(LeiosPrototype)` (or include tags `49..56` in `PPARAMS_UPDATE` when W42 is active) and use them in `Governance.proposalCanonicalKey` and `StakingQueryCodec.rebuildGovActionState`.
- [x] `CBOR44-2` (**MEDIUM** / `cbor`, `ledger-conway`): `ConwayOutputCodec.decodeOutput` (`ConwayOutputCodec.java:365-409`) and `TxPartGrammar` (`TxPartGrammar.java:604-632`) omit duplicate field-key rejection on post-Alonzo map-form `TxOut` (`{0: addr, 1: val, 2?: datum, 3?: script_ref}`), whereas `Cardano/Ledger/Babbage/TxOut.hs:618-628` (`decodeRecordNamed` / `RecD`) rejects duplicate keys (`Decoder.hs:1267-1276`, `Coders.hs:552-571`).
  - **Impact**: A post-Alonzo map-form `TxOut` containing duplicate keys (`0`, `1`, `2`, or `3`) is accepted by Bean's CBOR decoder with silent last-wins overwrite instead of failing with `CborException`.
  - **Remediation**: Track a bitmask of seen keys (`0..3`) in `ConwayOutputCodec.decodeOutput` and `TxPartGrammar.postAlonzoTxOut` and throw `CborException` / `Malformed` on any duplicate key.
- [x] `LEI44-1` (**MEDIUM** / `node-app`): `LeiosProducerNotifier.prepare` (`LeiosProducerNotifier.java:225-252`) skips individual overflow candidates (reserved or over `maxEbExUnits`) without cascading the skip to dependent candidates in the same overflow list that spend, reference, or collateral-consume outputs of the skipped producer.
  - **Impact**: If an overflow transaction is skipped because it is reserved by an in-flight RB or exceeds the remaining `maxEbExUnits` budget, a child transaction later in `overflow` that spends or references the skipped parent's outputs can still be included in the forged EB, producing an invalid EB closure.
  - **Remediation**: In `LeiosProducerNotifier.prepare`, track the `txId`s of skipped overflow candidates and also skip any subsequent candidate in `overflow` that spends, references, or collateral-consumes an output of a skipped `txId`.
- [x] `STO44-1` (**MEDIUM** / `storage`): `EbTxStore.pruneWhere` (`EbTxStore.java:576-591`) leaves the old unlinked `FileChannel` open and authoritative in `snapshot` if an `IOException` occurs after `Files.move(staging, dataFile, ...)` but before `snapshot = rewritten`, stranding subsequent `put(...)` writes on the unlinked inode.
  - **Impact**: If `FileChannel.open(dataFile, ...)` or `oldChannel.close()` throws after `Files.move(staging, dataFile)` has already replaced `dataFile` on disk, `snapshot` still holds `oldChannel` (now pointing to the unlinked old file), so later `put(...)` calls write to an unlinked file and are lost on restart.
  - **Remediation**: Open the new `FileChannel` on `dataFile` (or install `snapshot = new State(rewrittenChannel, kept)` immediately after `Files.move` before closing `oldChannel` in `finally`), and if re-opening `dataFile` after `Files.move` fails, mark the channel unusable rather than leaving the unlinked `oldChannel` active.
- [x] `SNAP29-1` (**HIGH** / `ledger-conway`): `SnapshotLoader.loadPoolDistr` (`SnapshotLoader.java:800-819`) unconditionally calls `r.readArrayHeader()` at `NewEpochState[5]`, throwing `CborException` on pinned `cardano-ledger-505fa722` 6-field `NewEpochState` snapshots where `NES[5]` is `stashedAVVMAddresses = ()` (CBOR `null`, major type 7) and `PoolDistr` is derived from `SetSnapShot` (`Cardano/Ledger/State/SnapShots.hs:501-505`).
  - **Impact**: Booting from or loading a 6-field `NewEpochState` snapshot written by pinned `cardano-ledger-505fa722` (where `NES[5]` is `null`) crashes in `SnapshotLoader.loadPoolDistr`.
  - **Remediation**: In `SnapshotLoader.loadPoolDistr`, when `r.peekMajorType() == 7` (CBOR `null`) at `NES[5]`, fall back to deriving the `PoolDistribution` from `SetSnapShot` (index 1) via `StakeSnapshot set = loadStakeSnapshot(stateBytes, 1); return StakeSnapshots.distributionOf(set, set.poolVrfs() != null ? Map.of() : loadStakePoolVrfKeys(stateBytes));`.
- [x] `LED29-2` (**MEDIUM** / `ledger-conway`): `LedgerAccountingProvider.applyBlock` (`LedgerAccountingProvider.java:702`) calls the 1-arg `ledger.tickEpoch(rewards)` without the block's era (`blockEra`), causing `LedgerState.tickEpoch` (`LedgerState.java:3667-3675`) to select `dijkstraEpochRule = true` whenever `leiosPrototype().atLeast(W36)` even on Conway/pre-Dijkstra blocks (`!"DIJKSTRA".equals(blockEra)`), running `POOLREAP` and expired-proposal deposit returns *before* `SNAP` instead of after `SNAP` (`Cardano/Ledger/Conway/Rules/Epoch.hs:289-376`, `WS92` in `LedgerStateTracker.java:1289-1306`).
  - **Impact**: When `LeiosPrototype` is armed at `W36+` while replaying or applying a Conway epoch-boundary block through `LedgerAccountingProvider.applyBlock`, `tickEpoch` applies the Dijkstra epoch ordering instead of the Conway epoch ordering, diverging on `mark` stake snapshot and pool retirement timing.
  - **Remediation**: In `LedgerAccountingProvider.applyBlock` (`LedgerAccountingProvider.java:702`), pass `ledger.leiosPrototype().atLeast(LeiosPrototype.W36) && "DIJKSTRA".equals(blockEra)` to `ledger.tickEpoch(rewards, Map.of(), List.of(), ledger.leiosPrototype().atLeast(LeiosPrototype.W36) && "DIJKSTRA".equals(blockEra))`.
- [x] `NET29-1` (**MEDIUM** / `network-protocols`, `node-app`): `TxSubmission2Client.serve` (`TxSubmission2Client.java:371-388`) stops adding transaction bodies to `MsgReplyTxs` once `MAX_REPLY_BYTES` (512 KiB) is exceeded, while the consumer (`TxSubmission2Server` / `ouroboros-network` Inbound) treats requested IDs omitted from `MsgReplyTxs` as dropped by the provider and acknowledges the entire batch on the next `MsgRequestTxIds`, and `MempoolTxProvider` (`MempoolTxProvider.java:223-242, 270`) leaves the omitted IDs in `announced` with `fullyServedVersion = version` so they are never re-announced to that peer.
  - **Impact**: When a peer requests a batch of transaction bodies whose total size exceeds `MAX_REPLY_BYTES` (512 KiB), the trailing transactions omitted from `MsgReplyTxs` are permanently suppressed for that peer and never re-announced.
  - **Remediation**: Add `default void unannounce(byte[] txId) {}` on `TxProvider`, implement it in `MempoolTxProvider` (`announced.remove(new TxKey(txId)); cursorUsable = false; fullyServedVersion = -1;`), and in `TxSubmission2Client.serve`, when `bytes > MAX_REPLY_BYTES` stops at index `i`, call `provider.unannounce(request.txIds().get(j))` for `j = i .. request.txIds().size() - 1` and rewind `cursor = Math.max(0, cursor - (request.txIds().size() - i))`.
- [x] `MEM29-1` (**LOW** / `ledger-conway`): `Mempool.reAdmitDrainedAbove` (`Mempool.java:6328-6342`) re-admits drained transactions from `drainedAtTip` on rollback subject only to `bytes + tx.size() > maxBytes`, bypassing `maxTxCount` (`maxTxCount > 0 && accepted.size() >= maxTxCount`).
  - **Impact**: A chain rollback can re-admit transactions from `drainedAtTip` past the configured `maxTxCount` limit.
  - **Remediation**: In `Mempool.reAdmitDrainedAbove` (`Mempool.java:6329`), check `if (bytes + tx.size() > maxBytes || (maxTxCount > 0 && accepted.size() >= maxTxCount)) { continue; }`.
- [x] `NET29-2` (**LOW** / `network-protocols`): `TxSubmission2.decode` (`TxSubmission2.java:160-163`) narrows the 64-bit unsigned message tag via `(int) r.readUInt()` without a tag bound check (`Long.compareUnsigned(tagRaw, 6L) > 0`), and `TxSubmission2.readWord16` (`TxSubmission2.java:255-261`) checks `v > 0xFFFF` with signed comparison (`v >= 2^63` is negative as a signed `long` and bypasses `v > 0xFFFF`, narrowing to `int`) instead of `Long.compareUnsigned(v, 0xFFFFL) > 0` (`Ouroboros/Network/Protocol/TxSubmission2/Codec.hs:391-413`).
  - **Impact**: A malformed `TxSubmission2` message carrying a 64-bit tag whose low 32 bits alias `0..6` or a `Word16` `ack`/`req` count in `[2^63, 2^64-1]` whose low 32 bits are `<= 65535` is accepted instead of failing CBOR decoding.
  - **Remediation**: In `TxSubmission2.decode`, read `long tagRaw = r.readUInt()` and reject `Long.compareUnsigned(tagRaw, 6L) > 0` before narrowing to `int`; and in `TxSubmission2.readWord16`, check `Long.compareUnsigned(v, 0xFFFFL) > 0`.
- [x] `CBOR29-1` (**HIGH** / `cbor`, `ledger-conway`): `TxPartGrammar.auxiliaryData` (`TxPartGrammar.java:1121-1131`), `ConwayTx.requireValidAuxMap` (`ConwayTx.java:311-340`), and `LedgerValidator.requireAuxiliaryDataKeys` (`LedgerValidator.java:2414-2442`) skip tag-259 auxiliary-data Plutus script entries (keys `2..5`) via `typed()` / `skipValue()` instead of requiring a list of byte strings (`[PlutusBinary]`, `Cardano/Ledger/Alonzo/TxAuxData.hs:277-321`) as `TxAuxDataGrammar.plutusScripts` (`TxAuxDataGrammar.java:285-291`) does on standalone envelopes.
  - **Impact**: A transaction whose tag-259 auxiliary data map has non-array or non-bytestring values under Plutus script keys `2..5` (e.g., `{2: 42}`) is accepted by `TxEnvelope.read`, `ConwayTx.decode`, and `LedgerValidator.validate`, whereas upstream `cardano-ledger` rejects it during CBOR deserialization.
  - **Remediation**: Make `TxAuxDataGrammar.plutusScripts(CborReader r, int version)` package-visible and invoke it for `key >= 2 && key <= 5` in `TxPartGrammar.auxiliaryData` (when `!any()`), and validate a list of byte strings for `key >= 2 && key <= 5` in `ConwayTx.requireValidAuxMap` and `LedgerValidator.requireAuxiliaryDataKeys`.
- [x] `PLT47-1` (**LOW** / `plutus-uplc`): `CostModel.charge` (`CostModel.java:281-285`) adds `delta` to the saturated running `budget` (`budget = budget.add(delta)`) and only throws `BudgetExhausted` when `budget.cpu() > ceiling.cpu() || budget.memory() > ceiling.memory()`. When `ceiling.cpu() == Long.MAX_VALUE` or `ceiling.memory() == Long.MAX_VALUE`, positive cumulative overflow saturates `budget` at `Long.MAX_VALUE`, which is never strictly greater than `Long.MAX_VALUE`, whereas upstream Plutus restricting mode (`UntypedPlutusCore/Evaluation/Machine/Cek/ExBudgetMode.hs:125-172`) subtracts each charge from the remaining budget and fails as soon as either remaining dimension becomes negative (including when a `maxBound`-padded missing cost model entry is charged after startup).
  - **Impact**: If a script is evaluated with a `Long.MAX_VALUE` ceiling in either dimension and cumulative positive charges exceed `Long.MAX_VALUE` (for example via a `maxBound`-padded cost-model parameter or repeated charges), `CostModel.charge` saturates at `Long.MAX_VALUE` and fails to throw `BudgetExhausted`.
  - **Remediation**: In `CostModel.charge(ExBudget delta)` (`CostModel.java:281-285`), detect when a positive charge overflows `Long.MAX_VALUE` (`boolean cpuOverflow = delta.cpu() > 0 && budget.cpu() > Long.MAX_VALUE - delta.cpu(); boolean memOverflow = delta.memory() > 0 && budget.memory() > Long.MAX_VALUE - delta.memory();`) and throw `BudgetExhausted(budget, ceiling)` when `ceiling != null && (budget.cpu() > ceiling.cpu() || budget.memory() > ceiling.memory() || cpuOverflow || memOverflow)`.
- [x] `CBOR30-1` (**LOW** / `ledger-conway`): `StrictMapDuplicateKeyCheck.inspectOutput` (`StrictMapDuplicateKeyCheck.java:152-159`) reads `long len = r.readArrayHeader(); r.skipValue(); inspectValue(bytes(r.readRawItem())); for (long i = 2; i < len; i++) r.skipValue();`, which fails to consume trailing elements and the break code (`0xFF`) when `len == -1` (an indefinite-length legacy array `TxOut`), desynchronizing the outer transaction-body walk.
  - **Impact**: A transaction containing an indefinite-length legacy array `TxOut` desynchronizes `StrictMapDuplicateKeyCheck.inspectOutput`, causing a false strict-wire divergence or throwing on a valid legacy output shape.
  - **Remediation**: Handle `len < 0` in `StrictMapDuplicateKeyCheck.inspectOutput` with `while (!r.tryReadBreak()) { r.skipValue(); }` (matching `StrictTxOutWireCheck.java:64-75`).
- [x] `LED30-1` (**LOW** / `ledger-conway`): `GovStateCheckpointCodec.readGovActionId` (`GovStateCheckpointCodec.java:723-728`) and `LedgerStateCheckpointCodec.readGovActionId` (`LedgerStateCheckpointCodec.java:1141-1146`) decode `GovActionId` using `Math.toIntExact(r.readUInt())` without enforcing `txId.length == 32` or the upstream `Word16` (`0..65535`) domain on `GovActionIx` (`Cardano/Ledger/Conway/Governance/Procedures.hs:160`).
  - **Impact**: A malformed governance or ledger checkpoint blob can restore `GovActionId` entries with `txId.length != 32` or `index > 65535` into live `GovState` or `LedgerState`.
  - **Remediation**: Enforce `txId.length == 32` and `0 <= rawIx && rawIx <= 0xFFFFL` in both `GovStateCheckpointCodec.readGovActionId` and `LedgerStateCheckpointCodec.readGovActionId`.
- [x] `NOD30-1` (**MEDIUM** / `node-app`): `PulserFreezeSidecarCodec` (`PulserFreezeSidecarCodec.java:130-167, 193-202, 228-249, 331-354, 370-382, 398-409`) omits `r.hasRemaining()` at the end of `decode`, narrows `(int) r.readUInt()` in `readId`, `readYes`, and `readExpiry` without checking `txId.length == 32` or `Word16` (`0..65535`), and omits `fields == 2` arity checks on `Abstain`/`NoConfidence` in `readDReps` and on cold members (`!hot`) in `readCommittee`.
  - **Impact**: A corrupted or truncated pulser-freeze sidecar with trailing bytes, out-of-range `GovActionId` indices (`>= 65536` or `2^32 + k`), non-32-byte `txId`s, or extra fields in `readDReps`/`readCommittee` is accepted instead of returning `null` to trigger a clean snapshot rebuild.
  - **Remediation**: Check `r.hasRemaining()` in `PulserFreezeSidecarCodec.decode`, enforce `txId.length == 32` and `0 <= rawIx && rawIx <= 0xFFFFL` in `readId`/`readYes`/`readExpiry`, and require `fields == 2` on `Abstain`/`NoConfidence` in `readDReps` and on `!hot` in `readCommittee`.
- [x] `STO30-1` (**LOW** / `storage`): `VolatileDb.writeFullyAt` (`VolatileDb.java:167-172`) and `VolatileDb.readFullyAt` (`VolatileDb.java:174-183`) loop without a zero-progress guard (`n <= 0`), risking an infinite busy-spin if `FileChannel.write` or `FileChannel.read` returns `0` while bytes remain.
  - **Impact**: A zero-byte channel return in `VolatileDb` wedges the caller thread in an infinite spin instead of failing cleanly with `IOException`.
  - **Remediation**: Guard against `n <= 0` (capping consecutive zero-byte returns or throwing `IOException`) in `VolatileDb.writeFullyAt` and `VolatileDb.readFullyAt`.
- [x] `NOD30-2` (**LOW** / `node-app`): `TxRangeRootStoreFile.atomicWriteCheckpoint` (`TxRangeRootStoreFile.java:907-926`) opens `ctx-ranges.ckpt.tmp` with `CREATE, WRITE, TRUNCATE_EXISTING` instead of `Files.deleteIfExists(tmp)` + `CREATE_NEW, WRITE`, and `rebuildPeaksAt` (`:803-812`) reads `int rootLen = buf[pos + 8] & 0xFF` without validating `(rootLen == 32 || rootLen == 64)` and `pos + 9 + rootLen <= buf.length`.
  - **Impact**: `atomicWriteCheckpoint` can follow a pre-existing symlink at `ctx-ranges.ckpt.tmp`, and `rebuildPeaksAt` can silently zero-pad a corrupted `rootLen` via `Arrays.copyOfRange` or throw `ArrayIndexOutOfBoundsException`.
  - **Remediation**: Use `Files.deleteIfExists(tmp)` + `CREATE_NEW, WRITE` in `atomicWriteCheckpoint`, and validate `pos + 9 <= buf.length`, `(rootLen == 32 || rootLen == 64)`, and `pos + 9 + rootLen <= buf.length` in `rebuildPeaksAt`.
- [x] `NOD30-3` (**LOW** / `node-app`): `MithrilSignerKeyStore.pruneBelow` (`MithrilSignerKeyStore.java:160-179`) calls `Long.parseLong(m.group(1))` without catching `NumberFormatException`, and `IncrementalTrioDigester.leadingArm` (`IncrementalTrioDigester.java:352-356`) and `HistoryBlockDecode.decode` (`HistoryBlockDecode.java:169-174`) narrow `(int) r.readUInt()` without checking unsigned bounds.
  - **Impact**: A stray `bls-epoch-<20+digits>.key` filename aborts retention pruning in `MithrilSignerKeyStore.pruneBelow`, and 64-bit CBOR era tags `>= 2^31` or `2^32 + k` wrap or alias in `IncrementalTrioDigester.leadingArm` and `HistoryBlockDecode.decode`.
  - **Remediation**: Catch `NumberFormatException` in `MithrilSignerKeyStore.pruneBelow`, and bound `r.readUInt()` before narrowing to `int` in `IncrementalTrioDigester.leadingArm` and `HistoryBlockDecode.decode`.
- [x] `NET30-1` (**LOW** / `node-diffusion`): `RelayBlockPush.decodeRequest` (`RelayBlockPush.java:112-132`) narrows `long tag = r.readUInt(); return switch ((int) tag)` through `(int)`, aliasing 64-bit tags `2^32 + 0` and `2^32 + 2` to `Push` and `Done`.
  - **Impact**: A malformed `RelayBlockPush` request with a 64-bit tag whose low 32 bits equal `0` or `2` is accepted instead of throwing `ProtocolException`.
  - **Remediation**: Check `Long.compareUnsigned(tag, 2L) > 0` before switching on `(int) tag` in `RelayBlockPush.decodeRequest`.



