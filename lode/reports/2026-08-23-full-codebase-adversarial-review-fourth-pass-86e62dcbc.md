# Full-codebase adversarial review — fourth pass — 2026-08-23, tree `86e62dcbc`

Tree reviewed: working tree at `master` @ `86e62dcbc` (one untracked prior report in `lode/reports/`;
no source modifications). Read-only throughout: no builds or tests were run. This is the fourth
independent full pass, following `2026-08-19-full-codebase-adversarial-review-third-pass-4847b3415.md`.

## Method

Six concurrent adversarial subagent reviews: (1) crypto + crypto-ffi-sodium + cbor,
(2) network-mux + network-protocols + diffusion + relay-runtime, (3) ledger-conway +
ledger-dijkstra + plutus-uplc, (4) ledger-byron + consensus + storage, (5)
node-app/diagnostics/observability/scripts secret surface, (6) architecture/build/test quality.
Every High claim was then re-verified by the lead against bean source and against pinned upstream
ground truth:

- `../cardano-ledger` @ `a2d242d3b`
- `../ouroboros-consensus` @ `5c4e35539`
- `../cardano-node` @ `6c809637b`

Two subagent High findings were **refuted during pinning** and are recorded as such below — the
third pass's pattern (subagent claims dying against upstream source) repeats.

Verification legend: ✅ = lead-verified in bean source; ✅✅ = additionally pinned to upstream
source; ⚠️ = agent-traced, not independently re-read; refuted = claim rejected with evidence.

## Executive result

**Five High findings survived** (two candidate Highs were refuted), ten Medium findings, ~22 Lows,
plus operational-risk context items. None overlap the third-pass catalogue.

1. **AR4-01 ✅✅** — DRep certificate deposits/refunds are never validated against protocol
   parameters; attacker-declared coins balance conservation exactly.
2. **AR4-02 ✅✅** — no receive-side block-body-size enforcement at all: neither the Praos
   `maxBlockBodySize` header check nor BBODY's declared==actual equality exists in bean.
3. **AR4-03 ✅✅** — chain-invalid transactions skip bad-inputs (spend ∪ collateral ∪ reference),
   network-id, min-UTxO/output-bounds, input-set-empty and outside-validity checks entirely.
4. **AR4-04 ⚠️** — post-handshake dribble DoS: untimed responder receives plus restart-on-any-byte
   read timeouts let 8 IPs permanently pin all 256 inbound slots at ~zero bandwidth.
5. **AR4-05 ✅** — the push secret gate blocks on exactly one gitleaks rule; commit-time scanning
   is absent; every credential shape except one publishes informationally only.

---

## High findings

### AR4-01 — DRep deposits/refunds never validated (accept-divergence) ✅✅

Bean side:

- `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/LedgerValidator.java:2108-2150` —
  `requireCertificateDeposits` handles only `RegStaking`, `RegDeleg`, `UnRegStaking`. Its fallback:

  ```java
  default -> {
    // Other certificate kinds declare no stake-key deposit or refund.
  }
  ```

  is factually wrong for cert tags 16/17 (`reg_drep_cert` carries a deposit; `unreg_drep_cert` a
  refund).

- `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:719-745` decodes both
  coins from the wire and credits them into conservation arrays as declared
  (`deposits[0] += deposit;` / `refunds[0] += refund;`).
- `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/CertState.java:175-176` records the
  declared values verbatim (`registerDRep(r.drep(), r.deposit())`). `CertState.applyCert` accepts a
  `drepDeposit` parameter (:162,:168), so the parameter value is known inside the module — it is
  simply never compared to the certificate coin. `ConwayProtocolParams.java:97` even serializes
  `500_000_000 // 29 drepDeposit` when serving pparams.

Upstream ground truth (pinned):

- `../cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:164-168`:
  `deposit == ppDRepDeposit ?! ConwayDRepIncorrectDeposit deposit ppDRepDeposit` — exact equality on
  registration.
- Same file :199-205, `checkRegistrationAndDepositAgainstPaidDeposit`: the refund must equal the
  recorded paid deposit (`deposit == paidDeposit ?! ConwayDRepIncorrectDeposit …`).

