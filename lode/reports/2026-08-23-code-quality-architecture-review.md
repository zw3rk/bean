# Full-codebase quality & architecture review — 2026-08-23

Read-only quality review of the whole retained node family, prepared as an implementor handoff.
No source was modified; the only writes are this report and its companion handoff
(`lode/handoff/2026-08-23-code-quality-review-handoff.md`).

## Identity

- Branch: `fix/ar2-followups-20260820`
- HEAD: `86e62dcbc1827caaa9a10cecf8266e6b6a440745`
- Scope: all 18 included Gradle modules (`settings.gradle.kts:11`), ~472k lines of Java
  (743 main files, 1,170 test files). Stale non-inventoried directories at repo root
  (`sentry-*`, `bean-index`, `bean-wallet`, `kalxas-*`, `relay-*`, `wallet`, `tx-fuzzer`,
  `dex-pending`, `node-ops-*`) contain only old build output and are out of scope.
- Method: six parallel deep-dive reviews (node-app root package; node-app subpackages;
  ledger-byron/conway/dijkstra; consensus+storage; network-mux+network-protocols+node-diffusion+
  crypto+crypto-ffi-sodium; cbor+plutus-uplc+node-diagnostics+node-observability-api+testkit+
  benchmark+build system), followed by independent spot-verification of the highest-severity
  claims against source.
- Confidence markers: **[VERIFIED]** means the reviewer read the cited code directly;
  everything else is **[REVIEWED]** (thorough read by a sub-review, not independently re-checked).

All `file:line` references are valid at the pinned HEAD and will drift after edits; re-anchor
before acting on any single finding.

---

## 1. Executive summary

**Overall grade: B+.** The codebase's culture — RCA-anchored comments citing incident IDs and
upstream sources, issue-numbered regression tests, fail-closed defaults, exact-arithmetic
discipline, supply-chain rigor — is exceptional and rare. The foundational layers (`cbor`,
`storage`, `crypto-ffi-sodium`, build governance) are production-grade.

The debt is **concentrated and structural**, not diffuse:

1. The composition root (`node-app` root package) has collapsed into god-scale artifacts.
2. Copy-paste duplication across module boundaries is systemic, and several copies have already
   diverged — including one divergence that produced a real durability gap (DEF-1).
3. There is no logging seam (324 production `System.out/err.println` sites [VERIFIED]) and no
   typed configuration surface (~40 statically-read system properties).
4. Three parallel "rollback-capable UTxO" stories coexist; one contains the review's only genuine
   durability defect (DEF-2), and another (~1.8k lines) appears production-dead (DEF-4).
5. No era abstraction exists, so every era addition fans out to ~15 hand-discovered touchpoints.

**Unifying diagnosis:** correctness culture outran structural scaling. Incident-driven discipline
made individual decisions excellent but accreted logic into ever-larger classes and copies rather
than seams. Nearly every recommended refactor formalizes a boundary the code already documents in
prose.

## 2. Module scorecard

| Module | Grade | Verdict |
|---|---|---|
| crypto-ffi-sodium | A | Textbook FFM discipline: confined arenas per call, secret wiping before free, ABI size pinning, absolute-path dlopen |
| cbor | A− | Coherent reader/writer API; explicit leniency doctrine with live-slot evidence and regressions; minor API asymmetries |
| node-observability-api | A− | The real seam: pure-JDK interfaces, ServiceLoader discovery, zero deps — covers tip events/JFR only, not logging |
| crypto | A− | Clean pure-Java seam with backend latches; `SchnorrBip340` is the one hand-assembled primitive |
| network-mux | A− | Exemplary demuxer security (allowlists, pre-allocation caps, resumable framer); telescoping factories |
| storage | B+ | Best-engineered leaf (zero external imports, crash-simulated durability); ~1.6k dead rollback lines; 10-constructor ChainDb |
| ledger-byron | B+ | Disciplined decode-only leaf; exposes internal arrays contrary to house clone-on-boundary rule |
| plutus-uplc | B+ | Excellent CEK machine and cost-model engineering; second CBOR implementation + native crypto inside the parser |
| network-protocols | B | Strong individual protocols + error taxonomy; no shared responder skeleton; facade type mirror; diffusion policy leaks down |
| node-diffusion | B− | Thin correct orchestration; poll-loop park instead of event-driven drop detection |
| ledger-dijkstra | B− | Right reuse strategy (byte-exact delegation); five Conway rules copied because the originals are private |
| consensus | B− | Correct layering; `forgeSlot` god-method holds the monitor across a blocking gate callback |
| node-diagnostics | B− | Governed facade with real boundary gates; `Phase2Diagnostics` does three jobs in 1,465 lines |
| benchmark / testkit / build | B | Centralized suites (good); hardcoded versions duplicated, no version catalog |
| ledger-conway | C+ | Superb domain/error modeling and tests; three god classes, flat 102-type package, no era abstraction, Dijkstra leakage inward |
| node-app | C | Composition root collapsed: `main()` = 3,206 lines; `MultiPeerFollower` = 5,182 lines |

## 3. Verified defects found during review

These are correctness/durability findings surfaced by the quality review. They strengthen the case
for the structural fixes; each needs its own triage and owner decision before any code changes.

### DEF-1 · Missing fsync in `PraosNonceCheckpoint.writeTo` [VERIFIED]

- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/praos/PraosNonceCheckpoint.java:156-173`
- Fact: writes temp payload then `ATOMIC_MOVE` with no `FileChannel.force` on the payload and no
  directory fsync after the move. Its javadoc claims atomicity against mid-write crashes, which
  ATOMIC_MOVE alone does not guarantee under power loss.
- Contrast: sibling implementations force both steps — `SnapshotUtxoLsm.checkpoint`
  (consensus/.../utxo/SnapshotUtxoLsm.java:981-988), `RollbackUtxoStoreSupport.writeAtomic`
  (storage/.../RollbackUtxoStoreSupport.java:1943-1970).
- Impact: η resume point can be absent/truncated after power loss; `readFrom` treats invalid as
  absent, and the class's own javadoc (:199-205) says startup must use `readForResume` because
  silent absence can re-arm incident #78.
- Root cause pattern: ten copies of atomic-publication exist (DRY-1); this one diverged. Fix
  structurally via TRANCHE-2, not just locally.

### DEF-2 · Non-atomic below-frontier rollback restore in `SnapshotUtxoLsm.rollbackTo` [VERIFIED]

- Location: `consensus/src/main/java/com/zw3rk/bean/consensus/utxo/SnapshotUtxoLsm.java:509-542`
  (rollbackTo), :567-575 (restoreSettledBelowFrontier), :585-597 (restoreSettled)
- Fact: `rollbackTo` mutates `head`, `volatilePoints`, `volatileUndo`, then replays per-key overlay
  mutations (`put`/`delete`/`removeUnflushed`) with no staging or journal; only afterwards does it
  move `currentPoint`. An exception mid-replay leaves the settled backing partially undone while
  bookkeeping has advanced — a silently inconsistent query view until restart.
- Note: storage already owns a journalled solution (`Transition` records in
  `RollbackUtxoStoreSupport`) for exactly this problem; it is not connected (see ARCH-2/DEF-4).

### DEF-3 · Slot-only idempotency guard can discard a legitimate competing block [REVIEWED]

- Location: `SnapshotUtxoLsm.applyDiff` (consensus/.../utxo/SnapshotUtxoLsm.java:458-463)
- Fact: any block with `point.slot() <= at.slot()` is ignored — slot compared, hash not. Praos
  permits multiple leaders per slot. Safe under the current single-peer driver's discipline, but
  the invariant lives in the caller while the class advertises multi-fork support (:681-689).

### DEF-4 · Production-dead `RollbackUtxoStore` machinery [REVIEWED]

- Location: `storage/src/main/java/com/zw3rk/bean/storage/RollbackUtxoStoreSupport.java`
  (~2,089 lines; ~1,600 lines of facade/transition/bootstrap protocol)
- Fact: repo-wide search finds consumers only inside `storage`'s own tests. Either wire it as the
  canonical durable UTxO story (it would fix DEF-2) or excise it; carrying two parallel rollback
  engines is speculative generality at its most expensive.

### DEF-5 · Blanket `RuntimeException` swallow routes coding errors into self-heal [REVIEWED]

- Location: `SnapshotUtxoLsm.loadCheckpoint` (consensus/.../utxo/SnapshotUtxoLsm.java:1035-1037)
- Fact: `catch (IOException | RuntimeException e)` sends NPEs/ISEs from decoder bugs down the same
  fail-closed recovery path as corruption, making that path untestable in isolation.
- Same family: FullNodeMain closure-fetch lambdas convert any network fault into "closure missing"
  (`catch (RuntimeException never)` at :1528-1530/:2367-2369); `ProducerWiring.java:1776`
  `catch (Exception)` silently disables a pool.

### DEF-6 · Blocking work while holding consensus chokepoints [REVIEWED]

- Locations:
  - `MultiPeerFollower.java:4379-4393` (also :395, :4958-5049): BlockFetch runs inside
    `selectionMonitor`; bounded by the 4 s `REORG_FETCH_BUDGET_MILLIS`, so today it is a
    deliberate tip-freeze ceiling, but any new fetch path inside this monitor reintroduces the
    #125 wedge class.
  - `ForgeLoop.forgeSlot` (:848, gate consulted :952): `synchronized` method consults
    `forgeableGate` whose ENFORCE mode waits up to `forgeLateSpinMillis` on `TipEvents`
    (ProducerWiring.java:1404-1437). ForgeLoop→ChainDb monitor ordering survives only because no
    reverse order exists.

## 4. Architecture findings

### Strengths worth defending during any refactor

- Dependency direction matches its ADRs and is *verified*: storage imports nothing outside itself;
  ledgers import only cbor/crypto/plutus-uplc (+ conway from dijkstra), enforced by
  `LedgerConwayDependencyBoundaryTest`; consensus→ledger direction pinned; mux imports only cbor;
  nothing in network-protocols imports `node.*`.
- Producer-side seams are deliberately narrow functional interfaces designed to prevent upward
  coupling: `ForgeableGate`, `LeaderVrfCache`, `BlockPushSink`, `LeiosCertifySource`,
  `SignerContext`, `ChainSyncSource`.
- Build governance far above typical: SHA-256 verification metadata, settings-level cryptographic
  provenance binding for cut dependencies, publication allowlist failing closed on POM provenance,
  Makefile gates shipping their own self-tests, external-consumer fixture proving node-diagnostics
  leaks neither compile deps nor non-JDK signatures.
- Test-to-main ratio ~1.57:1 with issue-named regression suites across all modules.

### Violations

**ARCH-1 · Composition root collapsed (SRP at maximum scale).**
`FullNodeMain.main()` is a single 3,206-line method (FullNodeMain.java:317-3522) spanning arg
parsing, snapshot verification, ChainDb open, mempool arming, governance/checkpoint resume policy,
overlay reconciliation, N2C/N2N server construction, producer wiring, shutdown-hook ordering, and
both follow topologies. Collaborators compound it: `ProducerWiring.startBlockProducer` takes ~40
parameters over a 100-line signature (ProducerWiring.java:948-1901) including a 210-line lambda
implementing five layered forge gates (:1150-1359); the call site passes 30+ positional args
(FullNodeMain.java:2910-3021) where transposition compiles silently when types coincide.

**ARCH-2 · Consensus reaches into storage internals.**
`SnapshotUtxoLsm` drives `LsmUtxoStore` privates (`memtableGet`, `removeUnflushed`, `setBaseFloor`,
`truncate`, `compactOnce`) and implements its own weaker rollback semantics (DEF-2) while the
stronger journalled machinery sits unused (DEF-4).

**ARCH-3 · Diffusion policy implemented below the diffusion layer.**
Connection caps, per-/64 eclipse defense, PROXY-v2 parsing, load-shedding live in
`network-protocols/relay/RelayServer.java:79-199, 540-609, 974-1009` while node-diffusion holds
the other half of relay topology. The DAG stays acyclic but the documented mux → protocols →
diffusion layering leaks policy downward.

**ARCH-4 · Inverted core↔api dependency inside ledger-conway.**
Core codec type `ConwayBlockBody` implements api facade interface `ProjectableTransaction` and
returns api view types (ConwayBlockBody.java:21-22, 53, 108-130), coupling `conway` ↔ `conway.api`
two-way despite api/ being documented as the owner-neutral facade.

**ARCH-5 · Package cycle `node.genesis` ↔ `node.replay`.**
`genesis/GenesisStakeDistribution.java:25` imports `replay.GenesisUtxo`; nine replay files import
genesis types. Moving `GenesisUtxo` (or just the initial-funds parser) breaks the cycle.

**ARCH-6 · Split package across Gradle modules.**
`crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/BlsVote.java` shares package
`com.zw3rk.bean.crypto` with `:crypto`, blurring the ADR-0008 native-access confinement and
blocking future JPMS modularization. It also co-locates the pinned CIP-0164 scheme with the demo
scheme derived from public data (`demoVoteSecretKeyFromPoolId`, :242-253).

**ARCH-7 · No era abstraction (OCP violation).**
Era identity is strings/sentinels scattered across: `LedgerAccountingProvider.eraOrder/eraForProtocol`
(ledger-conway/api/LedgerAccountingProvider.java:1454-1480, where `default -> "CONWAY"` silently
absorbs Dijkstra+), `HardForkApplyTxErrCodec.CONWAY_ERA_INDEX = 6` (:69), and Mempool's injected
`BooleanSupplier dijkstraTip` (Mempool.java:663, wired from FullNodeMain.java:473). Adding Dijkstra
required ~15 consumer touchpoints plus one inverted edit inside ledger-conway
(ConwayTx.decodeTransaction gained a 3-vs-4-element branch at :89-95; Mempool gained Dijkstra shape
normalization at :1290-1331). A sealed `LedgerEra` carrying {name, order, eraIndex,
txEnvelopeArity, validatorFactory, rejectCodec} would make the next era additive.

**ARCH-8 · Misleading working tree.**
Stale directories outside the inventoried 18 modules carry old build output, contradicting the
"exact owner inventory" reading experience (excluded from every gate, but they misdirect
newcomers and pollute tooling output).

## 5. SOLID findings

**GOD-1 · `MultiPeerFollower` — 5,182 lines, ≥8 responsibilities** [scale VERIFIED].
Mux factory (8 telescoping `tcpFactory` overloads, :118-239), peer lifecycle/ban/reconnect, six
separate watchdog families (#69/#136 stall, fast peer-ahead :177, partition watch + forge veto,
adopt-stuck, #23 liveness shed, #28 delivery drought), selection + reorg orchestration
(`follow()` :1794-2279, reconcile loop ~485 lines with all watchdogs inline), trusted-peer
re-anchor, fail-open policy, warm/hot pool, η publishing.

**GOD-2 · `Mempool` — 3,145 lines, ~49 fields, ≥7 responsibilities.**
Admission policy, eviction, UTxO overlay, phase-2 orchestration, withdrawal-account pass
sequencing, Dijkstra shape normalization, tracing/change-notification. **18 public synchronized
setters** (:742-915, :1723-1766) create temporal-coupling hazards: an unwired
`govStateSource`/`certStateSource` silently changes rule outcomes. `admitInternal` is 160 lines
(:1267-1427).

**GOD-3 · Ledger flagship trio.**
`LedgerAccountingProvider.apply` = 247 lines doing fingerprint dedup, era gating, contiguity,
epoch-boundary loop with rewards, migration, undo snapshots, assembly
(api/LedgerAccountingProvider.java:508-754); the class also privately re-implements checkpoint
codec helpers (:1639-1750) — a third codec convention in one module. `LedgerValidator` (2,424
lines) mixes rule evaluation, phase-2 orchestration, block diffing. `Mempool` above.

**GOD-4 · `ForgeLoop.forgeSlot` — ~470-line synchronized method ≈32% of class**
(ForgeLoop.java:848-1319): leadership + KES windowing + era resolution + Leios arbitration + body
assembly ×2 formats + header sign + 3 CBOR encodings + append + publish + telemetry. Each feature
(#129…#172) appended branches; `StageTiming` instrumentation exists because complexity became a
*measured* hazard (:897-911). Also holds the monitor across a blocking gate callback (DEF-6).

**GOD-5 · Remaining god files.**
`OutboundN2nCaptureTransport` (1,323 lines: transport lifecycle + event queue + dispatch +
RealLink + settings validation), `RelayServer` (1,090: accept loop + caps + PROXY parsing +
supervision + governor shed; ~280-line `serve()` :676-956; 8 constructors :271-454),
`LeiosProducerService` (2,977: committee lifecycle + votes + tally + certificates + EB forging +
retention caches + miss classification + pulse threads + two status formatters),
`Phase2Diagnostics` (1,465: evaluation facade + immutable-store scanner + legacy report renderer),
`UplcParser` (1,453: lexer + parser + unescaping + de Bruijn conversion + literal validation +
native BLS validation inside parse at :874-881/:897-904), `FromGenesisSync.run()` (~490-line
method with anonymous virtual-thread bodies up to 5 levels deep sharing `long[] {0}` captures and
bare wait/notify, sync/FromGenesisSync.java:216-705; the file itself documents the fragility at
:642).

**DIP-1 · Configuration scattered through logic.**
`System.getProperty`/env reads deep inside FullNodeMain (:176, :208, :352-357, :572, :1698,
:1738, :2411, :3328), ProducerWiring (:675, :1479-1480), MultiPeerFollower (:542, :561, :642-654,
:1287), NodeFollower (:143-166), Mempool static init (:92, :2678), LedgerState (:679, :2010),
CekMachine (:633), CostModel (:108). Three parallel channels (CLI args into a ~50-component
`NodeConfig` record, env vars, system properties); none typed, none enumerable, tests must mutate
global VM state.

**DIP-2 · Hidden process-global singletons.** `TxIngestActivity.shared()` reached from
MultiPeerFollower (:603, :610) and `ProtocolViolationLog.shared()` from PeerHeaderValidator (:241)
— hidden cross-module coupling contradicting the otherwise strict DI style.

**ISP-1 · `LiveUtxo` fat/partial interface.** `attachBaseStore(RawUtxoStore baseAlreadyInjected)`
is a mandated no-op (LiveUtxo.java:63, SnapshotUtxoLsm.java:928-930); `persistUpTo` defaults to
unbounded persist (:83-85); `liveView()` returns an AbstractMap whose `entrySet()` throws
(SnapshotUtxoLsm.java:849-851). Split into lookup/enumerable/persistable views.

**TEL-1 · Telescoping constructors/factories (systemic).**
`ChainDb` ×10 (:256-470, nullable-parent boolean towers minting semantic traps at :329-330),
`RelayServer` ×8 (:271-454), `TxSubmission2Server` ×6 (:209-278; the codebase records the
consequence: "both production sites had quietly resolved to the no-op form", :225-230),
`Mux.connectTcp` ×5 (:245-292), `RelayUpstreamClient.serve` to 12 params across 4 overloads
(:88-207), `ProducerService.start()` 23 params (:706-729) / `buildPoolProducer()` 21 (:819-844),
`InboundN2nListener.Settings` ×4 (:169-245). Proven in-house alternatives: Settings records
(`OutboundN2nCaptureTransport.Settings`), `MultiPeerConfig` (REUSE-4), `FollowParams` (REUSE-1).

**LSP-1 · Defensive-copy contracts inconsistent across eras.** Conway/Mempool/api clone everything
at construction and access (Mempool.Tx compact ctor :120-125); Byron returns internals and pushes
the burden onto callers ("treat as read-only", ByronTx.java:48-49, ByronAddress.java:44-46).

**Domain-modeling nits (ledger-conway).** `Governance.UnitInterval(BigInteger,BigInteger)` is a
bare unvalidated record (Governance.java:134) while sibling `Ratio` normalizes sign, reduces by
gcd, throws on zero denominator (Ratio.java:27-45). `Transaction` is a 19-component record mixing
wire data with validator-derived fields (Transaction.java:37-56). Null/-1 sentinel conventions:
328 `== null` checks in conway main; the code's own comments record real bugs this caused (uint64
aliasing -1 at ConwayTx.java:329-338, 406-456).

## 6. DRY duplication inventory

The dominant systemic theme. Copies marked ⚠ have already diverged.

| ID | Duplicated logic | Sites | Notes |
|----|------------------|-------|-------|
| DRY-1 ⚠ | Atomic file publication (temp + digest + fsync + ATOMIC_MOVE [+ dir fsync]) | 10 | Diverged copy = DEF-1 at PraosNonceCheckpoint.writeTo:156-173. Siblings: RollbackUtxoStoreSupport:511-553,:1922-1971; SnapshotUtxoLsm.checkpoint:957-995; VolatileFragmentStore.write:106-152; EbTxStore:285-330; ImmutableDb index sidecar:1046-1103; LedgerCheckpointStore:113-134; TurboResidueNonceCheckpoint; MithrilSignerKeyStore:118-131 |
| DRY-2 ⚠ | Connect+handshake glue (`connectTcp`→negotiate→check Accepted) | 7 | FromGenesisSync:1148-1159, TurboResidueCatchUp:348-357, NodeFollower:192,:364, MultiPeerFollower:244-246, LeiosFollowMain:199-206, MuxPeerSharingQuerier:60,:90 — different exception types per site |
| DRY-3 | Keepalive loop | 3 | FromGenesisSync.keepAliveLoop:1314-1347 re-implements network-protocols KeepAliveRunner.runPeriodic:46-91 (which exists "to single-source" it, #58 W2.3); NodeFollower.periodicKeepAlive:1814 is a third variant |
| DRY-4 ⚠ | Responder run-loop catch taxonomy + private `OwnerCallbackFailure` + `owner(Supplier)` guard | 3 verbatim | ChainSyncResponder:291-311, BlockFetchServer:237-249, TxSubmission2Server:600-618; LocalStateQueryServer:69-82 implements a *different* policy (malformed ⇒ close mux, no violation log) |
| DRY-5 | Chain-view facade types + converters | 2 full mirrors | `InboundN2nListener.adapt()` :767-861 re-implements the 13-method ChainReader surface with converters :873-885; OutboundN2nCaptureTransport carries a second converter copy :1180-1197 plus duplicate RollForward/Rollback records in one file (:613-647 vs :491-525) |
| DRY-6 ⚠ | Five phase-1 Conway rules mirrored into DijkstraLedgerValidator | 5 | requireMinUtxo (:772 ↔ LedgerValidator:998), requireValueSize (:801↔:1036), requireNetwork (:829↔:1168), requireBodyNetworkId (:853↔:1153), requireCollateralInputs (:873↔:1067); sub-tx path applies them in different order; originals are private and bound to internal map |
| DRY-7 | Base58 decode + Byron address CRC32 structural validation | 2 modules | ledger-byron Base58.decode:73+, ByronAddress.decode:68-112 ↔ ledger-conway api/LedgerAccountingGenesisSeed:658-683,:560-656 (line-for-line incl. error messages); equivalence unproven between sides |
| DRY-8 | Checkpoint envelope conventions | 4+3 bespoke | LedgerStateCheckpointCodec (616 lines), GovStateCheckpointCodec (751; javadoc admits mirroring), api/LedgerAccountingCheckpointCodec (159), api/LedgerSnapshotCodec (1284); plus SnapshotUtxoLsm/Praos/TurboResidue nonce-checkpoint formats |
| DRY-9 | CSV telemetry append in ProducerService | 4 inline next to own helper | inline copies :140-172,:206-228,:296-312,:995-1017 vs shared `appendCsv`:469-480 used by newer formats; plus 7 separate static lock objects (:87-352) |
| DRY-10 | Cool-off backoff policy | 2 | PeerSelectionLoop:76-79,:481 ≡ PeerSharingDiscovery:73-76,:185 — identical constants AND formula |
| DRY-11 | Byte-hex helpers | ≥26 files [VERIFIED]; ~69 incl. variants per review | Shipped-code copies: CertState.java:197, NodeFollower.java:1352, LeiosProducerService.java:2969, LeiosFollowMain.java:531, LedgerCheckpointSoakEngine.java:593 (slow `String.format("%02x")` variant) |
| DRY-12 | `bytes(MemorySegment)` | 8 identical | ConwayCbor:40, CertState:419, DelegationCerts:241, Governance:715, LedgerSnapshot:276, SnapshotGovStateLoader:463, StakeDelegationCerts:656, UpdateProposals:386 |
| DRY-13 | Second full CBOR implementation | 1 large pair | plutus-uplc `BuiltinCbor` (1,162 lines; comment admits "moved verbatim…to keep that file under the size limit":31) coexists with `implementation(project(":cbor"))` in the same module; two canonical-form rulebooks must agree byte-for-byte forever |
| DRY-14 | Hand-rolled JSON parsers | 2 | plutus-uplc MiniJson:39 ↔ node-diagnostics json/DiagnosticsJson:32, each with its own depth caps |
| DRY-15 | Artifact-family TSV parsing | 3 gradle files | root build.gradle.kts:56-65, cardano-bean.local-publication.gradle.kts:15-38, bean-platform/build.gradle.kts:19-38 |
| DRY-16 | Version pins without catalog | 2× each | JUnit 5.10.2 (conventions plugin:15 + testkit:8), jqwik 1.8.5 (plugin:20 + testkit:10), bcprov 1.78.1 (crypto:11 api + plutus-uplc:14); no `gradle/libs.versions.toml` exists anywhere |
| DRY-17 | Native-lib discovery + property forwarding blocks | 5× + ~8 | node-app/build.gradle.kts:340,:385,:429,:458,:484; `--enable-native-access=ALL-UNNAMED` ×18; daemon→fork JVM forwarding loops ledger-conway:33-41, plutus-uplc:25-39 |
| DRY-18 | Named constants duplicated | several | `SECURITY_PARAM_K=2160` ×4 named + literals (MultiForkUtxoSink:155 etc.); flush cadence 500 (SnapshotUtxoLsm:87 ≡ MultiForkUtxoSink:81); CONNECT_TIMEOUT 10_000 ×3 (RelayUpstreamClient:48, N2nFollowSessions:50, LeiosEbFollower:65); READ_TIMEOUT 135_000 re-declared vs Mux.DEFAULT_READ_TIMEOUT_MILLIS; BLS group-order hex (Bls12381:60-61 ≡ BlsVote:89-90); N2C protocol ids (Mux.N2C_PROTOCOLS ≡ NodeToClientSession:70-74); PinnedCddl COMMIT/CDDL_SHA256 ≡ LeiosSpecPin ("Mirror of…") |
| DRY-19 ⚠ | FullNodeMain internals | 2-3× each | Leios fetchClosure dial lambda verbatim (:1515-1531 vs :2353-2370; second copy lacks boot-store union); EB-tx persist observer (:1476-1489 vs :2810-2822); GovernanceTracker seeding ×3 (:1239-1260/:1418-1433/:1329-1341 family); `buildLedgerStateTracker` invoked twice with identical args (:2353-2370 vs :2810-2822 area); NodeFollower repeats 15-line timedFlush block 4× (:696-713,:734-751,:768-785,:835-851) |
| DRY-20 | MuxChannel blocking wait-loop | 4 | receive:234-252, timed receive:352-398, receiveItem:431-447, timed receiveItem:457-494 — deadline/interrupt dance kept in sync by hand |
| DRY-21 | Metadata/transition byte-parse within one file | 4 pairs | RollbackUtxoStoreSupport readMetadata:960-1016 ≡ decodeMetadata:1826-1858; readTransition ≡ decodeTransition; Path-vs-SecureDirectory write pairs |
| DRY-22 | Standalone tx envelope arity semantics | 5 must-agree | ConwayTx.decodeTransaction:83-119, DijkstraTx.decodeTransaction:134-176, StrictWireValidation.inspectStandalone:77-95, StrictTxArityCheck, Mempool.asDijkstraShape:270+ |
| DRY-23 | Misc helpers | several | `accumulate()` suppressed-failure combiner (RelayServer:1080-1089 ≡ OutboundN2nCaptureTransport:1301-1310); bounded task-join + survivor assertion ×3; `closeQuietly(Mux)` twins inside sync package; empty-chain reader stub duplicated |

## 7. Cleanliness / CLEAN findings

- **CLEAN-1 · No logging seam.** 324 production `System.out/err.println` sites [VERIFIED];
  ~494 print-call sites in node-app main alone. Emoji-prefixed operational signals
  (RelayServer:768,:910), synchronous prints inside the synchronized forge method (ForgeLoop
  KES-skip :932, gate-veto :954, tip-moved :1217; BLOCK_TOO_LARGE to stderr :1094), ChainDb
  settler paths (:736,:754,:1693-1783), ledger stderr signals (LedgerValidator:546 phase-2
  divergence monitor). mithril correctly uses `System.Logger`; nothing else does.
- **CLEAN-2 · Swallowed exceptions.** See DEF-5 plus: MultiPeerFollower:3712
  (`getClass() != MuxException.class` identity compare breaks for subclasses/wrapping),
  NodeFollower:872 `printStackTrace`, broad `catch (RuntimeException)` → reconnect conflating
  expected drops with bugs in both follow loops.
- **CLEAN-3 · Magic numbers.** Literal `2160` beside named `SECURITY_PARAM_K`
  (FullNodeMain:139 vs :3978); `3600` KES cadence silently assuming 1-second slots
  (ProducerService:1156); raw network-magic switch arms (FullNodeMain:4233-4247);
  `5_000`/`10_000` budgets duplicated inline; `db/bad-block-*.hex` relative path ignoring
  `--db-dir` (NodeFollower:1536).
- **CLEAN-4 · Mutable out-params and shared captures.** `long[] fee = {0}` lambda-capture
  workaround throughout ConwayTx.decodeBody (:319-349); `long[] {0}` captures across anonymous
  virtual threads in FromGenesisSync.run (:242-243).
- **CLEAN-5 · Test scaffolding shipped in main sources.** `FaultPoint` (31 values),
  `TEST_HOOK`/`DURABILITY_MODEL` ThreadLocals, `*ForTest` hooks live in RollbackUtxoStoreSupport
  (:83-243,:1024-1030) and ChainDb (:95,:478,:1429-1439).
- **CLEAN-6 · Stale/misleading surface.** Orphaned double-javadoc blocks describing deleted
  methods (FullNodeMain:4266-4271,:4294-4307,:4465-4473; NodeFollower:1666-1675;
  NodeBootstrap:171,:190; BlockValidator:181); permanently-REFUSED `--pool-id` voter path still
  fully parsed/wired (LeiosFollowMain:150-153); stale root directories (ARCH-8).
- **CLEAN-7 · Reassignment-heavy dataflow.** `followSink` reassigned 5× (FullNodeMain:2508-2596);
  `blockValidatorForEnact` workaround whose comment admits "blockValidator is reassigned above,
  so not effectively final" (:1285); socket/snapshotPoint variables reassigned across thousands
  of lines.
- **CLEAN-8 · Poll-based waits where event-driven patterns exist in-house.** 1 Hz sleep-poll on
  `mux.isClosed()` in RelayUpstreamClient.serve (:213-289) vs event-driven
  `ChainSyncResponder.awaitNextHeader`/KeepAliveRunner; ChainDb.awaitSettled polls under `this`
  every 1 ms (ChainDb:904-927); 51 `Thread.sleep` occurrences in network tests (37 files already
  use latches).
- **CLEAN-9 · Demo/experimental code in production source sets.** `leios/demo/` (~10 classes,
  ~2.9k lines incl. lenient `DemoCbor`) compiled into main and wired into RelayServer.leiosRelay
  (:254-269,:851-887); leios mux ids 16-19 admitted by demuxer (Mux:83-85).
- **CLEAN-10 · cbor nits.** `skipValue()` allocates two scratch arrays per call
  (CborReader:370-371) on the hottest decode path; ~140 lines of StrictCborReader delegation
  boilerplate (:461-600); reader lacks float/simple accessors while writer lacks indefinite-string
  writers (asymmetry documented against on-chain reality).
- **CLEAN-11 · Build hygiene.** Conventions plugin registers unused `propertyTest`/
  `integrationTest` suites in all 18 modules though only 1 has propertyTest sources and 3 have
  integrationTest sources (java-conventions.gradle.kts:17-28,:45); 498-line node-app build script.

## 8. What must be preserved (implementor guardrails)

Any remediation must not damage these verified strengths:

1. **RCA-anchored documentation.** Nearly every constant/threshold/gate cites its incident ID,
   measurement, or upstream file/line. When moving code, move its comments verbatim; never drop
   provenance during extraction.
2. **Pure-decision-function extraction pattern** (`GenesisOverlayResume.decide`,
   `FailOpenDecision.classify`, `startupReadinessSeed`, `deliveryDroughtWhileBusy`, …): decision
   logic as pure testable functions with thin effectful shells. Extend it.
3. **Durability engineering in storage**: crash simulator at 30+ fault points, checksummed
   records, coalesced fsync (ADR-0034), handle-relative SecureDirectory discipline.
4. **FFI hygiene** in crypto-ffi-sodium (confined arenas, wiping before free, ABI pinning).
5. **Fail-closed defaults everywhere**: bounded caches with count+byte eviction, HTTP body caps,
   Redirect.NEVER, loopback-only binds, protocol-id allowlists, pre-allocation ingress caps.
6. **Sealed-record domain modeling** (`ConwayApplyTxErr` 70+ predicate failures, `Cert`,
   `NativeScript`, `GovAction`) and exact arithmetic (`Ratio`, `ExactCoinArithmetic`).
7. **The Strict\*Check rollout machinery** with RejectDifferentialHarness proving zero
   false-rejects over settled history.
8. **Test culture**: issue-named regressions, differential model testing
   (`SnapshotUtxoLsm` vs reference model), real-mainnet fixtures, wire-level builders.
9. **Module dependency direction**, enforced by existing boundary tests — refactors must keep
   `make policy-check` and those tests green.

## 9. Refactoring roadmap (tranches)

Ordered by value-per-risk. Each tranche is independently landable and verifiable. Per repository
guidance: format only edited files; do not run repo-wide formatters; publication/deployment
targets stay untouched.

### TRANCHE-0 · Safety net (before anything else)

1. Capture current behavior: full `make check` baseline on a clean worktree; record failures.
2. Add characterization tests only where a tranche below touches untested behavior paths.
3. Acceptance: baseline recorded; no source changes yet.

### TRANCHE-1 · Mechanical de-duplication (low risk, high frequency-of-touch value)

Targets DRY-2,3,9,10,11,12,18,19,20,21,23:

1. `PeerConnection.open(host, port, magic[, readTimeout])` in network-protocols; delete the 7
   connect-glue copies; fold immediate-first-probe into `KeepAliveRunner` overload and delete both
   duplicate keepalive loops.
2. Shared responder harness owning the catch taxonomy (disconnect / owner-fault / peer-violation)
   + `owner()` guard; equalize LocalStateQueryServer's divergent policy deliberately (decision
   needed, see handoff).
3. One `awaitComplete(step, deadlineNanos)` for MuxChannel's four wait-loops.
4. Shared hex/bytes helpers in cbor (`Hex.encode/decode`, MemorySegment bytes); replace the five
   shipped-code hex copies first.
5. `CooloffPolicy` value type; centralize network timing constants referencing `Mux.DEFAULT_*`;
   hoist SECURITY_PARAM_K/flush-cadence into a shared constants home sourced like
   GenesisConfigConstants.
6. De-duplicate FullNodeMain internals: one closure-fetch dialer, one EB-tx persist observer, one
   GovernanceTracker factory, one flushNow closure in NodeFollower.
7. Collapse ProducerService CSV appends onto its own `appendCsv`; delete redundant lock objects.
8. Acceptance: byte-for-byte behavior preserved (no semantic edits), targeted module tests green,
   grep proves single definition per extracted helper.

### TRANCHE-2 · Durability unification (fixes DEF-1/DEF-2/DEF-4 structurally)

1. Decide the RollbackUtxoStore question (owner decision; see handoff): either wire it behind
   SnapshotUtxoLsm so below-frontier rollbacks gain journalled atomicity, or excise ~1.8k dead
   lines keeping SecureDirectory/fault-injection relocated to their own file.
2. Introduce one `DurableFile.publish(path, bytes)` (temp + checksum + force + ATOMIC_MOVE +
   directory force, fault-point hooks) in storage; migrate all ten DRY-1 sites; add a regression
   test asserting fsync ordering per site class.
3. Make `restoreSettledBelowFrontier` staged-and-committed (or journalled) so rollbackTo cannot
   leave partial state; narrow loadCheckpoint's catch to decode-specific exceptions (DEF-5).
4. Replace the slot-only idempotency guard with `(slot, hash)` comparison plus explicit failure on
   same-slot-different-block without intervening rollback (DEF-3).
5. Move ForgeLoop's gate consultation outside the synchronized emit section (DEF-6b); document the
   selectionMonitor fetch budget as a hard invariant with a guard test (DEF-6a).
6. Acceptance: crash-simulation tests extended to the new publish helper; existing
   `Regression_lowlvl3_*`/durability suites green; new negative tests for DEF-2/DEF-3.

### TRANCHE-3 · Composition-root decomposition (highest structural value)

1. Split `FullNodeMain.main` into boot-phase objects returning context records:
   StorageBoot (:317-871 region), ValidationArm (:551-2235 region), CheckpointResumeBoot
   (#157/#78 logic), ObservabilityLoops (collect the 8+ fire-and-get virtual threads behind one
   startAll(running) returning joined handles; fix the stake-check loop keyed on
   `!isInterrupted()` ignoring `running`), ShutdownPlan (extend existing ShutdownStep), 
   FollowLauncher (~30-param dispatch becomes FollowSeedContext record).
2. Carve `MultiPeerFollower` along its internal seams, public API unchanged: PeerConnectionFactory
   (eight tcpFactory overloads → one builder), WatchdogSuite (six watchdog families fed by a
   FollowTickInputs snapshot; loop body becomes sample→tick→act), ChainAdopter (owns
   selectionMonitor + fetch single-flight), FailOpenPolicy, HotColdPool; inject TxIngestActivity
   to kill the singleton reach-in (DIP-2).
3. Replace ProducerWiring.startBlockProducer's 40-param signature with a ProducerSpec record;
   extract chainMayForge into an explicit ForgeGateChain (one method per gate, composition order
   in code not nesting).
4. Decompose FromGenesisSync.run into named stage objects sharing an explicit PipelineState;
   replace bare wait/notify with the house ReentrantLock/Condition pattern.
5. Split LeiosProducerService along its javadoc seams: CommitteeLifecycle, RespinVoteGate,
   CertificationGate, EbClosureCache, LeiosStatusLine; orchestration remains; migrate the 44 leios
   test files per unit.
6. Split ForgeLoop.forgeSlot into LeadershipPhase / KesWindow / BodyAssembler / BlockEmitter.
7. Split OutboundN2nCaptureTransport (transport registry | event bus | RealLink | capture events)
   and RelayServer (accept loop | connection serve | caps/proxy policy | supervisor); re-home
   diffusion policy behind an interface implemented in node-diffusion (ARCH-3).
8. Acceptance: no public-API changes beyond additions; every extracted unit individually
   constructible in tests; full `make check` green; RCA comments moved intact (grep spot-audit).

### TRANCHE-4 · Seams and abstractions (enables future eras/features)

1. Logging seam (CLEAN-1): JDK `System.Logger` wrapper (zero deps fits house style) in
   bean-platform or node-observability-api extension; migrate 324 println sites module by module,
   starting with locked/rare paths (ForgeLoop, ChainDb, RelayServer, HeaderMonitor).
2. Configuration surface (DIP-1): resolve every `System.getProperty` once at boot into a typed
   RuntimeFlags record passed down; group remaining knobs in one registry.
3. Sealed `LedgerEra` type (ARCH-7) collapsing eraOrder/eraForProtocol/CONWAY_ERA_INDEX/
   dijkstraTip; make Dijkstra-complete support additive; fix the `default -> "CONWAY"` silent
   absorption.
4. Version catalog `gradle/libs.versions.toml` consumed by conventions plugin and testkit
   (DRY-16); conditional suite registration in java-conventions (CLEAN-11); native-exec
   convention helper deleting ~150 lines from node-app build (DRY-17); single TSV parser (DRY-15).
5. Collapse BuiltinCbor onto :cbor (DRY-13); one JSON parser (DRY-14); split UplcParser into
   lexer/parser/deBruijn with injected ConstantDecoder so parsing is pure/JDK-only.
6. Break genesis↔replay cycle (ARCH-5); fix split crypto package (ARCH-6); invert core→api
   dependency via a core-owned interface (ARCH-4); isolate leios/demo behind source set or flag
   (CLEAN-9); delete stale root directories (ARCH-8); give SchnorrBip340 the official BIP-340
   vector suite in CI.
7. Replace telescoping constructors with config records (TEL-1 targets); slim LiveUtxo (ISP-1);
   unify defensive-copy contracts across eras (LSP-1).
8. Acceptance: boundary tests green; external-consumer fixture still passes (node-diagnostics
   leak-free); `make cut-cold-check` green with artifact env configured.

## Appendix A · Per-module deep-dive summaries

### node-app root package
Functionally impressive, structurally at the edge of maintainability. `main()` (3,206 lines) and
`MultiPeerFollower` (5,182) fuse wiring, policy, concurrency, I/O, telemetry. Compensating
strengths: RCA-driven docs, pure-decision extraction, torn-free volatile immutable records,
ordered isolated shutdown (A-MED-22), carrier-isolation design (ConsensusScheduler).

### node-app subpackages
Above-average production discipline dragged down by three god classes/methods, repeated
connect/keepalive/CSV glue, genesis↔replay package cycle, printf logging (138 sites in these
packages). mithril is the best-designed package (seam interfaces, DI, thread-confined state,
fail-closed HTTP). Near-zero architectural rot between subpackages; ArchitectureTest rewrite after
discovering ArchUnit was vacuously green on Java 25 class files is exemplary hygiene.

### Ledgers
Domain/error modeling genuinely strong (sealed hierarchies, exact rationals, 93 issue-named
regressions, real-mainnet fixtures). Weakest axis is structural scaling: Mempool/LAP/LedgerValidator
god classes, flat 102-type package, strings-as-era, Dijkstra knowledge leaked inward, cross-era
duplication forced by layering rules offering no sanctioned sharing. Dependency hygiene excellent.
Dijkstra today: ~15 consumer touchpoints + 1 inverted edit inside ledger-conway for partial
support; era tables don't know it yet (`default -> "CONWAY"` mislabels post-fork accounting).

### Consensus + storage
storage: best-engineered module (zero external imports, professional durability, 1.4 test files
per main file). consensus: correct layering, deliberate plain-functional producer seams; debts are
forgeSlot god-method with monitor-across-callback, SnapshotUtxoLsm as storage-engine orchestrator
in the wrong module, three parallel rollback stories, ten atomic-publication copies with divergent
rigor (the one found durability bug). LedgerHandle is a textbook persistent immutable layer-chain.

### Network + crypto
Unusually well-engineered; dominant debt is structural (duplication, class size, constructor
ladders) rather than correctness/security. Demuxer security exemplary (allowlists, pre-allocation
caps, resumable framer fixing an O(B²) pre-auth CPU amplifier). Error taxonomy with per-peer
attribution countable and de-peerable. crypto-ffi-sodium FFI hygiene textbook. Watch items:
SchnorrBip340 composed-primitive exception, split crypto package, demo-wire scheme beside CIP
scheme, diffusion policy below the diffusion layer.

### cbor / plutus-uplc / diagnostics / build
cbor is the coherent foundation (explicit leniency doctrine, strict facade composition). plutus-uplc
has a hardened single-stepper CEK machine with charge-before-execute budgeting and serious cost-model
engineering; debts are the parallel CBOR impl and impure parser. node-diagnostics behaves as a
governed facade (two-way coupling manifest, type-visibility gate) but Phase2Diagnostics needs
splitting; node-observability-api is exactly right but covers only tip events/JFR. Build governance
exceptional; weaknesses are hardcoded versions, triple TSV parsing, copy-pasted native-exec blocks.

## Appendix B · Verification commands for the implementor

```
make policy-check          # static boundary policy — must stay green always
make check                 # full local verification
# stricter, with exact immutable artifact environment configured:
make cut-cold-check        # empty-cache resolution proof
```

Per-module focused runs while iterating (examples):

```
gradle :cbor:test :storage:test :consensus:test
gradle :ledger-conway:test :ledger-dijkstra:test
gradle :network-mux:test :network-protocols:test
gradle :node-app:test
```

Rules of engagement (from AGENTS.md/CLAUDE.md): local build/test/native verification authorized;
publication, deployment, remote creation, credential access, live-system work are NOT authorized.
Format only edited files. Keep every change inside the Bean node artifact family.
