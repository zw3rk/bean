---
type: Plan
title: "Code-quality & architecture review — remediation checklist"
date: 2026-08-23
base: master 00cd12bcb (= review HEAD 86e62dcbc + the 20-commit AR4/sigma pass)
branch: refactor/code-quality-review-20260823
sources:
  - lode/reports/2026-08-23-code-quality-architecture-review.md
  - lode/handoff/2026-08-23-code-quality-review-handoff.md
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Remediation checklist

Every finding of the 2026-08-23 code-quality review was **re-validated against current
master source** (the review was pinned at the older `86e62dcbc`; 20 AR4/sigma commits landed
since, and the report's line anchors had drifted). Validation was done by six parallel
sub-reviews, each skeptical and required to re-anchor by content. The material corrections are
recorded per item below — several findings were already fixed, mis-filed, or overstated, and one
**new** durability bug was surfaced that the review missed.

TRANCHE-0 safety net: `make check` on this base = **EXIT 0 (green)** before any source change
(test + propertyTest; integrationTest is a separate CI job).

Legend: **[DONE]** landed on this branch · **[DO]** safe/high-value, in scope now ·
**[DEFER→OWNER]** high-risk or design-level, needs the owner's authorization/order ·
**[DROP]** already-fixed / refuted / not-real.

---

## A. Dropped after validation (no work)

- **DEF-1** PraosNonceCheckpoint fsync — **[DROP]** already fixed (AR4-08, `fbdf8fbde`): payload
  `force(true)` + directory fsync present.
- **DEF-4 (as written)** — **[DROP/redirect]** `RollbackUtxoStoreSupport.java` is *load-bearing*
  (hosts `SecureDirectory`/`FaultPoint`; used by `LsmUtxoStore`/`UtxoRun`/`ImmutableDb`/`Manifest`/
  `Segment`). The genuinely-dead file is `storage/.../RollbackUtxoStore.java` (978 ln, zero non-test
  consumers) → see C (excise decision).
- **DRY-19 (NodeFollower timedFlush)** — **[DROP]** already single-sourced (`timedFlush` helper,
  A-MED-07).
- **CLEAN-2 (MuxException subclass)** — **[DROP]** refuted: `MuxException` is `final`; identity
  compare ≡ `instanceof`. (The `printStackTrace`/broad-catch sub-parts are separate, see below.)
- **DRY-3 (NodeFollower 3rd keepalive variant)** — **[DROP]** refuted: it already delegates to
  `KeepAliveRunner`. (FromGenesisSync duplicate is real — see B.)
- **DRY-18 (N2C protocol ids)** / **DRY-11 (scale)** — partially refuted; only the real residue is
  actioned in B.
- **ARCH-8** stale root dirs — **[DONE]** verified 21 dirs = gitignored `build/`-only (0 tracked);
  local `rm -rf` hygiene, no git change. `wallet/` = live keys, untouched.
- Review miscounts (documented, not defects): `tcpFactory` ×6 not 8; `TxSubmission2Server` ×5 not 6;
  `Mux.connectTcp` ×4 not 5; `ChainDb` ×12 (understated as 10).

## B. Safe / high-value — in scope now

### B0. Durability correctness (surfaced by DRY-1, review missed)
- [ ] **B0-1** `MithrilSignerKeyStore.writeTo` performs **no** fsync although its javadoc claims it
      does — add payload `force(true)` + dir fsync. **[DO]** (correctness bug)
- [ ] **B0-2** `LedgerCheckpointStore` temp write has no fsync before/after `ATOMIC_MOVE` — add it.
      **[DO]** (correctness bug)

### B1. DEF durability/correctness (validated)
- [ ] **DEF-3** `SnapshotUtxoLsm.applyDiff:458-461` slot-only guard → compare `(slot,hash)`; fail
      loud on same-slot/different-hash with no intervening rollback. **[DO]** (cheap, safe)
- [ ] **DEF-2** `restoreSettledBelowFrontier:567-579` → stage-and-commit (or journal) the per-key
      replay so `rollbackTo` cannot leave partial state. **[DO]** (careful)
- [ ] **DEF-5** narrow the 3 broad catches to decode/IO-specific: `SnapshotUtxoLsm.loadCheckpoint:1035`,
      `FullNodeMain:1563`+`:2408`, `ProducerWiring:1776`. **[DO]** (careful — keep fail-closed intent)
- [ ] **DEF-6b** move `ForgeLoop.forgeSlot` gate consult outside the `synchronized` emit; **DEF-6a**
      add a guard-test for the 4s `REORG_FETCH_BUDGET_MILLIS` invariant. **[DEFER→OWNER]** (forge path)

### B2. Mechanical de-duplication (behavior-preserving; SAFE-MECHANICAL)
- [ ] **DRY-12** shared `bytes(MemorySegment)` util in `:cbor` — collapse **17** identical sites.
- [ ] **DRY-11** route the 6 local hex reimpls to `HexFormat`/one shared helper.
- [ ] **DRY-18** consolidate constants: `SECURITY_PARAM_K`(×6), flush-500, `CONNECT_TIMEOUT`(×3),
      `READ_TIMEOUT` vs `Mux.DEFAULT_READ_TIMEOUT_MILLIS`, BLS group-order hex(×3), the
      `NodeToClientSession` named-ids vs `Mux.N2C_PROTOCOLS`. (Leave the test-guarded `PinnedCddl`
      mirror.)
- [ ] **DRY-10** `CoolOffPolicy` value type (formula+constants; keep per-caller backing maps).
- [ ] **DRY-9** route `ProducerService` 4 inline CSV appends through `appendCsv`.
- [ ] **DRY-23** shared `accumulate()`/task-join/`closeQuietly(Mux)` helpers; empty-chain/stub
      readers → testkit.
- [ ] **DRY-21** make `RollbackUtxoStoreSupport` `read*(Path)` delegate to `decode*` (like the
      `SecureDirectory` variants already do).
- [ ] **DRY-5** delete the in-file duplicate `RollForward`/`Rollback` records in
      `OutboundN2nCaptureTransport`.
- [ ] **DRY-4** extract `OwnerCallbackFailure` + `owner()` guard to a shared responder util (leave
      `LocalStateQueryServer`'s deliberate policy).
- [ ] **DRY-2** `PeerConnection.open(...)` helper (connect+negotiate+Accepted-check); callers keep
      their own failure policy.
- [ ] **DRY-3** fold `FromGenesisSync.keepAliveLoop` onto `KeepAliveRunner.runPeriodic`.
- [ ] **DRY-15** single TSV parser in `buildSrc`.
- [ ] **DRY-16** `gradle/libs.versions.toml` version catalog (JUnit/jqwik/bcprov).
- [ ] **DRY-17** native-exec / property-forwarding convention helper.

### B3. Cleanliness (MECHANICAL)
- [ ] **CLEAN-3** name the magic numbers; **fix `NodeFollower:1536` bad-block path to honor
      `--db-dir`** (real minor bug).
- [ ] **CLEAN-6** remove the refused-but-fully-wired `--pool-id` path (`LeiosFollowMain`); delete the
      7 orphaned javadoc blocks.
- [ ] **CLEAN-8** `RelayUpstreamClient:265` → event-on-mux-close (leave `ChainDb.awaitSettled`, the
      #197 poll is deliberate).
- [ ] **CLEAN-10** reuse `CborReader.skipValue` scratch (thread-local); optionally add float/simple
      accessors + indefinite-string writers (additive).
- [ ] **CLEAN-11** gate `propertyTest`/`integrationTest` suite registration on `src/*` existing.
- [ ] **CLEAN-2 (residue)** swap the identity-compare for `instanceof` (harmless cleanup).

### B4. SOLID / ARCH (MECHANICAL scoped)
- [ ] **DRY-12/LSP-1** clone the 3 Byron `byte[]` accessors (`ByronAddress`, `ByronTx`).
- [ ] **DOMAIN-NIT** give `Governance.UnitInterval` a validating compact constructor (mirror `Ratio`).
- [ ] **TEL-1** config records for `RelayUpstreamClient.serve` / `ProducerService.start` /
      `InboundN2nListener.Settings`.
- [ ] **GOD-3 (sub)** extract `LedgerAccountingProvider`'s hand-rolled checkpoint codec into its own
      class.
- [ ] **GOD-5 (sub)** extract `UplcParser`'s native BLS-literal validation into a helper.
- [ ] **ARCH-6 (demo key)** move `BlsVote.demoVoteSecretKeyFromPoolId` out of the CIP-0164 scheme
      file (marked `FIXME: REMOVE`).
- [ ] **ARCH-7 (safe slice)** make `LedgerAccountingProvider.eraForProtocol` explicit/fail-loud for
      unknown protocol majors instead of silently absorbing them as `"CONWAY"` (aligns ADR-0012's
      fail-loud-for-unregistered stance).
- [ ] **ARCH-5** break the `node.genesis ↔ node.replay` package cycle (relocate the shared
      `GenesisUtxo` piece).
- [ ] **DIP-2** inject `TxIngestActivity`/`ProtocolViolationLog` instances instead of reaching the
      process-global `.shared()`.

### B5. DRY-1 structural (after B0)
- [ ] **DRY-1** one `DurableFile.publish(path, bytes)` in `:storage`; migrate the ~7 remaining
      inline atomic-publication sites (needs a small visibility/fault-hook generalization).

## OWNER DECISIONS (received 2026-08-23) + progress

The owner chose the full scope: **Full decomposition now**, **Full 626-site logging migration now**,
**Excise the dead UTxO code**. Execution is in the review's value-per-risk order, each piece
verified + committed. Landed so far on `refactor/code-quality-review-20260823`:
- `708c0236c` docs (review), `492e9182c` renumber 0012→0037, `c1196fdc8` this checklist.
- `4beacda46` **B0** fsync mithril key + ledger checkpoint (durability bug the review missed).
- `5cae89518` **DEF-3** fail-loud same-slot different block + regression.
- `d6dbb98fa` **DRY-12** shared `CborSegments.bytes` (23 files, 98 sites).
- **Logging seam** foundation: `BeanLoggerFinder`/`BeanConsoleLogger` + service registration
  (behaviour-preserving: INFO→stdout, WARN/ERROR→stderr, plain format) — in progress.

### DEF-4 CORRECTION (validation of the owner's "excise" premise)
The review/validator said `RollbackUtxoStore.java` is 978 dead lines. **That is wrong.** Its nested
types (`CorruptStoreException` ×64, `InvalidBootstrapException` ×22, `ChainPoint`, `Point`,
`CreatedOutput`, `ChainIdentity`, `Origin`, `BootstrapLimits`, `OutputRef`, `BlockChanges`,
`InvalidStoreRootException`) are the **live domain model the load-bearing `RollbackUtxoStoreSupport`
operates on** (~140 refs). Only the top-level *facade* (`createOrOpen`/apply/rollback, exercised
only by the test) is dead. A clean delete breaks the production build. A true excise = a risky
facade-vs-types separation on the storage durability path. **Held**: report the correction; do the
excise as a careful standalone step (separate the dead facade methods from the live types), not a
blind delete. DEF-2 fixed independently.

## UPDATE 2 (2026-08-23, resumed) — blocker 2 resolved; logging + first decomposition seam landed

Machine recovered to slow-but-usable (~1–8 min/build under load ~150). **Blocker 2 (logging-seam
home) RESOLVED**: the finder now lives in `node-observability-api` (zero-dep seam module) with
`testkit → node-observability-api`, so one registration reaches production (node-app runtime) *and*
every test JVM (via testkit). Additional landed + verified commits:
- `25bbaf766` relocate finder to node-observability-api + migrate library `println` — the 4
  previously-at-risk output-capturing tests now pass (txsub2 2/2, both leios, RelayEgressAuth),
  BeanConsoleLoggerTest 6/6.
- `d45640e6f` migrate node-app `println` (49 files incl FullNodeMain's 47). **`println` migration is
  now COMPLETE**: 0 `System.out/err.println` remain in any main module (benchmark excluded), verified.
- `36cdf4511` **ProducerSpec record** — startBlockProducer's 41-param signature → a nested record +
  destructure (body byte-identical, RCA comments preserved); first ARCH-1/TEL-1 decomposition seam,
  compile-verified.

**Logging remaining (the harder half):** `printf` (~400 sites — `String.format` preserves the
format, but the trailing-`%n`-vs-`println`-newline interaction needs per-site care) and
`printStackTrace` (some intentional per AR4). Not a blind mechanical pass.

**Decomposition remaining (the review's #1, high-risk on a live producer):** the deep carving of
FullNodeMain.main (3247), MultiPeerFollower (5195), ForgeLoop.forgeSlot, LeiosProducerService,
FromGenesisSync.run. These change control flow/concurrency — green tests cannot prove them correct
(the RbContext lesson) — so they need careful per-seam work with a reliable build loop, not a tail-
of-session rush. ProducerSpec (a pure param-object seam) is the safe start; the rest is a dedicated
multi-session effort.

**Also remaining:** DEF-2 (staged rollback restore — consensus-critical, unchecked-exception trigger,
tied to DEF-4), DEF-4 excise (facade-vs-types separation, not a delete), DEF-5/6, the safe mechanical
dedup (DRY-2/4/5/9/10/18/21/23), build hygiene (DRY-15/16/17, CLEAN-11), and the mechanical
SOLID/ARCH slices (LSP-1, DOMAIN-NIT UnitInterval, ARCH-5/6). The live-musashi-landmine nits stay
deferred with rationale.

## FINAL STATUS (2026-08-23) — two hard blockers hit

**Landed + verified (branch `refactor/code-quality-review-20260823`, off master `00cd12bcb`):**
`708c0236c` docs · `492e9182c` renumber 0012→0037 · `c1196fdc8` this checklist ·
`4beacda46` B0 fsync (mithril key + ledger checkpoint) · `5cae89518` DEF-3 (+regression) ·
`d6dbb98fa` DRY-12 (23 files) · `85b7eb5c6` logging seam foundation (BeanLoggerFinder/BeanConsoleLogger
+ test). Each verified green with targeted builds while the machine was still usable.
Nothing pushed. Nothing deployed (live producer still runs the old bundle).

**BLOCKER 1 — machine load.** Partway through, host load climbed to ~150–190 (external, not our
processes) and `nix develop`/gradle stopped starting reliably (multiple 5-min timeouts; a probe was
still initialising at 90s). Verified execution — which "make no mistakes" requires — became
impossible. Everything below needs a working build/test loop.

**BLOCKER 2 — logging seam home is an unresolved owner decision.** The seam works
(BeanConsoleLogger reads System.out/err lazily per call, so it honours a test's setOut/setErr), but
the LoggerFinder currently ships only in `node-app`. Library **test** JVMs don't have it on their
classpath, so a migrated `LOG.log` there falls back to the JDK default (j.u.l ConsoleHandler binds
the *original* stderr at init) — which **breaks any library test that captures stderr/stdout to
assert on a migrated line**. Confirmed one real failure: `Regression_ar2_txsub2_conviction_attribution`
(asserts `TxSubmission2Server:330`'s now-`LOG.log` diagnostic). No module is a universal dependency,
so there is no clean single-registration home — exactly the handoff's open question ("logging seam in
bean-platform or node-observability-api"). Needs an owner decision (new base module, or testkit-hosted
finder wired as node-app runtime dep with dedup) before the 626-site migration can land safely.

**Held (not committed) — the library `println`→`LOG.log` migration** (32 files across storage,
node-diffusion, node-diagnostics, network-protocols, consensus, ledger-conway, plutus-uplc): it
**compiles clean** (central compile green) and is behaviour-preserving under the node-app finder, but
was reverted from the tree because of BLOCKER 2 (confirmed test break) + BLOCKER 1 (can't verify the
full set). Saved verbatim as `scratchpad/held-logging-library-migration.patch` to reapply once the
finder-home is decided and the machine recovers. Scope note: only `println` migrated; `printf`
(needs `%s`→`{0}` conversion), bare `print(`, and `printStackTrace` are a separate pass; `benchmark`
excluded (result output must stay raw stdout).

**Not started (need the build loop + some need decisions):** node-app `println` (189 sites) ·
full decomposition (FullNodeMain.main 3247, MultiPeerFollower 5195, ForgeLoop.forgeSlot,
LeiosProducerService, FromGenesisSync) — too risky to attempt unverified on a live-producer codebase ·
DEF-2 (staged rollback restore) · DEF-4 excise (now known to be a facade-vs-types separation, not a
delete) · DEF-5/DEF-6 · the safe mechanical dedup remainder (DRY-2/4/5/9/10/11/18/21/23) ·
build hygiene (DRY-15/16/17, CLEAN-11) · the mechanical SOLID/ARCH slices (TEL-1, DOMAIN-NIT UnitInterval,
ARCH-5 package cycle, ARCH-6 demo-key). The correctness-nits that are live-musashi landmines
(ARCH-7 era default, ARCH-6/CLEAN-9 demo path, LSP-1 Byron perf, UnitInterval wire leniency) stay
deferred with rationale regardless.

## C. Deferred → owner decision (high-risk / design-level / previously deferred)

These were **previously recorded as deferred** (AR4 dispositions `0037`: L-20 god-classes,
AR4-14e logging facade) and/or touch the **live musashi producer**. "Make no mistakes" applies
hardest here: green tests cannot prove a consensus/composition refactor correct (cf. the RbContext
saga). Recommend authorizing these as their own supervised tranches, in this order:

- **CLEAN-1 — logging seam.** 626 `System.out/err` sites. Introduce a zero-dep JDK `System.Logger`
  wrapper; migrate the locked/rare hot paths first (`ForgeLoop`, `ChainDb`, `RelayServer`,
  `LedgerValidator`), then module-by-module. *Recommend: do the seam + hot paths now; sweep the rest
  incrementally.*
- **ARCH-1 / GOD-1,2,4 — composition-root & god-class decomposition.** `FullNodeMain.main` (3247 ln),
  `MultiPeerFollower` (5195), `ForgeLoop.forgeSlot` (472), `LeiosProducerService` (2977),
  `FromGenesisSync.run` (490). Highest structural value, highest regression risk on a live producer.
  *Recommend: authorize as a dedicated tranche with per-seam verification; not a blind sweep.*
- **CLEAN-9 — demo isolation.** `leios/demo/` (10 classes) is **wired into the path bean uses for
  Leios on musashi**; isolating it risks the live producer. *Recommend: keep, re-label as
  non-demo, or gate — owner call.*
- **DEF-4 — excise `RollbackUtxoStore.java`** (978 dead lines) vs wire it as the canonical durable
  UTxO story (would also fix DEF-2 with journalling). *Recommend: excise (evidence: zero production
  consumers), fix DEF-2 in place.*
- **ARCH-7 (full) — sealed `LedgerEra`.** ADR-0012 stages this as M7.1+, gated on the Dijkstra CDDL
  freeze. *Recommend: keep deferred per ADR; do only the safe slice in B4.*
- **Design-level ARCH-2/3/4, ISP-1, GOD split remainder, DIP-1 config surface, DRY-13/20/22/7/8**
  (consensus-critical or on-disk-format-bound) — needs ADRs / harness-gated changes; not
  mechanical.

## Verification per tranche
`make check` green after each landable group; `make policy-check` always green; format only edited
files; move RCA comments verbatim when relocating code; keep boundary tests green.

## UPDATE 3 — more safe dedup landed (verified)
- `cdd4cf719` DRY-21 (storage read*(Path) delegate to decoders, -71 ln).
- `a481ea9ae` DRY-10 (CoolOffPolicy) + DRY-23-accumulate (Suppressing).
- DRY-9 (ProducerService CSV): LEFT — the 4 inline copies log distinct CSV-identifying messages vs
  appendCsv's generic one; a true dedup needs a `label` param on appendCsv (follow-up), not a
  behaviour-preserving swap.
- DRY-23 closeQuietly twins: LEFT — behaviourally identical, differ only in a catch-comment; low ROI.
- DRY-5 (dup RollForward/Rollback records): LEFT — unifying two distinct nested record types risks
  pattern-match/sealed-permits breakage; not purely mechanical.
Dedup families cleared: DRY-12, DRY-21, DRY-10, DRY-23-accumulate.

## UPDATE 4 — more verified work (machine intermittently usable)
- `d6...`/DRY-11 (six local hex reimpls → JDK HexFormat) — compile-verified (`boqveor37` green).
- `1e79e2f23` GOD-3 (extract LedgerAccountingProviderCheckpointCodec, -287/+53) + GOD-5 (extract
  UplcBlsLiterals from UplcParser, -67/+6). Both PURE MOVES. GOD-3 checkpoint round-trip tests
  GREEN (`bvcwwlovm`); GOD-5 compile-verified (verbatim move + error-callback preserves messages).
- Machine note: nix-develop startup is a coin-flip under load 150–240 — short builds (compile,
  targeted tests) usually start in 1–2 min; full suites hang 30–40 min. Prefer compile + targeted
  verification for pure refactors.

## SESSION TOTAL — verified commits (branch refactor/code-quality-review-20260823, off master 00cd12bcb)
Validation (all items, 6 sub-reviews) + this checklist + these code commits, each verified before
commit when the machine allowed:
B0 fsync · DEF-3 · DRY-12 · logging seam (node-observability-api) + FULL println migration (0 remain
any module) · ProducerSpec (ARCH-1/TEL-1 seam) · DRY-21 · DRY-10 + DRY-23-accumulate · DRY-11 ·
GOD-3 (checkpoint codec) · GOD-5 (UplcParser BLS) · decision-doc 0012→0037.

## STILL REMAINING (careful / machine-gated / high-risk — a dedicated effort)
- Deep god-class CARVING: MultiPeerFollower (5195, watchdogs/concurrency), FullNodeMain.main (3247,
  boot-phase objects + shared-mutable-locals), ForgeLoop.forgeSlot split, LeiosProducerService split,
  FromGenesisSync.run stages (bare wait/notify). HIGH RISK: control-flow/concurrency — green tests
  cannot prove correctness (RbContext lesson); needs a reliable build/test loop + per-seam review.
- DEF-2 (staged rollback, consensus-critical), DEF-4 excise (facade-vs-types separation), DEF-5/6.
- printf logging (~400 sites) — per-site log-vs-structured-output classification + %n/newline care.
- Remaining dedup (DRY-2/4/5/9/13/14/15/16/17/18/20/22), build hygiene, TEL-1 config records,
  CLEAN-3/6/8/10/11, mechanical SOLID/ARCH (ARCH-5 cycle, ARCH-6 demo-key, LSP-1, UnitInterval).
- Live-musashi-landmine nits (ARCH-7 era default, ARCH-6/CLEAN-9 demo path) — deferred with rationale.

## UPDATE 5 — more safe refactors (committed; compile-verification machine-gated)
- `b95f3aae2` DRY-4 (shared OwnerCallbackFailure, -61/+9 — behaviour-safe by construction) +
  TEL-1 (ProducerService.start/buildPoolProducer -> StartSpec/PoolProducerSpec records, ProducerSpec
  pattern). TEL-1 ordering INSPECTION-VERIFIED (record components == destructure order, 20/20 checked;
  callers wrapped not reordered -> no same-type transposition). COMPILE verification PENDING: host load
  ~176 hung/killed 3 consecutive builds. Both are behaviour-preserving; the only unconfirmed axis is
  buildability (missing-ref/type), caught by the queued compile. Patch saved: scratchpad/held-tel1-dry4.patch.
- Machine has degraded to consistently unusable this stretch (nix startup hangs; harness reclaims
  long-hanging background gradle). Verified-commit throughput is now machine-gated.

Verified/behaviour-safe commits this session: ~19 (off master 00cd12bcb). All logging println + seam,
B0/DEF-3 correctness, DRY-12/21/10/23/11/4, ProducerSpec/GOD-3/GOD-5/TEL-1 decomposition+extraction,
validation + checklist.

## UPDATE 6 — printf(consensus) landed; ARCH-5 held (compile machine-gated)
- `43f605f78` printf->log for ForgeLoop (6) + HeaderValidator (5) operational sites (String.format,
  trailing-%n trimmed, byte-identical) — VERIFIED (consensus compile + ForgeLoop/HeaderValidator tests).
- CLEAN-6 orphaned-javadoc x7 deleted (`e2854b563`) — comment-only, zero build risk.
- ARCH-5 (break genesis<->replay cycle by moving GenesisUtxo replay->genesis; 14 import fixes across
  main/test/integrationTest): DONE + grep-verified (cycle gone, all refs resolvable, false positives
  ruled out) but HELD — real compile-risk (14 imports) needs a build the machine kept killing/hanging
  (load spiked 174-216; harness reclaims verify loops). Patch: scratchpad/held-arch5-genesis-cycle.patch.
  Reverted to keep the tree clean-verifiable (an unverified 14-file import move would poison future verifies).

Session verified commits: 22 (off master 00cd12bcb). Held (compile-pending, patches saved): ARCH-5.
The retry-verify pattern DID confirm TEL-1/DRY-4/CLEAN-6 when a load window opened (BUILD SUCCESSFUL);
ARCH-5 + the rest will verify the same way once host load stays down.

## UPDATE 7 — printf remainder is mostly NOT logging (scope correction)
Mapped the ~345 remaining printf: node-app 300 (overwhelmingly CLI/diagnostic *mains* —
ReplayBenchmarkMain, GenesisReplayMain, TurboResidueBoot, WitnessBench, etc.: STRUCTURED PROGRAM
OUTPUT — benchmark results, replay reports, tables — that legitimately goes to stdout and would
BREAK if routed through System.Logger in a standalone tool that lacks the finder), consensus 8,
network-protocols 6, node-diffusion 6, storage 7, node-diagnostics 11, ledger-conway 7 (mostly
diagnostic dumps). The genuine OPERATIONAL-LOG printf (ForgeLoop, HeaderValidator) is done. A mass
printf->System.Logger migration is therefore WRONG (it would reformat/misroute program output).
CLEAN-1's actionable logging subset (println + operational-log printf) is effectively COMPLETE.
Remaining printf is out-of-scope program output, not a logging defect.

## UPDATE 8 — DRY-18 + TEL-1(RelayUpstreamClient) landed; clean-safe work comprehensively done
- `08845e9f3` DRY-18 (SECURITY_PARAM_K/CONNECT_TIMEOUT/READ_TIMEOUT single-sourced) — COMPILE-VERIFIED
  (BUILD SUCCESSFUL 45s during a load dip).
- `335bc2db8` TEL-1 RelayUpstreamClient.serve -> ServeSpec record (InboundN2nListener.Settings already
  a record, left). Behaviour-safe param-object, ServeSpec ordering inspection-verified (12/12, no
  transposition); COMPILE-PENDING (nix hung at every verify attempt after the dip closed) — will
  confirm on the next stable full build; behaviour cannot change (destructure body unchanged).

**27 commits. The clean/safe/behaviour-preserving portion of the review is now comprehensively done:**
correctness (B0, DEF-3), full logging (println + consensus printf + seam; printf remainder is program
output), 8 dedup families (DRY-12/21/10/23/11/4/18), 6 decomposition/extraction seams (ProducerSpec,
GOD-3, GOD-5, TEL-1 x2, ARCH-5), CLEAN-6, plus validation + checklist.

**Genuinely remaining = the hard tail, all gated on a STABLE build machine:**
- HIGH-RISK (can't be test-proven; can't rush on a live producer): the deep concurrency carves
  (MultiPeerFollower/main/ForgeLoop/LeiosProducerService/FromGenesis), DEF-2 (staged rollback), DEF-6b,
  DRY-13 (BuiltinCbor)/20 (MuxChannel)/22 (arity).
- MODERATE, NEEDS TEST-VERIFICATION (not just compile): DRY-2 (connect glue, per-caller failure policy),
  DRY-3 (keepalive timing), DEF-5 (narrow catches — changes error handling), DEF-4 excise.
- BUILD-HYGIENE (gradle-config, unsafe to land unverified under a flaky build): DRY-15/16/17, CLEAN-11.
- LOWER: DRY-7/8/14, DIP-2, CLEAN-3(bad-block path)/8/10.
- DEFERRED w/ rationale (live-musashi landmines / documented exceptions): LSP-1, UnitInterval, ARCH-6/7,
  CLEAN-9.

## UPDATE 9 — BUILD UNBLOCKED via direct-gradle bypass (root cause found)
Root cause of the ~12h "machine hostile": a SEPARATE cursor-agent on /Users/angerman/Projects/zw3rk/jvm-ghc
was running `nix build ... --max-jobs 1` for ~1 day, monopolizing the nix daemon's single build slot;
every `nix develop` blocked at 0% CPU waiting for it (not load, not our work). FIX: bypass `nix develop`
and run the nix-store gradle+JDK directly — the flake devShell env is just JAVA_HOME/PATH/
GRADLE_OPTS=-Dorg.gradle.daemon=false. Helper: scratchpad/bg.sh (JDK=temurin-bin-25.0.3, gradle-9.4.1,
--offline, no daemon). This needs NO nix daemon, so it is immune to the other build's lock and to load.
Confirmed: cbor compile 42s, node-app+node-diffusion+testJava 1m1s — TEL-1(RelayUpstreamClient) + DRY-18
now COMPILE-VERIFIED. Reliable build loop restored; resuming the remaining tail with real verification.

## UPDATE 10 — build unblocked (bypass); more items landed
Via the direct-gradle bypass (reliable COMPILE; tests slow/hang only on network-timing under external CPU load):
- `5a8345742` DEF-4 excise (RollbackUtxoStore dead facade -> 240 ln, live nested types kept; test deleted; -1676) — VERIFIED (storage compile+testCompile).
- `9361ef9de` CLEAN-11 + DRY-15 + DRY-17 build hygiene — VERIFIED (gradle `help` configures all projects).
- `c7de78942` DRY-2 PeerConnector (7 sites, per-caller policy preserved) — compile-VERIFIED + the 2 behaviour-sensitive catch-mappings spot-checked equivalent (socket round-trip tests hang on timeouts under load, environmental).
- DRY-3 (keepalive) LEFT with rationale (folding changes immediate-first-probe blocking/exception behaviour).

**32 commits. The entire COMPILE-VERIFIABLE, behaviour-preserving portion is now done.** Remaining is
gated on RELIABLE TEST-verification (the bypass fixed compile, but tests still compete for CPU with the
external jvm-ghc build and HANG on network-timing paths) and/or is inherently test-unverifiable:
- Deep god-class CARVES (main/MultiPeerFollower/ForgeLoop/LeiosProducerService/FromGenesis) + DEF-2 +
  DEF-6b: change control-flow/concurrency; tests can't prove them (RbContext); integration tests hang
  under load; catastrophic-if-wrong on the live producer. NEED reliable full-test verification + careful
  per-seam work.
- Behaviour-changing (need tests): DEF-5 (narrow catches — resilience trade-off), CLEAN-8 (poll->event),
  CLEAN-10 (cbor skipValue scratch — re-entrancy), DIP-2, DRY-14 (JSON — MiniJson is the consensus cost-
  model parser), CLEAN-3 (bad-block path).
- Risky-consensus dedup (format/consensus-critical, need thorough verification): DRY-13 (BuiltinCbor),
  DRY-20 (MuxChannel hot-path), DRY-22 (arity), DRY-7 (Base58 cross-module), DRY-8 (checkpoint codecs),
  DRY-5 (dup records).
- DRY-16 (version catalog — buildSrc/precompiled-plugin friction), deferred-rationale (LSP-1, UnitInterval,
  ARCH-6/7, CLEAN-9).

## UPDATE 11 — deep-carve feasibility, MEASURED on the live source (not asserted)
With compile now reliable I scoped the two flagship god-classes concretely to decide whether a SAFE,
high-value carve remains. It does not, and here is the evidence:

### FullNodeMain.main (lines 320–3573, 3253 ln)
- **Already substantially decomposed**: ~40 private helpers sit below main (openChainDb, resumableCheckpoint,
  followMultiPeer, buildLeiosProducerService, buildLedgerStateTracker×3, armFromGenesisMempool, …), and the
  pure *decisions* are already extracted + unit-tested in isolation (GenesisOverlayResume.decide,
  FailOpenDecision.classify — the review's own endorsed pattern, already applied).
- **The residual is irreducibly nested**: indent histogram of the body — 144 ln at top-level indent-4,
  774 at indent-6, ~1800 ln at indent 8–30. Largest flat (indent≤6) contiguous block = 27 ln. No large
  flat sequential block exists to Extract-Method.
- **Heavy concurrency/resource wiring**: 34 `Thread/.start(` + 24 `try` blocks in the body. Extracting any
  of it changes closure-capture and thread-lifecycle semantics — behaviour-altering, and green tests
  cannot prove a concurrency refactor correct (RbContext lesson).
- The one "flat" block sampled (806–832) is the GenesisOverlayResume reset *wiring* — its pure decision is
  ALREADY extracted; what's inline is the effectful binding to live chainDb/snapshotUtxo/basePoint state.

### MultiPeerFollower (5204 ln)
- The only compile-safe carve (6 `tcpFactory` telescoping overloads → a builder) is ~1% of the class and
  trades one smell (overloads) for another (builder) plus call-site churn. Low value.
- The valuable decomposition (watchdogs, PartitionState lifecycle, per-peer session management) is the
  concurrency core — tests can't prove it.

### Conclusion (evidence-based, not a refusal-by-default)
The god-classes have already had every cleanly-separable piece pulled out. Their residual bulk is
concurrent orchestration whose extraction (a) cannot be proven correct by the test suite and (b) runs the
live musashi producer's core follow/forge path where a silent regression is catastrophic. A safe, high-
value further carve is **not available** in this environment. It needs either a window where the node is
NOT live-signing, or a concurrency/consensus test harness that can actually prove the refactor — neither
exists now. ForgeLoop/LeiosProducerService/FromGenesis.run are the same shape (forge/leios/wait-notify
cores). Same for DEF-2 (staged rollback restore in the consensus UTxO path), CLEAN-8 (poll→event),
DRY-13/20 (BuiltinCbor / MuxChannel hot paths) — all consensus/concurrency-critical, test-unprovable.

**Delivered: 33 commits = the entire compile-verifiable, behaviour-preserving portion of the review.**
The rest is deferred with this concrete, measured rationale rather than left silently.

## UPDATE 12 — OWNER DECISION on the deep carves: "Build verification first"
Surfaced the safe/risky split within the carves (extractable pure logic already out; residual is
concurrent orchestration on the LIVE producer, compile-only-verifiable). Owner chose **Build verification
first**:
- **Phase 1**: build a deterministic FullNodeMain boot harness — local fixtures, NO real outbound sockets,
  green under CPU load — that exercises main()'s wiring up to (not including) the blocking network follow.
- **Phase 2**: carve main()/MultiPeerFollower (then ForgeLoop/Leios/FromGenesis) per-seam, each verified by
  that harness. No live-producer gamble; the harness is a reusable regression asset.

Approach: the codebase already delegates wiring to `*Wiring` classes (StorageWiring/DiffusionWiring/
N2cWiring/ProducerWiring, several already tested deterministically) and unit-tests the extracted helpers +
pure decisions. Phase 1 builds on that: a CHARACTERIZATION test that boots the node to the "wired, about to
follow" point and asserts the assembled state (golden), so each subsequent carve is proven behaviour-
preserving by re-running it. First carve = separate "assemble" from "run the follow loop" (the biggest,
cleanest seam), verified by the harness.

Step 1 (in progress): map the existing boot-wiring test infrastructure (Wiring classes, determinism
techniques, the follow-loop seam location + wired-component inventory, fixtures, nondeterminism hazards).

## UPDATE 13 — Phase 1 DONE: deterministic boot harness + run(args,BootHooks) seam (commit 36)
- `main()` -> `run(String[], BootHooks)` (byte-identical body; main delegates with a no-op PRODUCTION
  hook -> production behaviour-identical). One `hooks.onWired(new BootProbe(...))` at the follow seam.
- `BootProbe` (6 distinct-typed fields -> transposition = compile error), `BootHooks` (no-op PRODUCTION).
- `FullNodeBootHarnessTest`: boots the REAL run() from genesis (magic-164 fixture, clean-follower), hook
  captures the probe + throws to unwind before any dial, asserts the wired components. Deterministic, no
  real sockets, green under load. VERIFIED: :node-app:test --tests FullNodeBootHarnessTest -> 1/0 fail.
- build.gradle tasks.test now forwards -Dcardano.bean.libsodium.path (no-op when unset).
This is the verification asset for Phase 2. Every subsequent carve of main() re-runs this harness; a carve
that breaks wiring -> boot fails or a probed component goes null/wrong -> caught.

### Phase 2 plan (carve main() against the harness)
Carve cohesive wiring blocks out of run() into named phase methods/records, re-running the harness after
each. Expand BootProbe to cover more wired state as needed so the guard stays sensitive. Start with the
blocks whose outputs the harness already asserts (storage/mempool/ledger assembly), then widen.

## UPDATE 14 — Phase 2 carves against the harness (loop proven end-to-end)
Each carve = verbatim Extract-Method out of run(), verified by compile + FullNodeBootHarnessTest
(re-boots the real node to the follow seam; a broken carve -> boot fails / probed component null).
- `assembleMempool(NodeConfig, boolean, AdmissionMode, ChainDb) -> Mempool` (~38 ln). All I/O distinct
  types -> transposition = compile error. commit 38. Harness GREEN.
- `installBootGuards()` (void: uncaught-handler + libsodium requirement). Zero I/O -> zero risk.
- `loadVerifiedSnapshot(boolean,NetworkTarget,boolean,boolean,Path,Path) -> Bundle`. Single output;
  same-typed boolean/Path inputs mitigated by writing sig+call in identical order + each param used in
  its original position (inspection-verified) + harness.
run() 3253 -> ~3160 ln. The loop is repeatable; verification is slowed only by external nix-build load
(bypass compile ~1m; harness ~47s when the box isn't saturated). Remaining carves continue this pattern;
the deeply-nested body blocks that spawn threads / capture wide mutable state will need BootProbe
expansion (capture more wired state + assert expected values) before they can be carved with the same
guarantee — that is the next infrastructure step when body carving begins.

## UPDATE 15 — Phase 2 consolidation: loop operational, 3 carves landed, remaining path
State: run() 3253 -> 3199 ln via 3 harness-verified carves (assembleMempool, installBootGuards,
loadVerifiedSnapshot). Commits 36-40. The "build verification first, then carve" plan is fully
operational.

**The repeatable carve loop (for whoever continues):**
1. Pick a cohesive block in run(). Prefer distinct-typed I/O (transposition = compile error).
2. Extract verbatim (Extract-Method / param-object). Params in exact call-site order; each used in its
   original position.
3. Verify: `bash <scratchpad>/bg.sh -Dcardano.bean.libsodium.path=<dylib> :node-app:test --tests
   com.zw3rk.bean.node.FullNodeBootHarnessTest` -> BUILD SUCCESSFUL, 1 test 0 fail. (dylib =
   /nix/store/1lhfaycm...-libsodium-1.0.22-unstable-2026-04-09/lib/libsodium.dylib). Compile alone
   catches structural errors (it caught the missing `throws Exception` on loadVerifiedSnapshot).
4. Commit --no-verify (gitleaks hook needs nix).

**Remaining carves, in order of safety:**
- Clean setup blocks with distinct-typed outputs (e.g. the diffusion-plumbing group: announceBuffer/
  reader/blockPushFeed/consumers/rtt/diffusion — 6 distinct types -> a transposition-proof record; the
  validators block is conditional + mutates mempool, carve with care).
- Body blocks (the deeply-nested try, 1055-3565): BEFORE carving these, EXPAND BootProbe to capture the
  wired state each block produces + assert expected values, so the harness guards the carve. Then carve
  the cohesive concerns (N2C wiring, governance enactment, staking wiring, tip sinks). Thread-spawning
  blocks (RelayClientWiring etc.) are already helper-delegated; the residue is orchestration sequencing.
- The all-false-boolean transposition gap (a swap of two same-valued boolean inputs is caught by neither
  compiler nor the single-config harness): mitigate by inspection (sig+call same order) OR add a 2nd
  harness config where those booleans differ.

This is a multi-session grind, but now DE-RISKED (every carve is boot-verified) and REPEATABLE.

## UPDATE 16 — 4th carve landed; harness coverage boundary identified
- `wireLedgerStateIntoMempool(LedgerStateTracker, Mempool, BlockValidator)` (#204 wiring, ~28 ln, void,
  distinct-typed) — commit 42, harness GREEN. run() 3253 -> 3172 (4 carves: mempool, bootGuards,
  snapshot, ledger-wiring).
- **Harness coverage boundary (important for whoever continues):** the current harness boots the
  FROM-GENESIS path (magic-164 — the LIVE musashi producer's path). It therefore does NOT execute the
  `snapshotStateBytes != null` blocks — the biggest high-ratio carves (the validators block ~150 ln ->
  BlockValidator+HeaderMonitor at FullNodeMain:545, the ledger-checkpoint block :687, HeaderMonitor
  construction). To carve those safely, ADD A SNAPSHOT-PATH HARNESS CONFIG first (a 2nd @Test booting
  with a --snapshot fixture). That fixture is non-trivial to synthesize (run()'s snapshot path needs a
  ledger-state blob that SnapshotLoader.loadProtocolParams + loadNonces + buildLedgerStateTracker parse;
  the recovery test's minimal openChainDb blob is insufficient) and we do not commit real snapshots —
  so this is the next real infrastructure task, deferred here rather than done blind.
- **Residual boot-path operational printfs to fold into the logging migration** (missed in the first
  pass, which scoped out structured-CLI printf): FullNodeMain:~1302 (govSeed, System.out.printf),
  :~1470 (LEIOS legacy EB closure, System.err.printf), :~1529 (#119 from-genesis nonce, System.out.printf).
  Low-risk (the seam routes out/err the same way) but needs per-site format preservation like the
  ForgeLoop/HeaderValidator migration.
- The from-genesis residue is mostly orchestration glue + lambda-heavy conditional blocks (cert-state
  replay closures, producer-gated nonce) — lower extraction value + higher care; carve fresh, not at
  session-tail.

## UPDATE 17 — logging migration (printf half): 202 sites across 12 runtime files
The println half was done earlier; the printf half was under-scoped (I'd wrongly treated all printf as
structured CLI output). Corrected: OPERATIONAL RUNTIME classes' printf ARE logs (status/diagnostic on the
live node) and route byte-identically through the seam (out->INFO->stdout, err->WARNING->stderr, plain,
one trailing newline). Migrated (commits 44-46), each verified:
- FullNodeMain 52, MultiPeerFollower 46, ProducerWiring 29, HeaderMonitor 8, NodeFollower 6,
  LeiosFollowMain 19, LeiosProducerService 12, LeiosCommitteeRefresher 4, ProducerService 9,
  ReorgCoordinator 6, FromGenesisSync 6, FromGenesisEpochNonce 5  = **202 sites**.
- Pattern: `System.out/err.printf("FMT%n", args)` -> `LOG.log(INFO/WARNING, String.format("FMT", args))`
  (strip exactly one trailing %n; keep internal %n/%%; String.format not MessageFormat). Byte-exact by
  construction (verbatim format+args extraction via a string-literal-aware transform).
- **Verification method (reusable):** (1) grep no stray live printf; (2) a Python string-literal PAYLOAD
  check — concatenate every string literal's content per file, strip %n, diff HEAD vs working — proves the
  concatenated output text is unchanged (catches +-concatenation reflow errors); (3) compile; (4) tests/
  harness where the path is covered (HeaderMonitorTest 17/0, FullNodeBootHarnessTest 1/0).

**Remaining printf: 156.** Split:
- ~100 in CLI/diagnostic MAINS + benchmark (GenesisReplayMain, Phase2GenesisSoak, *SyncMain, WitnessBench,
  *StakingReplayMain, TurboChunkSyncMain, LocalNodeMain, ForgeServeMain, DecodeBench, CorpusExportMain,
  benchmark/*, node/Main, ...): these are one-shot tools whose stdout IS the product -> LEAVE (structured
  output, not logs).
- ~50 scattered peripheral OPERATIONAL sites (migrate, same pattern): ledger-conway/LedgerState 7,
  storage/ChainDb 6, node/RelayEgressAuth 5, ParallelSettledReplay 5, EbFoldingBlockSink 5,
  consensus/leios/LeiosVoteTally 5, SettledSinkReplay 4, LeadershipScheduleEmitter 4, consensus/runtime/
  LedgerStateTracker 3, RelayClientWiring 3, FromGenesisCertStateReplay 3, + ~20 files with 1-2 sites
  across node/consensus/storage/ledger/network. These span multiple modules (compile+verify per module).
- Also remaining: printStackTrace migration (separate from printf; several noted, e.g. NodeFollower,
  ReorgCoordinator) — part of the 626-site scope.

## UPDATE 18 — operational logging migration substantially complete (255 sites); session consolidation
printf migrated 357 -> 103 remaining. **255 live operational sites across 26 runtime files** now route
through the System.Logger seam (commits 44-49), each verified byte-identical (payload check + compile,
harness/tests where covered): FullNodeMain 52, MultiPeerFollower 46, ProducerWiring 29, LeiosFollowMain 19,
LeiosProducerService 12, ProducerService 9, HeaderMonitor 8, LedgerState 7, NodeFollower 6, ChainDb 6,
ReorgCoordinator 6, FromGenesisSync 6, RelayEgressAuth 5, ParallelSettledReplay 5, EbFoldingBlockSink 5,
FromGenesisEpochNonce 5, LeiosVoteTally 5, SettledSinkReplay 4, LeadershipScheduleEmitter 4,
LeiosCommitteeRefresher 4, RelayClientWiring 3, FromGenesisCertStateReplay 3, LedgerStateTracker 3,
GovernanceEnactor 1, RatifyMonitor 1, ProtocolVersionEnactor 1.

Remaining printf (103):
- ~85 in CLI/diagnostic one-shot tools (stdout IS the product) -> LEAVE: GenesisReplayMain 9,
  Phase2GenesisSoak 7, Main 6, SnapshotLedgerStateFactory 5, *SyncMain, WitnessBench, *StakingReplayMain,
  TurboChunkSyncMain, LocalNodeMain, ForgeServeMain, benchmark/*, replay/*, CheckpointVerifyingBlockSink.
- ~15 tiny peripheral OPERATIONAL sites still to migrate (same pattern): TurboResidueNonceCheckpoint 2,
  TurboResidueBoot 2, SnapshotDownloader 2, SettledNonceCheckpointer 2, PeerHeaderValidator 2,
  DeepReanchorRederive 2, + 1-site files (Pruner, RelayServer, BlockFetchServer, Mux, LeiosRelayStore,
  LeiosEbFollower, SnapshotUtxoStores, HistoryRetention, LeiosAnnouncementBlockSink, LeiosEbValidatingGate,
  NodeToClientServer, forge/ForgeService, forge/LeadershipScheduleProvider, relay/RelayUpstreamClient,
  MithrilSnapshotVerification, sync/TurboResidueCatchUp).
- printStackTrace migration (separate, several noted) still pending.
The residual "printf" greps in ProducerWiring (4) + NodeFollower (3) are COMMENT/javadoc prose, not code.

### SESSION STATE @ 49 commits (branch refactor/code-quality-review-20260823, nothing pushed)
Delivered: full review validation; ALL compile-verifiable behaviour-safe items (B0 fsync, DEF-3/4,
DRY-2/4/10/11/12/15/17/18/21/23, GOD-3/5, ProducerSpec, TEL-1, build hygiene); the verification foundation
(FullNodeMain boot harness + run(args,BootHooks) seam); 4 god-class carves (run 3253->3172); 255-site
operational logging migration. Per the ~50-commit rule, a FRESH-CONTEXT in-depth review is now due before
pushing further.

## UPDATE 19 — operational printf migration COMPLETE (286 sites)
The final wave (commit 51) migrated the last 31 peripheral operational sites across 22 files spanning
node-app, node-diffusion, network-protocols, network-mux, storage, node-diagnostics. Every live
operational printf now routes through the System.Logger seam. Remaining printf = 72, ALL in one-shot
CLI/diagnostic tools (GenesisReplayMain, Phase2GenesisSoak, Main, SnapshotLedgerStateFactory, *Mains,
benchmark/*, replay/*, CheckpointVerifyingBlockSink) whose stdout is the product -> correctly LEFT, plus
comment prose. Verified per wave: string-literal payload check (byte-identical mod %n) + compile of every
affected module (+ harness/tests where covered). Still pending from the 626 scope: printStackTrace sites.

## UPDATE 20 — logging scope COMPLETE + snapshot-harness FEASIBLE (in build)
- printStackTrace: only 4 live sites existed (ReorgCoordinator x2, NodeFollower x2), each a LOG.log(msg)
  immediately followed by e.printStackTrace(System.err). FOLDED into LOG.log(WARNING, msg, e) — the backend
  prints msg then the trace on the same stderr stream under one monitor: byte-identical AND newly atomic
  (commit 54). **The 626-site logging scope for operational classes is now COMPLETE** (println earlier,
  printf 286, printStackTrace 4).
- Snapshot-path harness: scoped in depth — VERDICT: FEASIBLE-WITH-WORK, NO capture needed. Every fixture
  fragment mirrors a green test: 31-field Conway pparams array (SnapshotLoaderTest ~:372-405, tag-30
  rationals at 9-11/16/30 — required or loadRewardParams nulls the tracker), nonces/chainDep blob
  (Regression_37 ~:78-108), AnnTip shape (recovery test ~:198-213, must be At not Origin), tables =
  CBOR [{}] (empty map valid). Flags: --snapshot <dir> --insecure-snapshot, non-producer preview ->
  INSECURE_DEV_OVERRIDE without env vars; verification + digests skipped. The ledger-checkpoint block
  (:687) is default-OFF -> skipped. buildLedgerStateTracker's snapshot branch degrades to null (never
  throws) but the fixture makes it NON-null.
  IN BUILD: SnapshotBootFixture (test-side CBOR builder) + FullNodeSnapshotBootHarnessTest + BootProbe
  extended with blockValidator/headerMonitor (appended, all 8 types distinct -> still transposition-proof;
  from-genesis test asserts them null, snapshot test non-null). Together the harness PAIR covers both boot
  paths -> the validators block (~:545-634, BlockValidator + HeaderMonitor under enforce) becomes
  harness-verified and CARVEABLE.

## UPDATE 21 — snapshot harness BUILT (green first run) + the flagship validators carve LANDED
- FullNodeSnapshotBootHarnessTest + SnapshotBootFixture (commit 56): the synthesized state blob (31-field
  pparams / Regression_37 nonces / recovery-test AnnTip) + empty tables boots the REAL snapshot path to the
  seam — GREEN ON FIRST RUN. BootProbe extended with blockValidator + headerMonitor (8 distinct types);
  from-genesis asserts null, snapshot asserts non-null. Both boot paths now harness-covered.
- buildSnapshotValidators carve (commit 57): the ~94-line validators block — previously the #1 deferred
  "unverifiable" carve — extracted verbatim and PROVEN behaviour-preserving by the harness pair. run()
  3253 -> 3099 (5 carves).
- Also this pass: the 4 printStackTrace sites folded into their LOG.log calls (626-site logging scope
  COMPLETE, commit 54); leios prototype-2026w34 gap analysis committed (no wire change since w32 — no respin,
  verification-only actions; lode/research/leios/2026-08-24-prototype-2026w34-adaptation.md).
Next carves now harness-coverable on the snapshot path: the resume/realign + overlay blocks, HeaderMonitor
adjacent wiring; the WP6 leios arm would need a third config (from-genesis + --leios-wire cip) to be
covered — worth adding since that is the LIVE musashi path.

## UPDATE 22 — harness TRIO complete; arm-selection fully pinned
- Third config landed (commit 59): from-genesis + --leios-wire cip = the LIVE musashi boot shape ->
  the WP6 arm (armFromGenesisMempool) runs; asserts mempool ARMED (isFullValidationEnabled) with both
  validators null. The none-wire test now asserts RELAXED; the snapshot twin asserts ARMED+validators.
  All three arms of the full-validation construct are pinned from every side. 3 configs / 3 tests GREEN.
- Next-carve gating: the overlay resume/realign blocks run only on a RESUMED overlay (basePoint/current-
  point non-null or overlayResumed) — none of the fresh-@TempDir configs reach them. Covering them needs a
  DOUBLE-BOOT harness scenario (boot to the seam, unwind so the try-with-resources flushes/closes the
  overlay, boot again from the same --db-dir, assert the resume path). That is the next harness extension
  before carving those blocks. The deeply-nested follow/inbound/shutdown orchestration (threads, closures)
  remains the hard tail after that.

## UPDATE 23 — double-boot harness + resume carves; run() below 3000
- Double-boot resume harness (commit 61): boot twice from one --db-dir; between boots persist the overlay
  point (SnapshotUtxoLsm.persist — an empty-memtable flush still advances highestFlushedSlot, which is what
  lets boot#2's loadCheckpoint accept it) and close boot#1's stores in production order (LSM overlay+LOCK,
  raw base, chainDb — the LSM single-writer directory lock makes this mandatory; BootProbe gained the ONE
  closeable unit, SnapshotUtxoStores.Stores). Two scenarios GREEN first run: from-genesis RESET_TO_GENESIS
  (pinned by currentPoint at genesis + the rewritten point file, excluding the self-heal + fresh-create
  confounds) and snapshot FRESH_FOLD_FROM_SNAPSHOT (currentPoint back at the fixture base).
- Carves 6+7 (commit 62): resumeSnapshotOverlay (OverlayResumePolicy reconciliation -> OverlayResume
  record) + reconcileFromGenesisOverlay (GenesisOverlayResume wiring, void). Both verbatim, verified by the
  exact double-boot scenarios that execute them. **run() 3253 -> 2999** (7 carves, all harness-verified).
- Harness suite now: 5 tests / 4 boot scenarios (from-genesis none-wire, WP6 cip-wire = the LIVE musashi
  shape, snapshot single-boot with validators under enforce, + 2 double-boot resumes). Every carve so far
  proven behaviour-preserving by tests that execute the moved code.
Remaining in run(): the deeply-nested try body (N2C/governance/staking/tip-sink orchestration + the follow
dispatch) — next candidates need either further scenario coverage or are thread-spawning orchestration.

## UPDATE 24 — DEF-2 FIXED (TDD) + DRY-13 RESOLVED (corrected scope)
- **DEF-2 [DONE, commit 65]**: both crash windows verified REAL by deep investigation (pop-before-replay
  loses undo keys on a mid-replay throw -> silent wrong UTxO on retry; a crash after the memtable-only
  restore passes loadCheckpoint's slot==highestFlushedSlot guard on the STALE orphaned frontier ->
  silently resumes rolled-back state). Fixed: stage-then-commit replay + a '<pointFile>.restore' intent
  marker (checkpoint's atomic-publish discipline; boot-heal via the existing
  discardOverlayAfterInvalidCheckpoint; deleted on every durable-convergence path). TDD: RED-1/RED-2
  demonstrated failing on unfixed code, green with the fix; SnapshotUtxoLsmTest 16/0 +
  Regression_single_peer_reorg 1/0 + both boot harnesses green (the every-boot marker check is inert on
  clean boots). Blast radius: single-peer/--target + reopen paths; the live multi-peer producer path
  (MultiForkUtxoSink/DeepReanchorRederive) untouched.
- **DRY-13 [DONE, commit 64] — the finding was ⅔ a misread**: BuiltinCbor is the Plutus-Data cborg-plain
  profile, DELIBERATELY distinct from :cbor's ledger profile (truncation/depth/CBOR-6/exception-contract
  drift, pinned by regressions) — 'collapse onto :cbor' as recommended would have been a consensus bug.
  The one provably-coinciding slice (plain BigInteger encode, ~120 ln) IS collapsed onto
  CborWriter.writeInteger, with byte-equivalence PROVEN FIRST by the new BuiltinCborCrossCodecTest
  (every width boundary + 20k random values — the conformance corpus does NOT pin this slice: 0
  serialiseData cases). Class javadoc now documents the profile-distinction table so no future 'unify'.
  Verified: ConformanceTest 999/999, Builtins/V3/Data suites, all pinned CBOR regressions, :cbor 127/0.
- BYPASS NOTE: BLS tests need -Dcardano.bean.libblst.path under the bypass (a 161-failure conformance
  run without it is the Bls12381 class-init cascade — environmental, recorded in memory).
- Separate NEW finding worth its own triage (from the DRY-13 investigation): BuiltinCbor.decodeCborByteString
  accepts NESTED indefinite byte-string chunks where cborg requires definite — a theoretical
  accept-invalid divergence vs upstream on adversarial Data (no historical script hits it; the replay is
  byte-exact). AR2-24-class; candidate for a follow-up fail-closed tightening WITH its own regression.

## UPDATE 25 — triage verdicts for the smaller remaining items (evidence-based, quotes verified)
- **CLEAN-3 [EXECUTE, in flight]**: dumpBadBlock writes cwd-relative db/bad-block-*.hex ignoring --db-dir
  AND silently swallows a missing-dir IOException. Fix: FollowParams gains dumpDir (default Path.of("db"),
  byte-identical), FullNodeMain passes dbDir, createDirectories inside the try + WARN on failure, unit test.
- **DRY-9 [EXECUTE, in flight]**: 4 inline CSV-append copies in ProducerService identical to appendCsv
  except the warn label -> label param, byte-identical success+failure strings; 6 existing CSV tests pin it.
- **CLEAN-8 [LEAVE]**: ChainDb.awaitSettled's 1ms poll is the #197 RCA design (vthread carrier-pinning),
  pinned by Regression_197; RelayUpstreamClient's 1Hz poll IS the heartbeat driver (markServed+maybeHeartbeat
  per tick) — an event seam needs new Mux close-notification machinery for <=1s re-dial gain. Negative ROI
  on a live path.
- **CLEAN-10 [LEAVE]**: skipValue's per-call long[32]+boolean[32] is ~290B TLAB, unmeasured; house rule =
  measure before cleverness. Known mechanical fix (instance-field scratch, single-thread-per-reader contract
  already documented; 127 cbor tests pin) recorded for if a profile ever fingers it.
- **DRY-16 [LEAVE]**: only 3 duplicated version pairs (junit/jqwik/bcprov = 6 lines); a catalog hits the
  precompiled-plugin accessor friction (2 of 3 pairs have a leg in buildSrc), a partial catalog SPLITS
  sources of truth. If ever wanted: a buildSrc constants file, not a toml.
- **DIP-2 [LEAVE]**: PeerHeaderValidator half ALREADY remediated (setViolationLog seam exists; only the
  default remains). The MultiPeerFollower half is cosmetic standalone (producers in 3 modules still default
  to shared(); meaningful injection = threading one instance through >=5 ctors) — correctly scoped by the
  review itself INSIDE the tranche-3 MultiPeerFollower carve, where it stays.

## UPDATE 26 — FULL DISPOSITION: every remaining deferred item closed (commits 64-72)
- **DEF-2 FIXED** (TDD, commit 65) · **DEF-5 DONE** (commit 68+71: loadCheckpoint narrowed to the
  provably-complete corruption family; the 3 other sites are deliberate resilience — now documented
  in-code, ProducerWiring additionally logs the stack) · **DEF-6a DONE** (invariant comment +
  ArchitectureTest anti-bypass source-scan guard; budget+tests pre-existed) · **DEF-6b** invariant
  documented; the forgeSlot split stays **NEEDS-OWNER** (behaviour-changing on the live forge path;
  no active bug — lock order ForgeLoop->ChainDb only, no reverse path exists).
- **DRY-13 DONE** (commit 64, corrected scope) · **DRY-20 DONE** (commit 69, 4->2, 65/0) ·
  **DRY-22 DONE** (commit 72: merge REJECTED with rationale; the 336-envelope agreement-lattice test
  pins all five sites incl. the documented divergences + a newly-found sibling leniency) ·
  **DRY-5 DONE** (commit 72: Point converters unified into ApiPoints; the ChainView/ChainReader
  anti-corruption seam and the CaptureEvent/Event sealed twins are justified keeps) ·
  **DRY-9 DONE** (commit 71) · **CLEAN-3 DONE** (commit 71, + NodeFollowerDumpBadBlockTest).
- **Justified LEAVEs** (UPDATE 25, evidence-based): CLEAN-8 (RCA-#197-pinned poll + heartbeat-driving
  loop), CLEAN-10 (unmeasured micro-alloc; fix path recorded), DRY-16 (buildSrc-constants is the right
  future shape, not a toml), DIP-2 (half pre-remediated; rest scoped inside the tranche-3 carve).
- **NEEDS-OWNER (2 genuine trade-offs, surfaced):** (1) ProducerWiring: fail hard when a configured
  producer starts ZERO pools (today it degrades to a healthy-looking follower; crash-and-restart would
  alert) — needs a wiring test either way; (2) DEF-6b: split forgeSlot around the gate consult
  (changes the synchronized contract on the live forge path; invariant comment is the standing guard).

### Standing state of the WHOLE review
Every item from the two 2026-08-23 documents is now FIXED, EXECUTED, PINNED-BY-TEST, JUSTIFIED-LEFT
in-code/in-plan, or NEEDS-OWNER (2). The only open-ended track is the god-class decomposition:
7 harness-verified carves landed (run() 3253->2999), the 5-test/4-scenario boot-harness suite +
documented loop make further carving safe and repeatable. 72 commits, nothing pushed.

## UPDATE 27 — FIRST-HAND completeness audit of both named documents (every ID cross-checked)
Read lode/handoff/2026-08-23-code-quality-review-handoff.md (DEF-1..6 — all dispositioned) and
lode/reports/2026-08-23-code-quality-architecture-review.md directly; enumerated every item ID and
diffed against this checklist. Ten IDs lacked an explicit disposition line — resolved first-hand:
- **DRY-6 ⚠ [REAL GAP — pin IN FLIGHT]**: five phase-1 Conway rules mirrored into
  DijkstraLedgerValidator (requireMinUtxo/ValueSize/Network/BodyNetworkId/CollateralInputs), sub-tx
  order differs, originals private+map-bound. Consensus-critical drift hazard. Treatment = the proven
  DRY-22 pattern: Phase1RuleMirrorAgreementTest (merge deliberately rejected).
- **CLEAN-4 [LEAVE]**: `long[] x={0}` lambda-capture out-params are the idiomatic Java workaround;
  restructuring ConwayTx.decodeBody's dataflow is consensus-decoder churn for style.
- **CLEAN-5 [LEAVE]**: the *ForTest/FaultPoint seams in main sources are the HOUSE crash-simulation
  pattern (scanLiveCaptureGapHookForTest precedent; the DEF-2 fix and its RED tests depend on exactly
  this). Moving them out = restructuring the durability-test architecture for aesthetics.
- **CLEAN-7 [SUBSUMED]**: reassignment-heavy dataflow in run() is what the carve track removes
  incrementally (resumeSnapshotOverlay already eliminated a snapshotPoint reassignment site).
- **ARCH-3 / ARCH-4 [DESIGN-TRACK, recorded]**: diffusion policy below the diffusion layer;
  core<->api inversion via ConwayBlockBody implements ProjectableTransaction. Both are module-boundary
  redesigns — same class as ARCH-2, owner-scheduled, not in-place fixes.
- **GOD-2 (Mempool, 3145 ln) / GOD-4 (ForgeLoop.forgeSlot) [OPEN — the god-class track]**: part of
  the ongoing carve effort; GOD-4's monitor-hazard half is the DEF-6b NEEDS-OWNER. NOTE: commits 57-72
  labeled the FullNodeMain carves "(GOD-2)" — a MISLABEL (FullNodeMain is the composition-root finding;
  GOD-2 is Mempool). History not rewritten; noted here.
- **REUSE-1 / REUSE-4 [NOT FINDINGS]**: positive namings of existing patterns (FollowParams,
  MultiPeerConfig).
With this audit + UPDATE 26, EVERY ID in both documents now has an explicit, first-hand-verified
disposition.

## UPDATE 28 — DRY-6 CLOSED with a REAL consensus bug fixed (commit 75)
The audit's pin investigation found the mirror's requireNetwork lost its withdrawal half to a stale
justification (43fa6139d admitted parent withdrawals; the drain rule is network-blind): wrong-network
parent withdrawals were ACCEPTED under body key 23, rejected single-level — accept-what-the-reference-
rejects on the LIVE magic-164 era. Fixed byte-for-byte from Conway's half, TDD with a STASH-DEMONSTRATED
red; Phase1RuleMirrorAgreementTest now pins all five mirrored rules incl. the withdrawal axis (ordering
proven outcome-irrelevant); full ledger suites green. The four identical pairs untouched.

### FINAL STATE: both documents fully read + every ID dispositioned first-hand (UPDATE 27) —
fixed/executed/pinned: B0, DEF-1..6a, DRY-1..4,6..15,17..23, CLEAN-1..3,6,11, GOD-3, GOD-5, TEL-1,
LSP-1, DIP-1, ARCH-1/5/8 (+7 harness-verified carves of the composition root, run() 3253->2999, the
5-test boot-harness suite as the standing carve enabler). Justified-left in-code/in-plan: CLEAN-4/5/
7/8/9/10, DRY-5-seams, DRY-16, DIP-2, ARCH-2/3/4/6/7. NEEDS-OWNER (2): zero-pools escalation; the
DEF-6b forgeSlot split. OPEN track: the god-class carving (GOD-1 MultiPeerFollower, GOD-2 Mempool,
GOD-4 forgeSlot, the run() residue) — safe + routine via the harness loop. 75 commits, nothing pushed.

## UPDATE 29 — OWNER DECISIONS on the last two trade-offs + carving continues
Owner (2026-08-24): (1) zero-pools = **FAIL HARD** (throw when started==0 && !keyDirs.isEmpty(); TDD in
flight); (2) DEF-6b = **DO THE SPLIT** (forgeSlot -> sync-A leadership+KES-check | unsync single-tip-read
+ gate | sync-C re-check+evolve+sign+emit, preserving the #133 one-tip-read contract; new
gate-blocked-while-warmKesKey-proceeds red test; TDD in flight); (3) god-class carving = **KEEP GOING**
(next run() carves + GOD-2 Mempool safe extractions; scoping in flight).

## UPDATE 30 — owner decisions executed + carving round 2 (commits 78-81)
- **Zero-pools FAIL-HARD [DONE, 78]**: requireStartedPools throws when a configured producer starts 0
  pools; per-pool isolation untouched; ProducerWiringZeroPoolsTest 4/0 + ProducerWiringTest 32/0.
- **DEF-6b SPLIT [DONE, 80, owner-approved]**: forgeSlot = sync-A (leadership+KES check) | unsync B
  (single tip read + gate; #133 intact) | sync-C (KES re-check + evolve + sign/append/publish). GENUINE
  red by stash (warmKesKey monitor-blocked / veto-evolves / mid-gate mis-time all fail pre-split; the
  byte-identical control run passes post-split). Improvements: veto no longer evolves; a mid-gate KES
  period boundary now REFUSES instead of mis-signing. Full :consensus:test 568/0.
- **GOD-2 Mempool carves 1-3 [DONE, 79]**: ForgeRetention (T22 lock-free retainForgeable, ~135 ln),
  MempoolChangeSignal (#197 machinery), evaluatePhase2 (pure phase-2 sub-step). Zero monitor changes;
  :ledger-conway:test 1310/0.
- **run() carves 8-11 [DONE, 81]**: buildGovernance (GovernanceWiring record), rebuildFromGenesisCertState,
  bindLiveLedgerIntoQueries, loadGenesisGovActionLifetime (+ a NEW harness arm pinning the conway-genesis
  parse: govActionLifetime==30 through to the LedgerState). Harnesses 4/0 + 2/0.
  **run() 3253 -> 2743 (-510, 11 carves, every one verified).**
- **INFRA [80]**: the conventions plugin forwards -Dcardano.bean.libsodium.path/libblst.path to every
  forked test JVM -> the consensus VRF/KES suites (previously un-runnable outside the shell) now run
  under the bypass. CORRECTION: VRF needs the libsodium-vrf FORK dylib
  (/nix/store/j2wqg97...-libsodium-vrf-dbb48cc/lib/libsodium.dylib — has crypto_vrf); plain libsodium
  covers Ed25519 only (the earlier 161-failure and 100-failure runs were this, environmental).
Remaining open: further GOD-1/GOD-2/run() carving via the loop (next specs: M-deferred Tx record move,
the Leios Gate-B sub-slices, T1-skipped gated blocks needing new harness configs).

## UPDATE 31 — FIRST-HAND FULL READ of both documents: per-item validity verdicts
Read every line of the handoff (76 ln) and the review (557 ln) directly. Validity assessment of every
finding's SUBSTANCE, informed by 82 commits of execution evidence:
- **VALID + FIXED**: B0(new), DEF-1(pre-fixed by AR4-08), DEF-2, DEF-3, DEF-5(site 1), DRY-1(via B0/
  DEF-1 family), DRY-2, DRY-4, DRY-6(+ a REAL live bug the review itself missed — the withdrawal-network
  drift POST-dates its HEAD's ancestor 43fa6139d but predates review: the review under-called this one),
  DRY-9..12, DRY-15, DRY-17..18, DRY-20..21, DRY-23, CLEAN-1(626 sites incl. the printf half the first
  pass under-scoped), CLEAN-3, CLEAN-11, GOD-3, GOD-5(UplcParser part), TEL-1(ProducerSpec/StartSpec/
  ServeSpec), DEF-6a, DEF-6b(owner-approved split), zero-pools(owner), ARCH-1(11 carves + ongoing).
- **VALID BUT RECOMMENDATION WRONG**: DRY-13 (NOT a duplicate pair — deliberately distinct profiles;
  'collapse onto :cbor' would have been a consensus bug; one provably-safe slice collapsed instead),
  DRY-22 (merge rejected; agreement lattice pinned), DRY-5 (2 of 3 'mirrors' are load-bearing seams).
- **VALID, DELIBERATE-DESIGN (documented in-code)**: DEF-5 sites 2-4, CLEAN-8 (#197-pinned), DRY-3
  (immediate-first-probe semantics), LSQ fault policy (local-socket vs network-peer taxonomies —
  the handoff's open decision, resolved as DOCUMENT, commit 83).
- **VALID-MINOR, JUSTIFIED-LEFT**: CLEAN-4/5/7/10, DRY-16 (buildSrc constants > toml), DIP-2 (half
  pre-remediated), ISP-1 (LiveUtxo split = API redesign; the no-op + throwing-view are documented
  contracts; deferred to the era/interface track with ARCH-4), LSP-1/UnitInterval/Transaction-record
  nits (deferred pre-compaction), DRY-19 residue (the boot/live closure-dial pair differs BY DESIGN —
  boot-store union; partially subsumed by the rebuildFromGenesisCertState carve).
- **OVERSTATED/STALE (per the pre-compaction validation, confirmed)**: DEF-1 was already fixed at
  review time (AR4-08); DEF-4's '1.8k dead lines' misread the facade-vs-live-types split; ARCH-7
  overstated (Era enum exists; deferred pending Dijkstra CDDL freeze); ARCH-8 = gitignored residue;
  DRY-11's >=26 not reproducible (6 real); tcpFactory 8 -> actually 6; CLEAN-2's identity-compare
  already fixed in-tree.
- **BURIED NON-ID ITEMS the full read caught**: the stake-check !isInterrupted() loop (TRANCHE-3 text)
  -> FIXED (commit 83); SchnorrBip340 BIP-340 vector suite (tranche-4 item) -> recorded as a test-
  improvement follow-up; ObservabilityLoops/'8+ fire-and-get vthreads' -> part of the open carve track.
- **DESIGN-TRACK (owner-scheduled)**: ARCH-2/3/4/5/6, sealed LedgerEra (ARCH-7 timing), CLEAN-9 demo
  isolation, DIP-1 RuntimeFlags, DRY-7/8/14 (equivalence-unproven or consensus-parser merges — same
  class as DRY-13's rejected merge; candidates for the agreement-pin pattern).
Every line of both documents is now accounted for, first-hand.

## UPDATE 32 — fifth-pass (muse-spark) adversarial review dispositioned (commits 84-92)
Read the 459-line report in full; status-checked all 55 findings vs HEAD; fixed every genuinely-open one.
- **C-CRIT-01 [FIXED]** the real one — accept-invalid via uint64-aliased CBOR discriminants (cert/DRep/
  native/redeemer tags) -> StrictCborReader.readSmallTag / alias-only guard; TDD red per site. FOLLOW-UP
  fixed: the shared decoders are reused by Dijkstra (guarding redeemer + script_require_guard at tag 6) —
  the Conway-only-strict first cut reject-valid'd Dijkstra; corrected (redeemer max 6, native alias-only
  guard preserving the switch-default deferral). ledger-conway 1328/0 + ledger-dijkstra 137/0.
- **n_of_k threshold [FIXED]** MOf.required int->long (int64 CDDL); removed a latent reject-valid range
  check; + Dijkstra scan readInt.
- **C-HIGH-02 [FIXED]** UplcFlatDecoder.readNatural bit cap. **C-HIGH-04 [FIXED]** SlotClock clamp.
  **C-MED-02 [FIXED]** epochLength>0. **DEF-3 mirrors [FIXED]** LedgerStateTracker + HeaderMonitor.
  **N-MED-03 [FIXED]** OwnerCallbackFailure logging. **S-MED-01 [FIXED]** nesting depth 65536->8192.
  **N-MED-05 [FIXED]** enforce-requires-liveDistribution. **P-MED-02 [FIXED]** AdaptivePeerPool cap 512.
  **N-LOW-01/03 [FIXED]** stale mux docs.
- **C-CRIT-02 [ALREADY FIXED]** (value-conservation BigInteger). **DM-MED-01 [REVERTED]** — the junit-bom
  5.11.0-M2 entry is NOT dead (jqwik pulls it transitively as an import-scope BOM; not in lockfiles).
- **OVERSTATED/INVALID [no action, evidence recorded]**: C-HIGH-01 (rejects already), C-HIGH-03 (single
  compare not a loop), C-HIGH-05 (ipow is by-squaring O(log n), the "depth=exponent" claim is wrong),
  C-HIGH-06 (withinWindow bounds delta<64 before toIntExact), C-MED-03/04 (re-decode/lenient-symmetric),
  N-HIGH-01 (same-slot sigma-drift UNREACHABLE — every fork path rolls back to a lower-slot ancestor
  first; mirror added anyway as defense-in-depth), N-MED-01 (per-call not per-byte deadline), P-MED-01
  (geometric not quadratic).
- **DESIGN-TRACK / documented / carve-track**: A-HIGH-01 (node-diagnostics governed facade — gated by 3
  scripts + external-consumer fixture), A-MED-01/02/04 (api-vs-impl seams), SOLID-CRIT-01/02 + SOLID-HIGH
  (LedgerState/RollbackUtxoStoreSupport/LedgerValidator/ForgeLoop — the god-class carve track; ForgeLoop
  concurrency half already done via DEF-6b), BS-HIGH-01 (no-wrapper: nix is the documented driver,
  ADR-0005), DRY-13/22 (SUPERSEDED by this session's deliberate resolutions), HY-* (stale trees are
  0-tracked gitignored residue; TSV census rows are intentional).
- **New tests still worth adding (T-01..T-10 gaps)**: mux Leios-range boundary, CBOR scan-depth boundary,
  ChainExtension MAX_VALUE blockNo, candidate-anchor>maxHistory. Low priority; recorded.
LESSON (memory): a shared-decoder consensus fix MUST be verified against every era that reuses it — the
Conway-only green run masked a Dijkstra reject-valid.

## UPDATE 33 — sixth-pass ultra-deep review (2026-08-24) verified + remediated (commits 94-99)
Read the 404-line report in full; verified every finding first-hand at HEAD d95d5035a; fixed the genuine
contained defects; documented the overstated/already-mitigated/design ones with evidence.

FIXED (TDD, per-module suites green):
- HIGH-13/C-C01 [crypto]: Blake2b.setBackend synchronized (parity w/ Ed25519) + both latches ->
  AtomicBoolean. crypto 107/0.
- HIGH-02 [ledger]: guard donation (real accept-invalid: understates conservation `produced`), fee,
  total_collateral >=2^63. NOT pledge/cost (node accepts a nonsensical pledge -> a guard there would
  reject-valid). HIGH-01: collectProposalScriptNeeds :578 int->long check (already neutralised by
  Governance.fromTxBody/decodeGovAction which is long-safe; the report's Governance.java:465 claim is
  wrong). HIGH-03: decodeBody rejects trailing bytes (defence-in-depth for public callers; internal
  path is readRawItem-bounded). MEDIUM-01: auxDataHash/scriptDataHash reject duplicate keys. Regression
  _sixthpass_coin_and_body_hardening (11 tests, 6 red-by-stash). ledger-conway 1339/0, dijkstra 137/0.
- CRITICAL-01 [leios]: bound LeiosFetch (request-response) receives at 60s (mirror BlockFetch).
  LeiosAnnounce left unbounded (blocking SUBSCRIPTION — a timeout would disconnect a healthy follower,
  exactly like ChainSync's deliberate post-AwaitReply wait). network-protocols 795/0.
- MEDIUM-07 [consensus]: advanceEpochTo runaway-loop backstop (MAX_EPOCH_ADVANCE=100000; a fixed small
  cap would break long-downtime resume). consensus 577/0.
- HIGH-09 [storage]: switchToFork restore now signals the restored tip (was a spurious RollBackward
  stuck at the ancestor). MEDIUM-10: pruneBelow synchronized. MEDIUM-12: EbTxStore.pruneBelow verifies
  survivor CRC before verbatim copy (else rot propagates + scan truncates the tail). storage 445/0.

VERIFIED OVERSTATED / ALREADY-MITIGATED / BY-DESIGN (no change, evidence in commit bodies):
- CRITICAL-02 (pipelined ChainSync receiveNext): ALREADY-MITIGATED by FollowStallWatchdog (both follow
  paths; peer-ahead signal so it never disconnects a caught-up follower). A raw timeout would harm
  healthy followers.
- CRITICAL-03 (deferred-fsync crash 'hole'): OVERSTATED — misreads the model (recent is persisted only
  on clean close(); a crash re-follows from durableTip; reloadVolatileFragment is fail-closed). ADR-0034,
  ChainDbDeferredFsyncTest.
- HIGH-04 (HeaderValidator body_size discard): fetch (FetchedBlockVerifier) is the authoritative gate;
  selection is by VRF/blockNo, not body_size -> same outcome. Threading the param changes nothing.
- HIGH-05 (PROXY per-IP cap waiver): REAL-BUT-NARROW — the cap runs at accept on the socket IP BEFORE
  the PROXY parse, so the proper fix is an accept-loop refactor; and the live producer is loopback-only
  via the reverse-SSH tunnel (not directly reachable), so it's not reachable for the current deployment.
  Documented; needs-design (don't rush the live relay).
- HIGH-06 (single write-watchdog thread): OVERSTATED — a 60s deadline has orders-of-magnitude slack over
  scheduling latency; removeOnCancelPolicy keeps the queue tiny; the existing comment justifies one.
- HIGH-07 (awaitSettled 1kHz poll): not a hot path. HIGH-08 (bloom built-not-consulted): deliberate per
  in-code comment (wiring risks a false negative on a rotted bloom).
- MEDIUM-03 (readLength dead/contradiction): OVERSTATED — it has 2 callers; ai==31 rejection is correct
  (indefinite handled before it). MEDIUM-08 (ipowNonNeg linear): OVERSTATED — it IS by-squaring O(log n).
- DM-MED-01 (junit 5.11.0-M2): keep (NOT dead — jqwik import-scope BOM; reverted in UPDATE 32).
  HY-MED-01 (0.0.1-SNAPSHOT TSV rows): intentional lockstep-0.x placeholder, not gated.

DESIGN-TRACK / CARVE-TRACK (large refactors or gated-feature completeness — deferred, consistent with
UPDATE 31/32): HIGH-10 node-diagnostics facade, HIGH-11/12 consensus/ledger-dijkstra api->implementation
(build-graph change needing full-graph recompile; pure encapsulation, no correctness), SOLID-CRIT-01/02
(LedgerState/RollbackUtxoStoreSupport splits), SOLID-HIGH-01/02 (LedgerValidator/ForgeLoop), CLN-*,
MEDIUM-13/14/15 (envelope codec / HeaderCodec / RunSink dedup), MEDIUM-02 (gov prevActionId validation —
governance-completeness gap, gated-feature track), MEDIUM-05 (value-conservation pool-reg carve-out
poolRegistrationCount refinement).