Adversarial scenario: a tx declaring a `reg_drep_cert` deposit of `2^63+X` while paying exactly X
from inputs balances perfectly in bean and is admitted/packed; every stock node rejects it. On the
mempool path this is an unconditional accept-divergence; if bean forges, it packs chain-invalid
blocks (self-split); on follow, reachable only via an adversarial slot leader. Confidence: high.

Remediation shape: extend `requireCertificateDeposits` with `Cert.RegDRep`/`Cert.UnRegDRep` arms
comparing against `pparams.drepDeposit()` and the `CertState.drepDeposits()` recorded value; add
golden vectors (no oracle test covers this today).

### AR4-02 — No receive-side body-size enforcement ✅✅

Bean side:

- `consensus/src/main/java/com/zw3rk/bean/consensus/HeaderValidator.java:299`: the size field
  is decoded and discarded —

  ```java
  h.readUInt(); // 6 block_body_size
  ```

- Grep across consensus/node-app/network-protocols shows `maxBlockBodySize` consumers exist only on
  the forge path (`ForgeLoop.java:1092-1098`, `BlockPacker.java:117`) and for fetch budgeting
  (`ChainDbReorgExecutor.java:463-499`, `NodeFollower.java:939-944`). Nothing bounds received blocks.
- `network-protocols/.../blockfetch/FetchedBlockVerifier.java:147,150,162` binds fetched-header to
  expected-header and recomputes `block_body_hash` — content integrity only. Declared-size vs actual
  bytes, and any ceiling, are unchecked.

Upstream ground truth (pinned):

- Header stage:
  `../ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:116-124`:

  ```haskell
  unless (bhviewBSize bhv <= maxBodySize) $
      ... BlockSizeTooLarge (bhviewBSize bhv) maxBodySize
  maxBodySize = lvMaxBodySize lv   -- = ppMaxBBSizeL (SupportsProtocol.hs:102)
  ```

- Body stage:
  `../cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:148-152`:
  `actualBodySize == bhviewBSize ?! WrongBlockBodySizeBBODY`, where `actualBodySize = bBodySize …`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:590-591`,
  `BS.length . serialize' v . encCBORGroup`).

Impact: an adversarial slot leader can produce a KES/VRF-valid header declaring an oversized body
(and supply a matching body up to the mux/batch caps): stock nodes reject at header validation;
bean adopts past k and re-serves it — accept-divergence / chain-split exposure, plus bounded memory
amplification (bounded by per-channel ingress caps ≈462 KiB and the 256 MiB batch cap). A
wrong-declared-size body that still matches `block_body_hash` passes bean and fails stock
(`WrongBlockBodySizeBBODY`). Confidence: high (absence exhaustively grepped; exploitability gated on
adversarial leadership).

Remediation shape: enforce declared ≤ `maxBlockBodySize` in `HeaderValidator`; compare declared vs
recomputed segment length where segments materialize (`BlockView`).

### AR4-03 — Chain-invalid txs skip most UTXO-rule checks ✅✅

Bean side — `ledger-conway/.../LedgerValidator.java:559-563`:

```java
if (!blockTx.valid()) {
  applyInvalid(blockTx); // chain-invalid: collateral is consumed, not the inputs
  return;
}
requireInputs(tx);
```

Everything after the early return is skipped for `is_valid=false` txs: `requireInputs`,
`requireWitnesses`, withdrawals-drain, conservation, `requireMinUtxo`, `requireNetwork`,
`requireBodyNetworkId`, governance checks.

Upstream ground truth (pinned) —
`../cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:336-384` runs,
unconditionally and before any validity split: `validateOutsideValidityIntervalUTxO` (:336),
`validateInputSetEmptyUTxO` (:345), `feesOK` (:348), `validateBadInputsUTxO utxo allInputs` where
`allInputs = spend ∪ coll ∪ ref` (:333,:352), value conservation (:355), output-too-small/too-big
(:362,:366), bootstrap attrs (:369), three wrong-network rules (:374-380), `maxTxSize` (:383). The
`isValid` split happens later (phase-2 application), not before these rules.

Impact: a chain-invalid tx whose regular/reference inputs do not exist consumes its collateral in
bean while invalidating the whole block upstream — accept-divergence on follow (adversarially gated)
plus mempool admission divergence. Bean itself documents the allInputs shape in a comment at
`LedgerValidator.java:668-674` but applies it only on the valid branch. Confidence: high.

### AR4-04 — Post-handshake dribble DoS pins the entire inbound surface ⚠️

Agent-traced end-to-end (not re-read by the lead):

- All three responder loops block on untimed receives:
  `network-protocols/.../chainsync/ChainSyncResponder.java:124`,
  `.../blockfetch/BlockFetchServer.java:108`, `.../keepalive/KeepAliveServer.java:55`.
- Post-handshake the only bound is `SO_TIMEOUT`, which restarts on any read returning ≥1 byte
  (`node-diffusion/.../RelayServer.java:767` — the file's own BEAN-AR-20260818-03 comment explains
  this trap). The 30 s total budget (`RelayServer.java:118`) is fully consumed inside
  `HandshakeServer.respond` (`RelayServer.java:755-762`); nothing total-deadline exists afterwards.
- Attack: connect → propose a valid version → dribble 1 byte every <300 s into a never-completed
  SDU. No SDU completes, so reassembly caps never trip; steady-state timeouts never fire because
  bytes keep arriving. Each connection pins a global slot + per-IP slot + ingress virtual thread.
  `MAX_CONNECTIONS_PER_IP = 32` (`RelayServer.java:88`) × 8 source IPs = all 256 slots
  (`RelayServer.java:79`). `TxSubmission2Server.java:390-392` deliberately reports
  `deadIngest=false` for a never-fed session, and the dribbler owes no reply anywhere.

Impact: permanent inbound-surface exhaustion (eclipse assist + refusal of legitimate peers) at
trivial bandwidth; no crash, no consensus effect. Confidence: high on mechanism (agent traced both
timeout paths); single-source bounded by the per-IP cap.

Remediation shape: carry the connect-budget pattern past handshake — an absolute complete-SDU
deadline on the bearer until steady state, mirroring ouroboros per-state time limits.

### AR4-05 — Push-secret gate enforces one rule; no commit-time scan ✅

- `scripts/check-push-secrets.sh:67`: `BLOCKING_RULES="uuid-api-key-in-context"` — PEM/AWS/generic
  API-key/skey-blob shapes in a pushed range publish with a count only. The rule itself is
  context-gated (UUID beside keyword wording within 40 chars, same line) and evadable by formatting.
- `scripts/secret-scan.sh:5-9` + hooks: scanning runs tree-wide over tracked files at push time;
  there is no commit-time gate, and `--no-verify` / hook-less clones bypass everything client-side.
- Context: a live unrotated PoolTool API key sits in history by documented owner decision
  (`check-push-secrets.sh:20-50`, `.gitleaks.toml:3-16`). This finding concerns the gap between the
  gate's name and its guarantee, not an accidental defect. Server-side pre-receive or key rotation
  is the only control that ends the exposure.

---

## Medium findings

**AR4-06 ⚠️ Storage read-back integrity is absent.**
`storage/Segment.java:36-40,507-554` — segment records carry no CRC over payload;
`ImmutableDb.read()` (:506-525) never recomputes Blake2b(header) against stored bytes;
`UtxoRun.open()/get()` never validate index sortedness, so a flipped key byte silently misroutes
binary search to ABSENT with no alarm. Contrast `EbTxStore` (per-record CRC32 + torn-tail truncate).
Impact: silent disk bit-rot propagates forever — corrupt block bytes re-served byte-for-byte to
peers; UTxO lookups misclassified locally. Confidence: high (direct reads).

**AR4-07 ⚠️ Dialled-duplex responders do not collapse the connection on violation.**
`node-diffusion/N2nResponders.java:140-151` starts ChainSync/BlockFetch servers on bare
`Thread.ofVirtual().start(...)` with no `mux.close()`; the inbound path wraps them in
`startResponder`, whose `finally { mux.close(); }` implements the MUX-W2 teardown
(`RelayServer.java:628-643`). The asymmetry is acknowledged in comments
(`TxSubmission2Server.java:339-344`) but applies equally to the essential protocols on dialled
links. Impact: one malformed message kills our service toward a peer while the bearer stays healthy
— repeatable per redial at one-message cost; nothing reconnects, nothing re-bans.

**AR4-08 Praos nonce checkpoint write is not durable.**
`consensus/PraosNonceCheckpoint.java:156-173` — temp file not fsynced before `ATOMIC_MOVE`,
directory not fsynced after (contrast `Manifest.writeAtomicRaw`, `VolatileFragmentStore.write`,
`ImmutableDb.writeIndex`). `readForResume` treats absent-as-OK → silent snapshot-seed fallback
after power loss: the exact η-divergence hazard class the strict reader exists to catch (#78
family).

**AR4-09 Memory amplification cluster.**
(a) `network-protocols/.../blockfetch/BlockFetchClient.java:41` — batches buffer up to 256 MiB of
raw bytes before any verification, with no cross-session sum; N concurrent followers × 256 MiB vs
the documented `-Xmx3g` box. (b) `node-app/.../sync/HttpChunkSource.java:72` — unbounded
`ofByteArray()` buffering from mirrors its own javadoc calls "untrusted plumbing". (c)
`crypto-ffi-sodium/SodiumBlake2b.java:73-87`, `SodiumEd25519.java:87-102` — per-thread native
scratch grows to the largest-ever message and is never reclaimed while the pool thread lives (slow
native-memory pressure per adversarial-but-valid payload).

**AR4-10 `Ed25519BatchNative.verifyBatch` converts fatal Errors into ordinary exceptions.**
`crypto-ffi-sodium/Ed25519BatchNative.java:126-130`:

```java
} catch (RuntimeException e) {
  throw e;
} catch (Throwable t) {
  throw new IllegalStateException("ed25519_batch_verify downcall failed", t);
}
```

also wraps `OutOfMemoryError`/`StackOverflowError`; the arena allocation is `(long)PK_LEN * n` with
caller-chosen batch size. Generic upstream `catch (RuntimeException)` handlers may then
log-and-continue where fail-fast is required.

**AR4-11 Ledger state drift paths.**
(a) `ledger-conway/LedgerState.java:1944-1946` — enacted treasury-withdrawal totals summed in plain
`long`; two ≥2^63 coins wrap ≤0 → early return → withdrawal silently does nothing (same uint64-sum
class already fixed in `Governance.decodeTreasuryWithdrawals` via BigInteger). Gated: upstream
RATIFY refuses withdrawals exceeding treasury, but bean's books then diverge from any node that did
apply them. (b) `Enact.java:74-82,90-97` — unknown pparam-change keys map to `-1` and are dropped,
values copied with no shape validation; upstream fails proposal decode instead. Monitor/gated
enactment path today.

**AR4-12 N2C socket permission failure serves anyway.**
`node-app/.../localclient/NodeToClientServer.java:139-146` — chmod-to-0600 on the
tx-submission/state-query Unix socket is best-effort; on failure it logs and continues serving.
Unauthenticated local surface left world-accessible on multi-user hosts. Should fail closed
(compare `MithrilSignerKeyStore.writeOwnerOnly`, which creates at 0600 via POSIX attributes).

**AR4-13 Byron OBFT latent trio (unwired today).**
`ledger-byron/ByronObft.java:306-317` — `parse()` has no try/catch: malformed CBOR throws past the
`Malformed` verdict (the defect class already fixed for Conway in `HeaderValidator.decodeHeader`).
:192-194 — the EBB arm returns `Valid` for any tag-0 blob (no epoch-boundary position, body-proof,
or prev-hash checks). :63-75,:282-289 — heavyweight delegation supersession untracked (a
re-delegated genesis key verifies forever). No production caller yet; must close before
from-genesis wiring or it becomes a crash/graft surface.

**AR4-14 Architecture edges and gaps.**
(a) `consensus/build.gradle.kts` depends on `:network-protocols` for wire/domain types
(`ConsensusProtocol.java:19`, `EbForge.java:19-20`) — an ungated upward edge into the network
layer. (b) Consensus simultaneously consumes storage SPIs + ledger + network
(`UtxoBlockDiff.java:23-24`, `CandidateFragment.java:20`, `SnapshotUtxoLsm.java:30`) — de-facto
second composition root beside node-app. (c)
`node-app/src/test/java/com/zw3rk/bean/node/ArchitectureTest.java:96-165` guards only two
boundaries (ledger-conway↛consensus; sodium-consumer manifest); no general ledger↛network or
diagnostics↛internals rule survives the ArchUnit rewrite. (d)
`com.tngtech.archunit:archunit:1.3.0` declared (`node-app/build.gradle.kts:34`), imported by zero
sources — dead dependency surviving that rewrite. (e) Zero logging framework in main sources: 633
`System.out|err` sites (FullNodeMain 98, MultiPeerFollower 48, ProducerWiring 44); slf4j is
test-classpath-only (`node-app/gradle.lockfile:26`); 4 `printStackTrace` sites
(`NodeFollower.java:872,1090`; `ReorgCoordinator.java:183,236`).

---

## Low findings (condensed)

| ID | Where | Issue |
|----|-------|-------|
| L-01 | `crypto/OperationalCert.java:47` | NPE on null `coldSignature` (known audit CRYPTO-5); bare NPE at CBOR-decode boundary instead of diagnosable error |
| L-02 | `crypto/Ed25519.java:85-98` | backend-latch check-then-act race allows mid-run backend swap |
| L-03 | `cbor/CborReader.java:174-182,500-504` | zero-copy slices alias source segment; retention past buffer reuse corrupts silently (type-system-unenforced) |
| L-04 | `cbor/CborWriter.java:27-30` | cannot assert canonical map ordering; txid correctness rests on every caller (currently safe: hashes use original bytes, `ConwayTx.txId` ≈:1070) |
| L-05 | `crypto-ffi-sodium/BlsVote.java:242-253` | demo vote keys derivable from public pool ids (upstream `FIXME: REMOVE THIS`) — forgeable demo votes by construction |
| L-06 | `lode/reports/…07-crypto.md:34,46`, `lode/decisions/0008:16` | stale docs describe deleted `SchnorrBip340Native` incl. its fixed FFM bug |
| L-07 | `network-mux/MuxChannel.java:524,566-576` | legal-depth nesting bomb grows ~512 KiB cursor state per receiving channel |
| L-08 | `RelayServer.java:934-937` | violation classification by message substring ("channel 0 closed") bypasses ProtocolViolationLog; use a typed sentinel |
| L-09 | `ChainSync.java:204-208` | RollForward header copied before MAX_HEADER_BYTES rejection (bounded by ingress cap) |
| L-10 | `RelayAuth.java:278` | untimed pre-auth receive in published API recreates BEAN-AR-20260818-03 class; documented RELAY-8 no-channel-binding MITM window stands |
| L-11 | `LeiosRelayStore.java:73-77,112-113` | demo EB store/notification log grow without bound (upstream-driven) |
| L-12 | `SlotClock.java:36-43` | negative slots before systemStart assumed-unenforced; Duration.multipliedBy overflow ArithmeticException for absurd slots |
| L-13 | `ForgeLoop.java:872-888` | leader-VRF cache hit trusts frozen σ from schedule (self-orphan/telemetry only) |
| L-14 | `MultiPeerSelection.java:152-156,254-296` | flag-gated fork-choice deviations (equal-height abandon; staleForkReanchor ENFORCE) — safe only while gating holds |
| L-15 | `MetricsServer.java:87-94,102` | 500-body leaks exception strings to scrapers; `setExecutor(null)` single dispatcher, slowloris-shaped |
| L-16 | `ProtocolViolation.java:53-55` | log injection via unsanitized peer-controlled detail concatenated into log lines |
| L-17 | `MithrilArchive.java:156` | tar writes follow pre-planted symlinks (entry-name traversal checked; NOFOLLOW missing) |
| L-18 | `MithrilAggregatorClient.java:196-207` + `MithrilFetchPolicy.java:78-94` | resolve-validate-then-dial TOCTOU (DNS rebinding; blunted by HTTPS + hostname cert match) |
| L-19 | `LedgerCheckpointStore.java:124-136` | predictable `.tmp` written via plain `Files.write`; CREATE_NEW/NOFOLLOW hardening not applied (integrity-only surface) |
| L-20 | god classes | `MultiPeerFollower` (5182 ln), `FullNodeMain` (4753), `Mempool` (3145), `LeiosProducerService` (2977) — change-isolation risk |
| L-21 | `cbor/CborDiagnostic.java` | public type in published module referenced only by its own test (suspected dead API) |
| L-22 | repo residue | orphan tracked dirs outside Gradle: `lode/` (321 files incl. `lode/research/crypto/EcdsaRef.java`), `cddl/` (7 specs); empty husks of removed code (build residue only): bean-commons, bean-wallet, dex-pending, kalxas-chain-adapter/model, node-ops-forge/perf/tools, relay-app, relay-runtime, sentry-* |

## Refuted during verification

Both refutations came from pinning subagent claims against the sibling checkouts; both are recorded
so future passes do not re-litigate them.

**R1 — "Forged `hbBodySize` omits the outer CBOR array header" — REFUTED.**
The candidate claim was that bean's `BlockBody.size()` (`ledger-conway/BlockBody.java:38-43`, sum
of the four segment lengths) and the Dijkstra arm (`ForgeLoop.java:1082-1085`) under-declare vs
upstream. Upstream ground truth:
`../cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:590-591` —

```haskell
bBodySize :: forall era. EraSegWits era => ProtVer -> TxSeq era -> Int
bBodySize (ProtVer v _) = BS.length . serialize' v . encCBORGroup
```

and `../cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxSeq.hs:156-159` —

```haskell
encCBORGroup (TxSeq' _ bodyBytes witsBytes metadataBytes invalidBytes) =
  encodePreEncoded $ BSL.toStrict $ bodyBytes <> witsBytes <> metadataBytes <> invalidBytes
```

i.e. `bBodySize` is exactly the length of the four-segment concatenation with **no** outer header.
Bean matches upstream byte-for-byte; the regression pin
(`consensus/.../Regression_respin_rb_nonsegwit_body.java:100`,
`block_body_size = raw body byte length`) is correct as written.

**R2 — "Native timelock `invalid_hereafter` off-by-one (bean `<=` vs upstream strict `<`)" — REFUTED.**
`ledger-conway/NativeScript.java:104-106` accepts `validityEnd <= h.slot()`. Upstream
`../cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:270-272,289`:

```haskell
ltePosInfty :: StrictMaybe SlotNo -> SlotNo -> Bool
ltePosInfty SNothing _ = False -- ∞ > j
ltePosInfty (SJust i) j = i <= j
...
RequireTimeExpire lockExp -> txExp `ltePosInfty` lockExp
```

Upstream also permits equality (the `(Expire < …)` display text is historically misleading). Bean's
comparison is exact; `InvalidBefore` likewise matches (`lteNegInfty i (SJust j) = i <= j`).

## Context (informational, not defects)

- **sentry-\* and node-ops-\* contain zero source** — only stale gitignored `build/` artifacts of
  removed code (`IngestServer`, `ClickHouseSink`, dex-order sinks). Absent from
  `settings.gradle.kts`. Consequence: ingest authentication / event validation / spool handling are
  unauditable because there is nothing to audit; delete the residue or re-home the subsystem with a
  security design.
- **Key custody compliance holds at HEAD**: `git ls-files` empty under `keys/`, `devnet/`, `wallet/`;
  `.gitignore:33-34` pins `/keys/` and `*.skey`; keys dir is 0700 with an explicit NEVER-COMMIT
  README. The tip-sink API key prefers env over CLI to stay out of `/proc/<pid>/cmdline`
  (`NodeConfig.java:492-498`) and is never logged.
- **Metrics posture**: opt-in `--metrics-port`, loopback default, loud off-box warning
  (`FullNodeMain.java:1061-1079`); bounded-cardinality peer labels with correct Prometheus escaping.
- **CI uses no secrets** and bans `curl | sh`; buildSrc/Gradle use strict lockfile mode everywhere;
  publication fails closed (HEAD-bound `-PbeanCutSha`, pinned staging repo, family allowlist).
- **Module boundary hygiene**: `settings.gradle.kts` matches the README's exact 18-project list;
  inter-module dependency graph is a clean DAG; node-diagnostics visibility gates are real
  fail-closed checks (27 public types accounted) and the external-consumer fixture proves zero
  compile-classpath leak.

## Done well

- **CBOR decoder hardening** (iterative skipValue with heap work-stack + 65 536-depth backstop,
  overflow-safe length math, reserved additional-info rejection, strict UTF-8) — exemplary.
- **FFI discipline**: every copy bounds-checked before downcall; VRF ABI sizes queried and pinned;
  per-call confined arenas on virtual threads; zeroization of seed/SK/IKM buffers throughout.
- **Money arithmetic**: unsigned-BigInteger conservation, `Math.addExact` guards, tiered ref-script
  fee over exact rationals, regression pins for every past overflow.
- **Storage crash-tail hygiene**: torn-tail truncate + force on open, sealed segments demand
  complete tails, atomic sidecars with file+directory fsync, traversal-checked run names.
- **Pre-auth mux hardening**: protocol-id allowlist per bearer type, length-vs-cap before
  allocation, per-protocol reassembly ceilings, fatal teardown on framing faults.
- **Test culture**: ~6655 tests, 0 `@Disabled`, environment skips centralized via
  junit-permitted-skips + evidence gate, adversarial-CBOR and incident-keyed regression suites; the
  integration-suite wiring gate now catches dead suites (commit `749d8dc88` fixed one).

## Recommended fix order

1. **AR4-02** — receive-side size enforcement (declared ≤ maxBBSize in `HeaderValidator`; declared
   vs actual at `BlockView`). Small, closes an accept-divergence class outright.
2. **AR4-01 + AR4-03** — DRep deposit/refund equality arms; unconditional pre-split UTXO-rule
   application for chain-invalid txs. Each needs golden vectors against the pinned cardano-ledger.
3. **AR4-04** — absolute post-handshake bearer deadline (steady-state progress requirement).
4. **AR4-06** — storage read-back checksumming/hash re-verification + index sortedness assertion.
5. **AR4-08, AR4-12** — fsync the nonce checkpoint; fail closed on N2C chmod failure.
6. **AR4-07** — route dialled-duplex responders through the same mux-collapsing wrapper.
7. **AR4-05** — expand blocking rules or move enforcement server-side; rotate the PoolTool key.
8. **Hygiene** — delete husk/orphan residue (L-22), add ledger↛network boundary rule, adopt a
   logging facade, remove dead archunit dep.

## Coverage & caveats

Fully read by the lead: `LedgerValidator.java` (cert-deposit, invalid-branch, phase-2 regions),
`NativeScript.satisfied`, `BlockBody`, `ForgeLoop` body-size region, `HeaderValidator` field-6
region, `check-push-secrets.sh`, plus all upstream excerpts cited above. Agent coverage:
all of cbor/crypto/crypto-ffi-sodium main sources; network-mux complete, handshake/chainsync/
blockfetch/txsubmission2/keepalive complete, RelayServer + InboundN2nListener complete,
node-diffusion follow/duplex/auth paths; LedgerValidator/DijkstraLedgerValidator/CekMachine/Ratify*/
governance math complete, ConwayTx cert/proposal decode; ledger-byron mains, consensus header/
VRF/KES/leadership/storage-engine cores; MetricsServer, Mithril fetch/custody stack,
secret-scanning scripts, shutdown ordering.

Not audited in depth (residual risk): plutus-uplc flat-decoder internals and BLS/bitwise builtins
(3095 files), ScriptContextBuilder full TxInfo construction, consensus `leios/*` research layer
beyond demo stores, peer-selection remainder, mempool concurrency, devnet/dist/snapshots contents,
and ~84 unsampled `catch (Throwable)` sites.

All claims here are static-analysis findings: none were reproduced by running the node. Upstream
pins cite sibling working trees at the revisions listed under Method; if bean's spec pins move, the
✅✅ labels should be re-checked against the new revs before acting on remediation ordering.



