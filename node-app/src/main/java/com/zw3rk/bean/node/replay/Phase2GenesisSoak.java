/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxInputPlan;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.sync.ValidationTimers;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * The {@code --phase2} hook of the from-genesis validating replay (ADR-0027; Incr 1 = Conway, G3 =
 * the pre-Conway backfill). As {@link GenesisReplayMain} replays settled history through the
 * production path, this re-checks every <b>phase-2-era</b> script-bearing transaction's phase-2
 * (Plutus) validity against the chain's recorded {@code is_valid} flag — the comprehensive form of
 * the windowed HE-C5 differential, run at disk speed over the full settled multi-era history.
 *
 * <p><b>The phase-2 eras (ADR-0027 G3).</b> Plutus activated before Conway, so the soak evaluates
 * three block arms, not just Conway:
 *
 * <ul>
 *   <li><b>Alonzo</b> (arm {@value #ALONZO_ARM}) — PlutusV1, protocol major 5/6 (cost-model variant
 *       A). A still-TPraos era: slot + protocol version come from the 15-field TPraos header.
 *   <li><b>Babbage</b> (arm {@value #BABBAGE_ARM}) — PlutusV1 + PlutusV2, protocol major 7/8
 *       (variant A). The first Praos era; reference inputs + inline datums first appear here.
 *   <li><b>Conway</b> (arm {@value #CONWAY_ARM}) — PlutusV1 + PlutusV2 + PlutusV3 (Incr 1; V1/V2
 *       variant B/D, V3 variant C/E by protocol version).
 * </ul>
 *
 * The earlier non-phase-2 segwit eras (Shelley→Mary, arms 2–4) carry their outputs into the UTxO
 * but evaluate nothing (no Plutus). The check itself is era-agnostic: the {@link
 * com.zw3rk.bean.ledger.conway.WitnessSet} decode + {@link Phase2Validator} are shared across
 * all segwit eras, and {@code Phase2Validator.evaluateScripts} already selects the V1/V2 cost-model
 * variant by protocol version — so the same code path correctly costs an Alonzo V1, a Babbage V2,
 * and a Conway V3 script under exactly the variant its era + protocol version dictated.
 *
 * <p>Per phase-2 block, for each transaction that carries Plutus scripts/redeemers ({@code
 * witnessSet().hasPlutus()}), it resolves the tx's inputs from the carried full-output UTxO
 * (evolved across the block via an {@link OverlayUtxoMap} so an intra-block Plutus spend resolves),
 * evaluates the scripts through the production {@link Phase2Validator}, and compares the recomputed
 * verdict to the block's {@code is_valid}. This is exactly {@link
 * com.zw3rk.bean.node.BlockValidator#phase2Divergences} on the from-genesis stream, with the
 * carried UTxO standing in for the live ledger view.
 *
 * <p><b>Divergence classes</b> (ADR-0027 acceptance predicate):
 *
 * <ul>
 *   <li><b>DANGEROUS</b> — bean computes VALID but the chain marked {@code is_valid=false}. This
 *       MUST be 0: it is the safety property — bean must never accept a tx the chain rejected.
 *   <li><b>SAFE-DIRECTION</b> — bean computes INVALID but the chain marked {@code is_valid=true}.
 *       Conservative (bean would reject a tx the chain accepted); the byte-exact target is 0 here
 *       too, but it does not break the enforce-safety property.
 * </ul>
 *
 * <p><b>Cost model (per epoch — ADR-0027 G2.5/G4).</b> Conway's {@code cost_models} evolved across
 * the era (PV9→PV10→PV11 + governance {@code ParameterChange} actions), so a single static model
 * mis-budgets script txs at earlier epochs (safe-direction divergences). The soak phase-2-evaluates
 * each block against the cost model <b>active at that block's epoch</b>, sourced — in priority
 * order — from:
 *
 * <ol>
 *   <li><b>The EXACT vendored table</b> ({@link EpochCostModelTable}) — the captured on-chain
 *       {@code cost_models} per epoch (koios ground truth). This is byte-exact: it carries the
 *       precise hard-fork-introduced coefficient changes the gov-derivation could not reconstruct,
 *       so the safe-direction residual collapses to ~0. Preferred for the historical replay.
 *   <li><b>The gov-derived {@link Phase2CostModelTracker}</b> — the fallback when no exact table is
 *       vendored for the network: it folds the same governance state machine the live follow uses
 *       (seeded self-contained from the genesis files, the V3 model from {@code
 *       conway-genesis.json} / a snapshot) across the replay's blocks, exposing the enacted {@link
 *       ProtocolParams} per epoch. Approximate for historical blocks (it misses changes not
 *       reconstructable from the genesis seed).
 *   <li><b>A single static model</b> — when neither is wired (the unit fixture, or {@code --phase2}
 *       without a table or genesis files): the Incr 1/G2 behavior, where a {@code
 *       cost_models}-change inside the span surfaces as a safe-direction divergence.
 * </ol>
 *
 * <p><b>Per-block protocol version (G4 — FIX 2).</b> The PlutusV1/V2 cost-model <em>shape</em> is
 * protocol-version-dependent (variant A pre-Chang, B on Conway PV9/PV10, D on PV11 — B↔D differ on
 * the legacy integer-division builtins). The soak sources each Conway block's protocol major from
 * its <b>header</b> ({@code header_body}'s {@code protocol_version = [major, minor]} — the PV
 * source for the from-genesis staking replay, which has no HardForkCombinator enactment) and passes
 * it to {@code Phase2Validator.evaluateScripts(..., protocolMajor)}, so a division-using V1/V2
 * script at an earlier PV is costed under exactly the variant its protocol version dictated — not
 * the PV-11 default, which over-budgeted them into the soak's V2/V1 safe-direction residual
 * (ADR-0027).
 *
 * <p><b>SlotTime.</b> The network {@link SlotTime} (the {@code 8b228174} validRange→POSIX fix) is
 * passed to the validator so the {@code ScriptContext} validity interval is built in POSIX time —
 * the ledger's unit. Without it every time-locked validator (DEX deadline checks) reads a raw slot
 * and spuriously diverges (the HE-C5 raw-slot artifact).
 *
 * <p><b>UTxO carry.</b> The carried map holds the full resolved {@link UtxoEntry} (coin, payment +
 * staking credential, assets, datum, reference script) — what phase-2 needs — built from {@link
 * Transaction.Output} via {@link LedgerValidator#entryOf}. {@link GenesisReplayMain}'s primary
 * replay carries only coin (the genesis-scale {@code ShardedCoinUtxoMap}); this is a parallel
 * full-output view populated only when {@code --phase2} is on. Outputs are accumulated from every
 * <b>segwit-era</b> block (Shelley onward) so a Conway script tx can resolve an input produced in
 * any prior segwit era; Byron outputs are coin-only and not script-spendable, so they are not
 * carried here. The carry is a {@link CompactUtxoMap} (NDC-R8): one packed byte array per output,
 * decoded to a {@link UtxoEntry} only when a script transaction resolves it, because the decoded
 * form (795-935 bytes per entry, measured) does not fit a 10 GB heap at mainnet's ~11-12 M entries.
 *
 * <p><b>Threading.</b> The fold itself is single-threaded — feed blocks from the one replay thread;
 * {@link #observeChunk}/{@link #checkConwayBlock} are not safe to call concurrently. The
 * <em>per-redeemer phase-2 evaluation</em>, however, is optionally offloaded to a worker pool
 * (constructor {@code parallelism > 0}, wired from {@code -Dcardano.bean.phase2.parallel=N}), so
 * the from-genesis soak stops being single-thread-CPU-bound on the CEK machine. This is sound
 * because the soak replays <b>settled</b> history: each redeemer's phase-2 verdict is a pure
 * function of {@code (tx, witnessSet, the entries it resolves from the UTxO, the per-epoch cost
 * model, the protocol version)}, and the fold advances the UTxO on the <b>chain's recorded {@code
 * is_valid}</b> — never on bean's recomputed verdict. So evaluations are independent. In parallel
 * mode {@link #checkConwayBlock} captures, sequentially, a <b>frozen immutable snapshot</b> of
 * exactly the UTxO entries the tx resolves ({@code inputs ∪ referenceInputs ∪ collateral}) into a
 * {@link Phase2Task}, submits the task, and races ahead applying outputs — so the task never
 * observes the still-evolving working/carried map. The divergence counters are {@link LongAdder}s
 * (order-independent totals, concurrency-safe); the ordered fold counters (e.g. {@code
 * conwayBlocks}) stay on the fold thread. The default ({@code parallelism == 0}) is the original,
 * byte-for-byte sequential behaviour. Call {@link #close()} before reading the summary so every
 * submitted task has completed.
 *
 * <p>The phase-2 eval path is verified thread-safe: {@code Phase2Validator.evaluateScripts} +
 * {@code CekMachine.evaluateWithinBudget} are static and stateless (the {@code CostModel} is a
 * per-eval instance; {@code DeepStack.run} spawns a fresh thread; the CEK stepper allocates a fresh
 * stack per call), and the native crypto (blst / libsodium) allocates a per-call {@code
 * Arena.ofConfined()} over a read-only {@code Arena.global()} symbol lookup — no shared scratch.
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link GenesisReplayMain}
 * (a {@code main()} driver). Its output is a soak report — a <b>harness result, not consensus
 * evidence</b>: the node never consults it to accept, reject, forge or serve anything, and a
 * divergence here cannot by itself corrupt node state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class Phase2GenesisSoak {

  private static final System.Logger LOG = System.getLogger(Phase2GenesisSoak.class.getName());

  private static final HexFormat HEX = HexFormat.of();

  /** Conway's arm in the {@code cardanoBlock} union (= 7). */
  private static final int CONWAY_ARM = Era.CONWAY.blockArm();

  /**
   * Alonzo's arm in the {@code cardanoBlock} union (= 5) — the first phase-2 (PlutusV1) era. A
   * still-TPraos era (protocol major 5/6).
   */
  private static final int ALONZO_ARM = Era.ALONZO.blockArm();

  /**
   * Babbage's arm in the {@code cardanoBlock} union (= 6) — PlutusV1 + PlutusV2 (protocol major
   * 7/8). The first Praos era, so its header carries the Praos {@code protocol_version}.
   */
  private static final int BABBAGE_ARM = Era.BABBAGE.blockArm();

  /**
   * Dijkstra's arm in the {@code cardanoBlock} union (= 8). Its blocks are not phase-2 evaluated
   * here; their UTxO is carried level by level ({@link #carryDijkstraBlock}, P30).
   */
  private static final int DIJKSTRA_ARM = Era.DIJKSTRA.blockArm();

  /**
   * The level projection of a Dijkstra block, held explicitly rather than read from the process
   * ({@link TxLevelProjection#active()}): {@link GenesisReplayMain} arms none, and the projection
   * that judges a hierarchy at decode must be the one that folds it.
   */
  private static final TxLevelProjection DIJKSTRA_LEVELS = DijkstraTxLevels.INSTANCE;

  /**
   * The per-epoch cost-model source for the soak (ADR-0027 Incr 2.5): the {@link ProtocolParams} —
   * including the {@code cost_models} — to phase-2-evaluate a Conway block at {@code slot} against.
   * Implemented in production by {@link Phase2CostModelTracker} (which folds the live-follow
   * governance state machine from genesis and re-parses the enacted pparams per epoch); a
   * regression supplies a deterministic implementation to assert the per-epoch selection.
   */
  @FunctionalInterface
  public interface PerEpochCostModel {
    /** The cost model active at the epoch the absolute {@code slot} falls in. */
    ProtocolParams forSlot(long slot);
  }

  /**
   * A per-epoch cost-model source that <b>folds the chain</b> (ADR-0027 G2.5/G4): unlike the pure
   * {@link PerEpochCostModel} lookup ({@link EpochCostModelTable}, the vendored table), a fold
   * observes every segwit-era block in chain order to <em>derive</em> the per-epoch cost models
   * from the chain's own state — the live-follow governance state machine ({@link
   * Phase2CostModelTracker}) and/or the pre-Conway on-chain {@code update} PPUs ({@link
   * ChainDerivedCostModels}). The soak feeds each block into {@link #applyBlock} before
   * phase-2-evaluating it, then selects the model with {@link #forSlot}. This is what makes the
   * soak oracle-grade on any network <b>without</b> a vendored per-network cost-model table — the
   * cost models are on the chain, and the soak replays the chain from genesis, so it folds them.
   */
  public interface PerEpochCostModelFold extends PerEpochCostModel {
    /**
     * Fold one block (in chain order) so the per-epoch derivation is up to date by the time the
     * block at the new epoch is phase-2'd: accumulate its pre-Conway {@code update} PPUs / advance
     * the Conway governance enactment across any epoch boundary it crosses.
     */
    void applyBlock(LedgerPoint point, byte[] rawBlock);
  }

  /**
   * The <b>enacted</b> protocol major per slot (ADR-0027 G4 — the V3 variant-C fix). The block
   * header advertises an upgrade <em>before</em> consensus enacts it, so in the hard-fork window
   * the header PV runs ahead of the enacted PV; the cost-model variant (V3 C vs E) and the PV9
   * deposit-cert must use the <b>enacted</b> version, which this supplies. Implemented in
   * production by {@link EnactedProtocolVersion} (the koios-verified per-epoch enacted-PV table); a
   * regression injects a deterministic lookup. {@code null} ⇒ fall back to the block-header PV (the
   * pre-G4 behaviour).
   */
  @FunctionalInterface
  public interface EnactedPv {
    /** The enacted protocol major in force at the epoch the absolute {@code slot} falls in. */
    int forSlot(long slot);
  }

  /**
   * The static fallback cost-model pparams (the Incr 1/G2 behavior). Used when no {@link #perEpoch}
   * source is wired (the unit fixture, or {@code --phase2} without genesis files), and when {@link
   * #checkConwayBlock(ConwayBlockBody)} is driven without an epoch.
   */
  private final ProtocolParams pparams;

  /**
   * The from-genesis cost-model <b>fold</b> that derives {@code cost_models} across epoch
   * boundaries (ADR-0027 Incr 2.5 / G2.5), or {@code null} for the static fallback / the pure
   * vendored-table lookup. When wired, {@link #observeChunk} folds <em>every</em> segwit-era block
   * into it (in chain order) so the derivation is up to date by the time each block is phase-2'd.
   * Two implementations: the gov-derived {@link Phase2CostModelTracker} (Conway only) and the fully
   * chain-derived {@link ChainDerivedCostModels} (all eras, the network-agnostic source — no
   * vendored table needed).
   */
  private final PerEpochCostModelFold tracker;

  /**
   * The per-epoch cost-model lookup the soak selects with (ADR-0027 Incr 2.5), or {@code null} for
   * the static fallback. In production it is the {@link #tracker}'s {@link
   * Phase2CostModelTracker#forSlot}; a regression injects a deterministic lookup to assert the
   * per-epoch selection without driving a full from-genesis enactment.
   */
  private final PerEpochCostModel perEpoch;

  /**
   * The enacted protocol-version source (ADR-0027 G4), or {@code null} to fall back to the block
   * header's advertised PV. When wired, {@link #observeChunk} costs each Conway block under the
   * <b>enacted</b> PV for its epoch (the koios-verified {@link EnactedProtocolVersion}) — so a
   * pre-vanRossem V3 division script in the HF window is costed under variant C (the enacted PV10),
   * not variant E (the header's advertised PV11).
   */
  private final EnactedPv enactedPv;

  /** The network slot→POSIX conversion for the ScriptContext validity interval. */
  private final SlotTime slotTime;

  /** Print one running-tally line every N Conway blocks carrying a script tx (0 = silent). */
  private final int progressEvery;

  /**
   * The worker pool for concurrent phase-2 evaluation, or {@code null} for the (default) sequential
   * path. When non-null, {@link #checkConwayBlock} submits an immutable {@link Phase2Task} per
   * script tx instead of evaluating inline. A {@link ThreadPoolExecutor} with a bounded queue and a
   * {@link ThreadPoolExecutor.CallerRunsPolicy}: when the queue fills, the fold thread runs the
   * task itself — natural backpressure that bounds memory and preserves correctness. {@link
   * #close()} drains it before the summary reads the counters.
   */
  private final ThreadPoolExecutor pool;

  /**
   * The carried full-output UTxO: {@code (txId, index) -> resolved entry}. Populated from every
   * segwit-era block's outputs (Shelley onward) and consumed as inputs are spent, so a Conway
   * script tx resolves any prior segwit output. Distinct from {@link GenesisReplayMain}'s coin-only
   * genesis-scale map. Held compactly ({@link CompactUtxoMap}); {@link UtxoEntry} objects exist
   * only for what a transaction reads.
   */
  private final CompactUtxoMap utxo = new CompactUtxoMap();

  /** The size of the carried full-output UTxO (measurement hook; call on the fold thread). */
  int carriedUtxoSize() {
    return utxo.size();
  }

  /**
   * The carried UTxO's structure split (measurement hook for the heap probe; fold thread only):
   * entries in the compact form, entries kept as full objects, and the compact bytes retained.
   */
  String carriedUtxoStats() {
    return "carriedCompact="
        + utxo.compactSize()
        + " carriedOverflow="
        + utxo.overflowSize()
        + " carriedCompactBytes="
        + utxo.compactBytesEstimate();
  }

  // ── running tally ────────────────────────────────────────────────────────
  // The block counters are incremented only on the fold thread (ordered, never by a worker), so a
  // plain long is correct. The remaining tallies may be incremented by worker threads in parallel
  // mode, so they are LongAdders: lock-free, concurrency-safe, and their final sum is
  // order-independent (every script tx contributes exactly once, regardless of which thread
  // evaluates it).
  //
  // phase2Blocks/phase2ScriptTxs count EVERY phase-2 era's blocks/script-txs (Alonzo V1, Babbage
  // V1/V2, Conway V1/V2/V3 — ADR-0027 G3), not only Conway. The legacy accessors conwayBlocks() /
  // conwayScriptTxs() are retained as aliases (they read these fields) so existing callers/tests
  // are
  // unchanged; the per-era breakdown below makes the backfill observable in the summary.
  private long phase2Blocks;
  private long alonzoBlocks; // arm 5 — PlutusV1
  private long babbageBlocks; // arm 6 — PlutusV1 + PlutusV2
  private long conwayBlocks; // arm 7 — PlutusV1 + PlutusV2 + PlutusV3
  private final LongAdder phase2ScriptTxs = new LongAdder();
  private final LongAdder redeemersEvaluated = new LongAdder();
  // The from-genesis validation-cost split (ValidationTimers): null unless a driver arms it with
  // setValidationTimers. The soak attributes each script-bearing tx's phase-2 evaluation to
  // body.plutus and counts its witness-set scripts by language toward the timers' window. In the
  // parallel soak the evaluation runs on worker threads, so body.plutus is worker-time there
  // (it can exceed the fold thread's wall); the sequential path attributes exact spans.
  private volatile ValidationTimers validationTimers;
  private final LongAdder matched = new LongAdder();
  private final LongAdder unjudged = new LongAdder();
  private final LongAdder dangerous =
      new LongAdder(); // bean VALID, chain is_valid=false — MUST be 0
  private final LongAdder safeDirection = new LongAdder(); // bean INVALID, chain is_valid=true
  private final LongAdder threw = new LongAdder(); // phase-2 evaluation threw (a divergence)
  // NDC-1 (MonitoredRule.PLUTUS_TEXT_MEMORY, count mode): script txs the legacy bytes measure
  // passed but the semantics variant's character measure would have failed. A chain-VALID one is
  // the
  // harmful direction (the rule would reject what the chain accepted) and must be 0; a
  // chain-INVALID
  // one is the benign repair. Both are zero when the rule is enforced (the verdict itself moved).
  private final LongAdder textHarmful = new LongAdder();

  /**
   * Diagnostic (enacted-PV source wired only): blocks whose header advertised a protocol major
   * different from the enacted major they were costed under, and the blocks counted. A non-zero
   * count is the normal hard-fork-window signature (the header runs ahead of the enacted major); it
   * shows how many blocks the enacted-PV source re-costed relative to the header.
   */
  private final LongAdder headerDiffersFromEnacted = new LongAdder();

  private final LongAdder pvBlocksCounted = new LongAdder();
  private final LongAdder textRepaired = new LongAdder();

  /**
   * WS74: the L-SDH replay. Off unless {@link #enableScriptIntegrityReplay} is called. Each decoded
   * transaction of a phase-2-era block is judged by {@link LedgerValidator#judgeScriptIntegrity} —
   * the block path's own L-SDH judgement — against the view entering the transaction, the block's
   * per-epoch cost models and the block's protocol major ({@link #protocolMajorFor}); and again at
   * {@link Phase2Validator#DEFAULT_PROTOCOL_MAJOR}, the value an unwired caller falls back to.
   */
  private boolean scriptIntegrityReplay;

  /** WS74: with {@link #scriptIntegrityReplay}, skip the phase-2 evaluation itself. */
  private boolean scriptIntegrityOnly;

  /** WS74: L-SDH tallies keyed by the protocol major each transaction was judged under. */
  private final Map<Integer, ScriptIntegrityTally> scriptIntegrity = new java.util.TreeMap<>();

  /** WS74: the first {@link #SDH_DETAIL_CAP} mismatches, under either major. */
  private final List<String> scriptIntegrityDetails = new ArrayList<>();

  private static final int SDH_DETAIL_CAP = 50;

  /** WS74: one protocol major's L-SDH counts. */
  private static final class ScriptIntegrityTally {
    long transactions;
    long notJudged;
    long judged;
    long declaredHash;
    long declaredHashNoRedeemers;
    long matched;
    long mismatched;
    long judgedAtDefault;
    long mismatchedAtDefault;
  }

  /**
   * WS74: judge every decoded transaction's {@code script_data_hash} as the block path does (see
   * {@link #scriptIntegrityReplay}); with {@code skipPhase2}, evaluate no scripts.
   */
  public void enableScriptIntegrityReplay(boolean skipPhase2) {
    this.scriptIntegrityReplay = true;
    this.scriptIntegrityOnly = skipPhase2;
  }

  private void judgeScriptIntegrity(
      ConwayBlockBody.BlockTransaction bt,
      Map<Transaction.Input, UtxoEntry> view,
      ProtocolParams epochParams,
      int protocolMajor,
      int arm) {
    ScriptIntegrityTally t =
        scriptIntegrity.computeIfAbsent(protocolMajor, k -> new ScriptIntegrityTally());
    t.transactions++;
    LedgerValidator.ScriptIntegrityJudgement judged =
        LedgerValidator.judgeScriptIntegrity(bt, view, epochParams, protocolMajor, null);
    if (!judged.judged()) {
      t.notJudged++;
      return;
    }
    t.judged++;
    if (com.zw3rk.bean.ledger.conway.ConwayTx.scriptDataHash(bt.bodyBytes()) != null) {
      t.declaredHash++;
      if (bt.witnessSet().redeemers().isEmpty()) {
        t.declaredHashNoRedeemers++;
      }
    }
    String id = HEX.formatHex(bt.tx().txId());
    if (judged.mismatch().isEmpty()) {
      t.matched++;
    } else {
      t.mismatched++;
      sdhDetail(arm, protocolMajor, id, judged);
    }
    if (protocolMajor == Phase2Validator.DEFAULT_PROTOCOL_MAJOR) {
      return;
    }
    LedgerValidator.ScriptIntegrityJudgement atDefault =
        LedgerValidator.judgeScriptIntegrity(
            bt, view, epochParams, Phase2Validator.DEFAULT_PROTOCOL_MAJOR, null);
    if (atDefault.judged()) {
      t.judgedAtDefault++;
      if (atDefault.mismatch().isPresent()) {
        t.mismatchedAtDefault++;
        sdhDetail(arm, Phase2Validator.DEFAULT_PROTOCOL_MAJOR, id, atDefault);
      }
    }
  }

  private void sdhDetail(
      int arm, int major, String id, LedgerValidator.ScriptIntegrityJudgement judged) {
    if (scriptIntegrityDetails.size() < SDH_DETAIL_CAP) {
      scriptIntegrityDetails.add(
          "arm="
              + arm
              + " major="
              + major
              + " tx="
              + id
              + " "
              + LedgerValidator.scriptIntegrityMessage(judged.mismatch().orElseThrow()));
    }
  }

  /** WS74: total L-SDH mismatches under each block's own protocol major. */
  public long scriptIntegrityMismatches() {
    long n = 0;
    for (ScriptIntegrityTally t : scriptIntegrity.values()) {
      n += t.mismatched;
    }
    return n;
  }

  /** WS74: print the L-SDH tallies, one line per protocol major, and the first mismatches. */
  public void printScriptIntegritySummary() {
    if (!scriptIntegrityReplay) {
      return;
    }
    for (Map.Entry<Integer, ScriptIntegrityTally> e : scriptIntegrity.entrySet()) {
      ScriptIntegrityTally t = e.getValue();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[l-sdh] major=%d txs=%d notJudged=%d judged=%d declaredHash=%d"
                  + " declaredHashNoRedeemers=%d match=%d MISMATCH=%d | at-PV%d: judged=%d"
                  + " mismatch=%d",
              e.getKey(),
              t.transactions,
              t.notJudged,
              t.judged,
              t.declaredHash,
              t.declaredHashNoRedeemers,
              t.matched,
              t.mismatched,
              Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
              t.judgedAtDefault,
              t.mismatchedAtDefault));
    }
    for (String d : scriptIntegrityDetails) {
      LOG.log(System.Logger.Level.INFO, "[l-sdh] mismatch " + d);
    }
  }

  /**
   * The static-cost-model constructor (the Incr 1/G2 fallback + the unit fixture).
   *
   * @param pparams the static fallback cost-model protocol parameters (from a Conway snapshot)
   * @param slotTime the network slot→POSIX conversion, or {@code null} for the legacy raw-slot path
   * @param progressEvery print a running tally every N script-bearing Conway blocks (0 = silent)
   */
  public Phase2GenesisSoak(ProtocolParams pparams, SlotTime slotTime, int progressEvery) {
    // Delegate to the full 5-arg constructor (no tracker, no per-epoch source) — passing `null` to
    // either 4-arg overload would be ambiguous between the tracker and the per-epoch-source forms.
    this(pparams, (Phase2CostModelTracker) null, (PerEpochCostModel) null, slotTime, progressEvery);
  }

  /**
   * The per-epoch-cost-model constructor (ADR-0027 Incr 2.5): the soak folds every segwit block
   * into {@code tracker} and phase-2-evaluates each Conway block against the cost model active at
   * its epoch (the tracker's per-slot lookup). {@code pparams} stays the static fallback for any
   * block whose epoch is unresolvable (and for {@link #checkConwayBlock(ConwayBlockBody)} without
   * an epoch).
   *
   * @param pparams the static fallback cost-model protocol parameters (may be {@code null})
   * @param tracker the per-epoch cost-model source, or {@code null} for the static fallback
   * @param slotTime the network slot→POSIX conversion, or {@code null} for the legacy raw-slot path
   * @param progressEvery print a running tally every N script-bearing Conway blocks (0 = silent)
   */
  public Phase2GenesisSoak(
      ProtocolParams pparams,
      Phase2CostModelTracker tracker,
      SlotTime slotTime,
      int progressEvery) {
    this(pparams, tracker, tracker == null ? null : tracker::forSlot, slotTime, progressEvery);
  }

  /**
   * The <b>chain-derived</b> per-epoch-cost-model constructor (ADR-0027 G2.5/G4 — the principled,
   * network-agnostic source): the soak folds every segwit block into {@code fold} (which derives
   * the per-epoch {@code cost_models} from the chain's genesis config + on-chain governance/PPUs —
   * {@link ChainDerivedCostModels}) and phase-2-evaluates each block against the model {@code fold}
   * selects for its epoch. Unlike the vendored {@link EpochCostModelTable}, this needs <b>no
   * per-network table</b> — the cost models are on the chain. {@code enactedPv} (when non-null)
   * supplies the enacted protocol version per slot (the FIX-2 V1/V2 variant); {@code parallelism >
   * 0} offloads the per-redeemer evaluation to that many workers (the {@code fold} itself stays on
   * the fold thread).
   *
   * @param pparams the static fallback for any block whose epoch is unresolvable (may be {@code
   *     null})
   * @param fold the chain-derived per-epoch cost-model fold (folded per block, selected per slot)
   * @param enactedPv the enacted-PV source, or {@code null} to fall back to the block-header PV
   * @param slotTime the network slot→POSIX conversion, or {@code null} for the legacy raw-slot path
   * @param progressEvery print a running tally every N script-bearing blocks (0 = silent)
   * @param parallelism worker count for concurrent phase-2 evaluation (0 = sequential)
   */
  public Phase2GenesisSoak(
      ProtocolParams pparams,
      PerEpochCostModelFold fold,
      EnactedPv enactedPv,
      SlotTime slotTime,
      int progressEvery,
      int parallelism) {
    this(
        pparams,
        fold,
        fold == null ? null : fold::forSlot,
        enactedPv,
        slotTime,
        progressEvery,
        parallelism);
  }

  /**
   * The EXACT per-epoch-cost-model constructor (ADR-0027 G2.5/G4 — the byte-exact source): the soak
   * phase-2-evaluates each Conway block against the cost model {@code perEpoch} selects for the
   * block's epoch, with <b>no governance fold</b> — {@code perEpoch} is the vendored {@link
   * EpochCostModelTable}, the captured on-chain {@code cost_models} per epoch (ground truth). This
   * is preferred over the gov-derived {@link Phase2CostModelTracker} for the historical replay,
   * which only <em>approximates</em> the per-epoch models. The header is still decoded per block
   * (slot + protocol version) so the FIX-2 V1/V2 variant is per-block-PV-correct.
   *
   * @param pparams the static fallback for any block whose epoch is unresolvable (may be {@code
   *     null})
   * @param perEpoch the exact per-epoch cost-model source (the vendored table)
   * @param slotTime the network slot→POSIX conversion, or {@code null} for the legacy raw-slot path
   * @param progressEvery print a running tally every N script-bearing Conway blocks (0 = silent)
   */
  public Phase2GenesisSoak(
      ProtocolParams pparams, PerEpochCostModel perEpoch, SlotTime slotTime, int progressEvery) {
    this(
        pparams,
        (Phase2CostModelTracker) null,
        perEpoch,
        (EnactedPv) null,
        slotTime,
        progressEvery,
        0);
  }

  /**
   * As {@link #Phase2GenesisSoak(ProtocolParams, PerEpochCostModel, SlotTime, int)} (the byte-exact
   * vendored-table source) but with optional <b>concurrent phase-2 evaluation</b>: {@code
   * parallelism > 0} offloads each script tx's evaluation to a fixed pool of {@code parallelism}
   * workers (see {@link #pool}); {@code 0} keeps the sequential path. The production driver wires
   * this from {@code -Dcardano.bean.phase2.parallel=N}. {@link #close()} must be called before the
   * summary is read.
   */
  public Phase2GenesisSoak(
      ProtocolParams pparams,
      PerEpochCostModel perEpoch,
      SlotTime slotTime,
      int progressEvery,
      int parallelism) {
    this(pparams, null, perEpoch, null, slotTime, progressEvery, parallelism);
  }

  /**
   * The byte-exact source (vendored cost-model table) <b>with an enacted-PV source</b> (ADR-0027 G4
   * — the V3 variant-C fix): the soak costs each Conway block under the cost model {@code perEpoch}
   * selects for its epoch AND the <b>enacted</b> protocol version {@code enactedPv} reports for its
   * epoch (not the block header's advertised PV, which runs ahead across a hard-fork window). The
   * production driver wires {@code enactedPv} from the koios-verified {@link
   * EnactedProtocolVersion}. {@code parallelism > 0} offloads phase-2 evaluation to that many
   * workers; {@code 0} is sequential.
   *
   * @param pparams the static fallback for any block whose epoch is unresolvable (may be {@code
   *     null})
   * @param perEpoch the exact per-epoch cost-model source (the vendored table)
   * @param enactedPv the enacted-PV source, or {@code null} to fall back to the block-header PV
   * @param slotTime the network slot→POSIX conversion, or {@code null} for the legacy raw-slot path
   * @param progressEvery print a running tally every N script-bearing Conway blocks (0 = silent)
   * @param parallelism worker count for concurrent phase-2 evaluation (0 = sequential)
   */
  public Phase2GenesisSoak(
      ProtocolParams pparams,
      PerEpochCostModel perEpoch,
      EnactedPv enactedPv,
      SlotTime slotTime,
      int progressEvery,
      int parallelism) {
    this(pparams, null, perEpoch, enactedPv, slotTime, progressEvery, parallelism);
  }

  /**
   * The 5-arg full constructor (the original signature): {@code tracker} drives the from-genesis
   * governance fold, {@code perEpoch} selects the model per slot — sequential evaluation. Retained
   * unchanged so every existing caller/test compiles and behaves byte-for-byte as before.
   * Package-visible.
   */
  Phase2GenesisSoak(
      ProtocolParams pparams,
      Phase2CostModelTracker tracker,
      PerEpochCostModel perEpoch,
      SlotTime slotTime,
      int progressEvery) {
    this(pparams, tracker, perEpoch, null, slotTime, progressEvery, 0);
  }

  /**
   * The full constructor: the {@code tracker} drives the from-genesis governance fold (the
   * gov-derived fallback), the {@code perEpoch} lookup selects the model per slot, and {@code
   * enactedPv} (when non-null) supplies the enacted protocol version per slot (ADR-0027 G4 — else
   * the block-header PV is used). When the exact vendored table is the source, {@code tracker} is
   * {@code null} (no fold) and {@code perEpoch} is the table. A regression passes a {@code null}
   * tracker and a deterministic {@code perEpoch}/{@code enactedPv} to assert the per-epoch
   * selection in isolation. {@code parallelism > 0} offloads phase-2 evaluation to that many worker
   * threads (see {@link #pool}); {@code 0} is the sequential path (the default for every other
   * constructor). Package-visible — production callers use the public constructors.
   */
  Phase2GenesisSoak(
      ProtocolParams pparams,
      PerEpochCostModelFold tracker,
      PerEpochCostModel perEpoch,
      EnactedPv enactedPv,
      SlotTime slotTime,
      int progressEvery,
      int parallelism) {
    this.pparams = pparams;
    this.tracker = tracker;
    this.perEpoch = perEpoch;
    this.enactedPv = enactedPv;
    this.slotTime = slotTime;
    this.progressEvery = progressEvery;
    this.pool = parallelism > 0 ? newPool(parallelism) : null;
  }

  /**
   * A fixed-size worker pool with a bounded queue (depth {@code 8 × parallelism}) and {@link
   * ThreadPoolExecutor.CallerRunsPolicy}. The bound + caller-runs give backpressure: once the queue
   * is full the fold thread runs the task inline, so the in-flight task count — and thus the
   * frozen-snapshot memory held by pending tasks — is bounded by the queue depth, never the chain's
   * script-tx count. Daemon threads so a crash never wedges JVM shutdown.
   */
  private static ThreadPoolExecutor newPool(int parallelism) {
    ThreadPoolExecutor p =
        new ThreadPoolExecutor(
            parallelism,
            parallelism,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(Math.max(1, parallelism * 8)),
            r -> {
              Thread t = new Thread(r, "phase2-eval");
              t.setDaemon(true);
              return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());
    return p;
  }

  /**
   * Observe a chunk's decoded block slices (in chain order). For a phase-2 era's block (Alonzo /
   * Babbage / Conway), run the phase-2 cross-check; for any segwit-era block, accumulate its
   * outputs into the carried full-output UTxO so later phase-2 script txs can resolve their inputs.
   * Byron blocks (arm &lt; 2) are skipped here — their coin-only carry stays in {@link
   * GenesisReplayMain}'s primary map.
   *
   * <p>Called <em>after</em> {@link MultiEraReplay#applyChunkSlices} has applied the chunk to the
   * coin-only map, so the two views stay in lock-step block order.
   */
  /**
   * Arm the from-genesis validation-cost split ({@code null} disarms). Changes no verdict: the
   * hooks count witness-set scripts and clock the evaluation the soak runs anyway.
   */
  public void setValidationTimers(ValidationTimers timers) {
    this.validationTimers = timers;
  }

  public void observeChunk(List<ImmutableChunk.BlockSlice> slices) {
    for (ImmutableChunk.BlockSlice slice : slices) {
      int arm = slice.eraTag();
      if (arm < 2) {
        continue; // Byron — not script-bearing; its coin-only carry stays in GenesisReplayMain.
      }
      // Per-epoch cost-model selection (ADR-0027 G2.5/G4): the soak phase-2-evaluates each Conway
      // block against the cost model active at its EPOCH, and at its header PROTOCOL VERSION (the
      // FIX-2 V1/V2 variant). Both need the block's slot + protocol version, which come from the
      // era header — so the header is decoded here whenever a per-epoch source is wired (either the
      // EXACT vendored koios cost-model table, the byte-exact source, OR the gov-derived
      // Phase2CostModelTracker). When neither is wired (the unit fixtures, which feed minimal
      // headerless blocks) we keep the static cost model + the PV-11 default — the Incr-1/G2
      // behavior.
      //
      // When the gov-derived TRACKER is wired (the fallback path, no exact table), it additionally
      // folds the SAME governance/staking state machine the live follow uses across EVERY
      // segwit-era
      // block (Shelley onward), in chain order, so the recurring enactment advances its derived
      // cost_models at each Conway epoch boundary BEFORE the block at that boundary is phase-2'd.
      // The
      // exact table needs no fold — it selects the captured on-chain flats directly by epoch.
      byte[] raw = slice.raw().toArray(ValueLayout.JAVA_BYTE);
      long slot = -1;
      int protocolMajor = Phase2Validator.DEFAULT_PROTOCOL_MAJOR;
      if (perEpoch != null) {
        byte[] header = SegwitBlock.decode(raw).header();
        if (arm >= BABBAGE_ARM) { // Babbage(6)/Conway(7): a Praos header carrying protocol_version
          BlockHeader h = BlockHeader.decodeConway(header);
          slot = h.slot();
          // The protocol major selects the cost-model variant (PlutusV1/V2: A pre-Chang, B for
          // pv9/10, D for pv11; PlutusV3: C for pv9/10, E for pv11 — V1/V2 split on the legacy
          // integer-division builtins) so a division-using script at an earlier PV is costed under
          // exactly the shape its protocol version dictated (G4), not the PV-11 default. Prefer the
          // ENACTED PV for the block's epoch (the koios-verified EnactedProtocolVersion): a
          // producer
          // advertises an upgrade in its header BEFORE consensus enacts it, so across a hard-fork
          // window the header PV runs AHEAD of the enacted PV (e.g. a header advertising pv11 while
          // the enacted pv is still 10) — costing a pre-vanRossem V3 division under E (the header)
          // instead of C (the enacted) reproduces the V3 budget over-count. When no enacted-PV
          // source is wired, fall back to the header PV (the from-genesis staking replay has no HFC
          // enactment).
          protocolMajor = protocolMajorFor(slot, h.protocolMajor());
        } else {
          // The pre-Babbage segwit eras (Shelley→Alonzo) use a TPraos header, whose 15-field
          // header_body inlines the slot AND the protocol_version. Alonzo (arm 5) is the first
          // phase-2 era (PlutusV1, protocol major 5/6 — variant A), so its PV is needed to cost its
          // V1 scripts; the earlier non-phase-2 eras only need the slot (for the cost-model epoch
          // lookup of any output they carry — they have no scripts to evaluate).
          TPraosHeader h = TPraosHeader.decode(header);
          slot = h.slot();
          protocolMajor = protocolMajorFor(slot, h.protocolMajor());
        }
        // A fold source (gov-derived tracker or the chain-derived all-era source) needs the
        // per-block
        // fold so its derivation is current by the time this block is phase-2'd; the exact vendored
        // table is a pure lookup (tracker == null), so it needs none.
        if (tracker != null) {
          tracker.applyBlock(new LedgerPoint(slot, Blake2b.hash256(header)), raw);
        }
      }
      // All-era body decode: BlockView only populates bodySegments() for Conway, so the earlier
      // segwit eras (Shelley→Babbage) — which the from-genesis stream traverses — need the segments
      // read directly from the cardanoBlock. ConwayBlockBody.decode is era-agnostic given those
      // segments (preConway selects the lenient value domain for Shelley→Babbage).
      // The parts are read at the decoder version of the block's era (Conway 9, Dijkstra 12; WS77).
      ConwayBlockBody body =
          arm == DIJKSTRA_ARM
              ? dijkstraBody(raw)
              : ConwayBlockBody.decode(
                  bodySegments(slice.raw()),
                  arm < CONWAY_ARM,
                  TxPartGrammar.decoderVersionOfBlockArm(arm));
      if (arm == ALONZO_ARM || arm == BABBAGE_ARM || arm == CONWAY_ARM) {
        // A phase-2 era (ADR-0027 — Conway was Incr 1; the pre-Conway backfill is G3):
        //   • Alonzo (arm 5)  — PlutusV1 only.
        //   • Babbage (arm 6) — PlutusV1 + PlutusV2.
        //   • Conway (arm 7)  — PlutusV1 + PlutusV2 + PlutusV3.
        // The phase-2 check is era-agnostic: it evaluates whatever scripts the witness set carries
        // (the WitnessSet decode + Phase2Validator are shared across all segwit eras), selects the
        // cost-model COEFFICIENTS active at the block's epoch (per-epoch lookup, else the static
        // fallback when slot < 0) and the cost-model VARIANT (shape) by the block's enacted
        // protocol
        // version — variant A for the pre-Chang PVs (Alonzo pv5/6, Babbage pv7/8) for V1/V2. The
        // recomputed is_valid is classified vs the chain's flag exactly as Conway is.
        checkBlock(body, paramsForBlock(slot), protocolMajor, arm);
      } else if (arm == DIJKSTRA_ARM) {
        // P30: no Dijkstra script is evaluated here, but the carried UTxO follows every level of a
        // sub_transactions hierarchy, so a later block resolves what the hierarchy left.
        carryDijkstraBlock(body);
      } else {
        // A pre-phase-2 segwit era (Shelley→Mary, arms 2–4): no Plutus, so just carry its outputs
        // so a later phase-2 (Alonzo+) script tx can resolve an input produced here.
        applyOutputsAndConsume(body);
      }
    }
  }

  /**
   * The {@link ProtocolParams} (including the {@code cost_models}) to phase-2-evaluate a Conway
   * block at {@code slot} against: the per-epoch source's model for the block's epoch when wired,
   * else the static fallback {@link #pparams}. {@code slot < 0} (no per-epoch source) ⇒ the static
   * fallback. Package-visible so a regression can assert the per-epoch selection.
   */
  ProtocolParams paramsForBlock(long slot) {
    if (perEpoch == null || slot < 0) {
      return pparams;
    }
    return perEpoch.forSlot(slot);
  }

  /**
   * The protocol major to cost a Conway block at absolute {@code slot} under — the cost-model
   * variant selector (ADR-0027 G4). Prefers the <b>enacted</b> PV for the block's epoch (the
   * koios-verified {@link #enactedPv} source) over the {@code headerProtocolMajor} the producer
   * advertised, because across a hard-fork window the header runs <em>ahead</em> of the enacted
   * version (e.g. a header advertising pv11 while the enacted pv is still 10) — and the ledger
   * costs scripts under the enacted version. When no enacted-PV source is wired, the block header
   * is the PV source (the from-genesis staking replay has no HardForkCombinator enactment).
   * Package-visible so a regression can assert the header-ahead-of-enacted override in isolation.
   */
  int protocolMajorFor(long slot, long headerProtocolMajor) {
    if (enactedPv != null) {
      int enacted = enactedPv.forSlot(slot);
      pvBlocksCounted.increment();
      if (enacted != headerProtocolMajor) {
        headerDiffersFromEnacted.increment();
      }
      return enacted;
    }
    return Math.toIntExact(headerProtocolMajor);
  }

  /**
   * The all-era segwit body segments {@code [bodies, witnessSets, aux, invalid?]} — the {@code
   * cardanoBlock} block-array items after the header. {@link
   * com.zw3rk.bean.network.protocols.blockfetch.BlockView#bodySegments()} only populates these
   * for Conway (it is the current-era block-fetch view); reading them directly here works for every
   * segwit era (Shelley→Conway). Mirrors {@link MultiEraReplay}'s decode. {@code block} must be a
   * segwit block (arm ≥ 2).
   */
  private static List<byte[]> bodySegments(MemorySegment block) {
    CborReader r = new CborReader(block);
    r.readArrayHeader(); // [arm, block]
    long arm = r.readUInt(); // arm (the caller dispatched on slice.eraTag())
    long n = r.readArrayHeader(); // [header, bodies, witnessSets, aux, invalid?]
    List<byte[]> segments = new ArrayList<>();
    r.skipValue(); // the header (item 0)
    for (long i = 1; i < n; i++) {
      // each segment ends where the node's decoder ends it (WS75, TxPartGrammar)
      long start = r.position();
      TxPartGrammar.skipBodySegment(
          r, (int) Math.min(i - 1, 3), TxPartGrammar.decoderVersionOfBlockArm(arm));
      segments.add(r.copyBytes(start, r.position()));
    }
    return segments;
  }

  /**
   * P30: the transactions of a Dijkstra block, decoded as the follow decodes them ({@code
   * consensus.runtime.ConwayShapedBody}) under {@link #DIJKSTRA_LEVELS}: a CIP-176 non-segregated
   * {@code block_body} (one element after the header) by {@link
   * ConwayBlockBody#decodeNonSegregated(byte[], int, TxLevelProjection)} at the era's protocol
   * major, a segregated ranking block by its four Conway-shaped segments at the Dijkstra decoder
   * version. A transaction the Conway decoder refuses is judged by the Dijkstra decoder; one that
   * neither reads refuses the block.
   */
  private static ConwayBlockBody dijkstraBody(byte[] block) {
    List<byte[]> segments = SegwitBlock.decode(block).segments();
    if (segments.size() == 1) {
      return ConwayBlockBody.decodeNonSegregated(
          segments.get(0), Era.DIJKSTRA.protocolMajorLow(), DIJKSTRA_LEVELS);
    }
    return ConwayBlockBody.decode(
        segments.size() > 4 ? segments.subList(0, 4) : segments,
        false,
        TxPartGrammar.decoderVersionOfBlockArm(DIJKSTRA_ARM),
        DIJKSTRA_LEVELS);
  }

  /**
   * P30: carry a Dijkstra block's UTxO transition, every level of a {@code sub_transactions}
   * hierarchy included, as the production fold does ({@code consensus.utxo.UtxoBlockDiff}).
   *
   * <p>cardano-ledger {@code a8202cd7f3}: LEDGER runs the sub levels first ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:396-402}); SUBUTXO applies
   * {@code updateUTxOAndInstantStake} to the sub level's own body when the top transaction is
   * phase-2 valid, and leaves the UTxO as it is when it is not ({@code Rules/SubUtxo.hs:258-265}),
   * so each level spends its own inputs and creates its outputs under its own body's id ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:620-625}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:151-157}); an invalid parent moves
   * only its own collateral. The Leios testnet's {@code d93c6546} is the same ({@code
   * SubUtxo.hs:258-265}). The relays' {@code cardano-ledger-conway-1.22.1.0} has a stub SUBUTXO
   * ({@code pure state}) in an era it does not run; the owner's ruling for Dijkstra is {@code
   * d93c6546}.
   *
   * <p>A hierarchy the projection will not fold is skipped whole, and a transaction no level
   * projection claims and the Conway decoder did not read is skipped as before, both as the
   * production fold skips them; a hierarchy used to be skipped by the second rule (or to refuse the
   * block, with no projection armed).
   */
  private void carryDijkstraBlock(ConwayBlockBody body) {
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      // A body the projection folds as levels, or a single-level one it claims as raw parts and
      // the Conway decoder left undecoded (a script guard, M2): as UtxoBlockDiff.applyTx.
      if (DIJKSTRA_LEVELS.foldsAsLevels(bt.bodyBytes())
          || (!bt.decoded()
              && DIJKSTRA_LEVELS.claimsRawParts(bt.bodyBytes(), bt.witnessBytes()))) {
        List<TxLevelProjection.TxLevel> levels;
        try {
          levels = DIJKSTRA_LEVELS.levelsOf(bt.bodyBytes());
        } catch (RuntimeException refused) {
          LOG.log(
              System.Logger.Level.WARNING,
              "phase2 soak: skipping a multi-level transaction bean refuses to fold: " + refused);
          continue;
        }
        if (bt.valid()) {
          for (TxLevelProjection.TxLevel level : levels) {
            carryValid(level.tx(), level.txId());
          }
        } else {
          applyCollateral(levels.get(levels.size() - 1).tx(), new HashMap<>());
        }
      } else if (bt.decoded()) {
        if (bt.valid()) {
          carryValid(bt.tx(), bt.tx().txId());
        } else {
          applyCollateral(bt.tx(), new HashMap<>());
        }
      }
    }
  }

  /** Spend {@code tx}'s inputs and create its outputs at {@code (txId, i)} in the carried map. */
  private void carryValid(Transaction tx, byte[] txId) {
    consumeInputs(tx);
    List<Transaction.Output> outs = tx.outputs();
    for (int i = 0; i < outs.size(); i++) {
      utxo.putOutput(new Transaction.Input(txId, i), outs.get(i));
    }
  }

  /**
   * Phase-2 cross-check + UTxO carry for one Conway block, against the static fallback cost model.
   * Package-private so a test can drive the hook on a constructed {@link ConwayBlockBody} (the
   * production CBOR-decode path is exercised by {@link #observeChunk}). Increments {@link
   * #conwayBlocks} as {@code observeChunk} would. A thin Conway-arm shim over {@link #checkBlock}.
   */
  void checkConwayBlock(ConwayBlockBody body) {
    checkBlock(body, pparams, Phase2Validator.DEFAULT_PROTOCOL_MAJOR, CONWAY_ARM);
  }

  /**
   * Phase-2 cross-check for one Conway block at absolute {@code slot}, selecting the cost model
   * <em>exactly as</em> {@link #observeChunk} does — {@link #paramsForBlock}(slot). Package-visible
   * so a regression can assert the per-epoch selection (a block in the pre-boundary epoch is
   * evaluated against the old cost model, one in the post-boundary epoch against the new one) on
   * constructed fixtures, without driving a full from-genesis enactment. Costs at the {@link
   * Phase2Validator#DEFAULT_PROTOCOL_MAJOR} (the PV-11 default); {@link #checkConwayBlockAtSlot(
   * ConwayBlockBody, long, int)} pins a specific protocol version for the V1/V2 variant.
   */
  void checkConwayBlockAtSlot(ConwayBlockBody body, long slot) {
    checkBlock(body, paramsForBlock(slot), Phase2Validator.DEFAULT_PROTOCOL_MAJOR, CONWAY_ARM);
  }

  /**
   * As {@link #checkConwayBlockAtSlot(ConwayBlockBody, long)} but at an explicit {@code
   * protocolMajor} — so a regression can assert the FIX 2 V1/V2 variant selection (a pv9/10 block
   * costed under variant B, a pv11 block under variant D) on constructed fixtures.
   */
  void checkConwayBlockAtSlot(ConwayBlockBody body, long slot, int protocolMajor) {
    checkBlock(body, paramsForBlock(slot), protocolMajor, CONWAY_ARM);
  }

  /**
   * Phase-2 cross-check + UTxO carry for one Conway block, against {@code epochParams} at {@code
   * protocolMajor} — a thin Conway-arm shim over {@link #checkBlock} retained for the existing
   * tests/regressions (which assert Conway's per-epoch + per-PV selection).
   */
  void checkConwayBlock(ConwayBlockBody body, ProtocolParams epochParams, int protocolMajor) {
    checkBlock(body, epochParams, protocolMajor, CONWAY_ARM);
  }

  /**
   * Phase-2 cross-check + UTxO carry for one phase-2-era block (Alonzo arm 5 / Babbage arm 6 /
   * Conway arm 7 — ADR-0027 G3), against {@code epochParams} — the cost model active at the block's
   * epoch (ADR-0027 Incr 2.5) — at protocol-major version {@code protocolMajor}, which selects the
   * PlutusV1/V2 cost-model variant (variant A for the pre-Chang Alonzo/Babbage PVs; B/D on Conway —
   * FIX 2). The check is era-agnostic: it evaluates whatever Plutus scripts the witness set carries
   * (PlutusV1 in Alonzo; V1/V2 in Babbage; V1/V2/V3 in Conway) and classifies the recomputed {@code
   * is_valid} vs the chain's flag identically across eras. {@code arm} is the {@code cardanoBlock}
   * union arm, used only to attribute the block to its era in the per-era tally.
   */
  void checkBlock(ConwayBlockBody body, ProtocolParams epochParams, int protocolMajor, int arm) {
    phase2Blocks++;
    if (arm == ALONZO_ARM) {
      alonzoBlocks++;
    } else if (arm == BABBAGE_ARM) {
      babbageBlocks++;
    } else {
      conwayBlocks++;
    }
    // Evolve a working view across the block so an intra-block Plutus spend resolves (the same move
    // as BlockValidator.phase2Divergences). OverlayUtxoMap overlays the carried map without
    // mutating
    // it; we fold the block's surviving outputs into the carried map afterwards.
    Map<Transaction.Input, UtxoEntry> working = new OverlayUtxoMap(utxo);
    boolean printed = false;
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.decoded()) {
        continue; // nothing decoded to evaluate (ConwayBlockBody#pair)
      }
      if (scriptIntegrityReplay) {
        // WS74: before this transaction's outputs reach `working`, as on the block path.
        judgeScriptIntegrity(bt, working, epochParams, protocolMajor, arm);
      }
      if (!scriptIntegrityOnly && bt.witnessSet().hasPlutus()) {
        phase2ScriptTxs.increment();
        redeemersEvaluated.add(bt.witnessSet().redeemers().size());
        ValidationTimers timers = this.validationTimers;
        if (timers != null) {
          timers.countScripts(
              bt.witnessSet().plutusV1Scripts().size(),
              bt.witnessSet().plutusV2Scripts().size(),
              bt.witnessSet().plutusV3Scripts().size(),
              bt.witnessSet().nativeScripts().size(),
              bt.witnessSet().redeemers().size());
        }
        if (pool == null) {
          // Sequential (default): evaluate inline against the live working view, exactly as before.
          evaluate(bt, working, epochParams, protocolMajor);
        } else {
          // Parallel: freeze — NOW, on the fold thread — exactly the UTxO entries this tx resolves
          // (inputs ∪ referenceInputs ∪ collateral) from the still-evolving working view, into an
          // immutable Phase2Task. The frozen snapshot makes the task independent of the fold, which
          // races ahead applying outputs below. CallerRunsPolicy gives backpressure when the queue
          // fills (the fold thread runs the task itself), bounding in-flight memory.
          Phase2Task task =
              new Phase2Task(
                  bt.tx(),
                  bt.witnessSet(),
                  epochParams,
                  protocolMajor,
                  bt.valid(),
                  freezeResolved(bt.tx(), working));
          pool.execute(() -> runTask(task));
        }
        long n = phase2ScriptTxs.sum();
        if (progressEvery > 0 && n % progressEvery == 0 && !printed) {
          printTally();
          printed = true;
        }
      }
      // Produce this tx's outputs into the working view (for later txs in the block) and the
      // carried
      // map (for later blocks). A phase-2-failed (is_valid=false) tx does NOT create its regular
      // outputs; it consumes its collateral inputs and creates only its collateral return, at
      // index #regular-outputs (Babbage/Collateral.hs collOuts + mkCollateralTxIn).
      if (!bt.valid()) {
        applyCollateral(bt.tx(), working);
      } else {
        consumeInputs(bt.tx());
        List<Transaction.Output> outs = bt.tx().outputs();
        for (int i = 0; i < outs.size(); i++) {
          UtxoEntry e = LedgerValidator.entryOf(outs.get(i));
          Transaction.Input in = new Transaction.Input(bt.tx().txId(), i);
          working.put(in, e);
          utxo.putOutput(in, outs.get(i));
        }
      }
    }
  }

  /**
   * Evaluate one script-bearing tx's phase-2 inline (the sequential path) through the production
   * {@link Phase2Validator} against {@code epochParams} (the cost model active at the block's
   * epoch) at {@code protocolMajor} (the protocol major chosen by {@link #protocolMajorFor}: the
   * ENACTED major from the vendored schedule, or the block header's only when no schedule is wired;
   * it selects the V1/V2 cost-model variant — FIX 2) and classify the verdict vs the chain's {@code
   * is_valid} flag. The live {@code working} view is the resolution source (an intra-block spend
   * resolves directly).
   */
  private void evaluate(
      ConwayBlockBody.BlockTransaction bt,
      Map<Transaction.Input, UtxoEntry> working,
      ProtocolParams epochParams,
      int protocolMajor) {
    classify(bt.tx(), bt.witnessSet(), epochParams, protocolMajor, bt.valid(), working);
  }

  /**
   * Run one frozen {@link Phase2Task} on a worker thread (the parallel path). Identical phase-2
   * computation + classification as the inline {@link #evaluate}, but resolving from the task's
   * <b>frozen</b> UTxO snapshot rather than the live working view — so it is independent of the
   * fold thread, which has raced ahead. Updates the {@link LongAdder} divergence counters
   * (concurrency- safe, order-independent).
   */
  private void runTask(Phase2Task task) {
    classify(
        task.tx(),
        task.witnessSet(),
        task.epochParams(),
        task.protocolMajor(),
        task.chainValid(),
        task.frozenUtxo());
  }

  /** How one transaction's bean verdict relates to the chain's {@code is_valid}. */
  enum Outcome {
    MATCHED,
    DANGEROUS,
    PLAN_INVALID_CHAIN_INVALID,
    SAFE_DIRECTION
  }

  /** Pure classification of a bean phase-2 result against the chain's verdict (ZD211). */
  static Outcome outcomeOf(boolean planValid, boolean beanValid, boolean chainValid) {
    if (planValid && beanValid == chainValid) {
      return Outcome.MATCHED;
    }
    if (beanValid && !chainValid) {
      return Outcome.DANGEROUS;
    }
    if (!planValid && !beanValid && !chainValid) {
      return Outcome.PLAN_INVALID_CHAIN_INVALID;
    }
    return Outcome.SAFE_DIRECTION;
  }

  /**
   * The shared phase-2 evaluation + divergence classification, used by both the inline (sequential)
   * and worker (parallel) paths. Pure with respect to the soak's mutable carried UTxO — it only
   * reads {@code utxoView} and bumps the {@link LongAdder} tallies — so it is safe to run on a
   * worker thread.
   */
  private void classify(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams epochParams,
      int protocolMajor,
      boolean chainValid,
      Map<Transaction.Input, UtxoEntry> utxoView) {
    String id = HEX.formatHex(tx.txId());
    TxInputPlan.Resolved resolved =
        new TxInputPlan(
                List.of(TxLevelProjection.TxLevel.of(tx)),
                tx.collateral() == null ? Transaction.Collateral.NONE : tx.collateral())
            .resolve(input -> java.util.Optional.ofNullable(utxoView.get(input)));
    if (!resolved.missing().isEmpty()) {
      unjudged.increment();
      LOG.log(
          System.Logger.Level.WARNING, "[phase2] NOT JUDGED " + id + ": input state incomplete");
      return;
    }
    ValidationTimers timers = this.validationTimers;
    long plutusStart = timers != null ? System.nanoTime() : 0;
    try {
      Phase2Validator.Result r =
          Phase2Validator.evaluateScripts(
              tx, witnessSet, epochParams, resolved.scriptInputs(), slotTime, protocolMajor);
      if (timers != null) {
        timers.add(
            ValidationTimers.Phase.BODY_PLUTUS, System.nanoTime() - plutusStart);
      }
      if (r.textMeasureDisagreements() > 0) {
        (chainValid ? textHarmful : textRepaired).increment();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[phase2] text-measure %s %s: the character measure fails %d redeemer(s) the bytes"
                    + " measure passed (is_valid=%s)",
                chainValid ? "HARMFUL" : "repair", id, r.textMeasureDisagreements(), chainValid));
      }
      Outcome outcome = outcomeOf(r.planValid(), r.valid(), chainValid);
      if (outcome == Outcome.MATCHED) {
        matched.increment();
        return;
      }
      if (outcome == Outcome.PLAN_INVALID_CHAIN_INVALID) {
        // No script ran (the plan was invalid) and the chain also says is_valid=false: the
        // directions agree, so this is neither a divergence nor a match — it is not judged (ZD211).
        unjudged.increment();
        LOG.log(
            System.Logger.Level.WARNING,
            "[phase2] NOT JUDGED "
                + id
                + ": plan invalid, no script evaluated (chain is_valid=false)");
        return;
      }
      if (outcome == Outcome.DANGEROUS) {
        // DANGEROUS: bean would accept a tx the chain rejected. The safety property — MUST be 0.
        dangerous.increment();
        System.err.printf("[phase2] ⛔ DANGEROUS %s: bean VALID but is_valid=false%n", id);
      } else {
        // SAFE-DIRECTION: bean rejects a tx the chain accepted (conservative). The pre-Conway
        // V1/V2 budget over-counts (a logically-valid script overrunning its historical declared
        // exUnits) land here too — they are real over-counts to be fixed by pinning the
        // ScriptContext-reconstruction difference, NOT reclassified away (see
        // lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md).
        safeDirection.increment();
        System.err.printf(
            "[phase2] ⚠ SAFE-DIRECTION %s: bean INVALID but is_valid=true%s%n",
            id, r.errors().isEmpty() ? "" : " — " + String.join("; ", r.errors()));
      }
    } catch (RuntimeException e) {
      threw.increment();
      System.err.printf(
          "[phase2] ⚠ THREW %s: phase-2 evaluation threw %s (is_valid=%s)%n", id, e, chainValid);
    }
  }

  /**
   * Freeze, into a small immutable map, exactly the UTxO entries a tx's phase-2 will resolve: its
   * spent {@code inputs}, its {@code referenceInputs} (reference scripts / read-only inputs), and
   * its {@code collateral} inputs — captured from the current {@code working} view (which already
   * reflects intra-block outputs produced by earlier txs in the same block). A superset is harmless
   * (the validator only looks up the keys it needs), so we include all three. Capturing now, on the
   * fold thread, decouples the worker from the still-evolving {@code working}/{@code utxo} maps.
   * {@link UtxoEntry} and {@link Transaction.Input} are immutable records, so storing the
   * references is a safe freeze (no defensive deep copy needed).
   */
  private static Map<Transaction.Input, UtxoEntry> freezeResolved(
      Transaction tx, Map<Transaction.Input, UtxoEntry> working) {
    Map<Transaction.Input, UtxoEntry> frozen = new HashMap<>();
    freezeKeys(tx.inputs(), working, frozen);
    freezeKeys(tx.referenceInputs(), working, frozen);
    freezeKeys(tx.collateral().inputs(), working, frozen);
    return frozen;
  }

  /**
   * Copy the {@code working} entry for each input into {@code frozen} (skipping unresolved keys).
   */
  private static void freezeKeys(
      List<Transaction.Input> ins,
      Map<Transaction.Input, UtxoEntry> working,
      Map<Transaction.Input, UtxoEntry> frozen) {
    for (Transaction.Input in : ins) {
      UtxoEntry e = working.get(in);
      if (e != null) {
        frozen.put(in, e);
      }
    }
  }

  /**
   * An immutable, self-contained unit of phase-2 work (the parallel path): everything a worker
   * needs to recompute one script tx's verdict and classify it vs the chain's recorded {@code
   * is_valid}, with <b>no reference to the fold's mutable state</b>. {@code frozenUtxo} is the
   * snapshot of the exact entries the tx resolves, captured on the fold thread before it advanced.
   * The {@code tx} / {@code witnessSet} are the decoded, already-immutable ledger records; {@code
   * epochParams} is the per-epoch cost model (shared, read-only); {@code chainValid} is the block's
   * {@code is_valid}.
   */
  private record Phase2Task(
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams epochParams,
      int protocolMajor,
      boolean chainValid,
      Map<Transaction.Input, UtxoEntry> frozenUtxo) {}

  /**
   * Carry a pre-phase-2 segwit block's UTxO transition (consume inputs, produce outputs) — the
   * Shelley→Mary eras, which have no Plutus to evaluate but whose outputs a later Alonzo+ phase-2
   * script tx can resolve.
   */
  private void applyOutputsAndConsume(ConwayBlockBody body) {
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.valid() || !bt.decoded()) {
        continue; // an is_valid=false tx produces only its collateral return — not script-spendable
      }
      consumeInputs(bt.tx());
      List<Transaction.Output> outs = bt.tx().outputs();
      for (int i = 0; i < outs.size(); i++) {
        utxo.putOutput(new Transaction.Input(bt.tx().txId(), i), outs.get(i));
      }
    }
  }

  /**
   * Fold a phase-2-failed tx into the working view and the carried map: remove its collateral
   * inputs and add its collateral-return output (if any) at {@code (txId, #regular outputs)}.
   */
  private void applyCollateral(Transaction tx, Map<Transaction.Input, UtxoEntry> working) {
    Transaction.Collateral col = tx.collateral();
    for (Transaction.Input in : col.inputs()) {
      utxo.discard(in);
      working.remove(in);
    }
    Transaction.Output ret = col.returnOutput();
    if (ret != null) {
      Transaction.Input in = new Transaction.Input(tx.txId(), CollateralReturnIndex.of(tx.outputs().size()));
      UtxoEntry e = LedgerValidator.entryOf(ret);
      working.put(in, e);
      utxo.putOutput(in, ret);
    }
  }

  /** The carried entry at {@code in}, or null — for tests. */
  UtxoEntry carried(Transaction.Input in) {
    return utxo.get(in);
  }

  /** Remove a valid tx's spent inputs from the carried full-output map (keeps it bounded). */
  private void consumeInputs(Transaction tx) {
    for (Transaction.Input in : tx.inputs()) {
      utxo.discard(in);
    }
  }

  /**
   * Drain the worker pool (parallel mode) so every submitted phase-2 task has completed before the
   * counters are read. A no-op in sequential mode. Idempotent. The driver calls this after the last
   * chunk, before {@link #printSummary}; the equivalence regression calls it before its assertions.
   * (In a progress {@link #printTally} mid-run the parallel counters are necessarily approximate —
   * tasks are still in flight — but after {@code close()} they are exact.)
   */
  public void close() {
    if (pool == null) {
      return;
    }
    pool.shutdown();
    try {
      // Generous bound: the from-genesis soak runs for hours; a clean drain should be near-instant
      // once submission stops, but never block shutdown forever on a wedged eval.
      if (!pool.awaitTermination(1, TimeUnit.HOURS)) {
        pool.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      pool.shutdownNow();
    }
  }

  /**
   * Print the running tally line — the per-era block breakdown makes the G3 backfill observable.
   */
  public void printTally() {
    System.out.printf(
        "    [phase2] blocks=%d (alonzo=%d babbage=%d conway=%d) scriptTxs=%d redeemers=%d match=%d"
            + " dangerous=%d safeDir=%d threw=%d unjudged=%d carriedUtxo=%d%n",
        phase2Blocks,
        alonzoBlocks,
        babbageBlocks,
        conwayBlocks,
        phase2ScriptTxs.sum(),
        redeemersEvaluated.sum(),
        matched.sum(),
        dangerous.sum(),
        safeDirection.sum(),
        threw.sum(),
        unjudged.sum(),
        utxo.size());
  }

  /** Print the final phase-2 summary (per-era block breakdown — ADR-0027 G3). */
  public void printSummary() {
    long dangerousN = dangerous.sum();
    // One printf for the three summary lines: each stays a line-anchored "[phase2] ..." on stdout
    // (ndc1-costing-history-gates.sh greps them), and the call-site count stays at the base's.
    System.out.printf(
        "[phase2] summary: phase2Blocks=%d (alonzo=%d babbage=%d conway=%d) phase2ScriptTxs=%d"
            + " redeemersEvaluated=%d match=%d dangerous=%d safeDirection=%d threw=%d unjudged=%d%n"
            + "[phase2] text-measure (NDC-1, count mode): harmful=%d repaired=%d%n"
            + "[phase2] header-vs-enacted protocol major: %d of %d block(s) had a header major !="
            + " the enacted major they were costed under (enacted-PV source %s)%n",
        phase2Blocks,
        alonzoBlocks,
        babbageBlocks,
        conwayBlocks,
        phase2ScriptTxs.sum(),
        redeemersEvaluated.sum(),
        matched.sum(),
        dangerousN,
        safeDirection.sum(),
        threw.sum(),
        unjudged.sum(),
        textHarmful.sum(),
        textRepaired.sum(),
        headerDiffersFromEnacted.sum(),
        pvBlocksCounted.sum(),
        enactedPv != null ? "wired" : "NOT wired — costed under the header major");
    long divergences = dangerousN + safeDirection.sum() + threw.sum();
    if (dangerousN != 0) {
      System.err.printf(
          "[phase2] ⛔ FAILED — %d DANGEROUS divergence(s) (bean VALID, chain rejected) — the"
              + " enforce-safety property is violated%n",
          dangerousN);
    } else if (divergences != 0) {
      System.out.printf(
          "[phase2] OK (safety) — 0 dangerous; %d non-dangerous divergence(s) to investigate%n",
          divergences);
    } else if (unjudged.sum() != 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[phase2] INCOMPLETE — " + unjudged.sum() + " transaction(s) not judged");
    } else {
      LOG.log(
          System.Logger.Level.INFO,
          "[phase2] OK — 0 phase-2 divergences (byte-exact vs chain is_valid)");
    }
  }

  // ── accessors (the gate predicate + the test assertions) ───────────────────
  // Sum the LongAdders on read. Call close() first in parallel mode so all tasks have completed.

  /** Blocks whose header major differed from the enacted major they were costed under. */
  public long headerDiffersFromEnactedBlocks() {
    return headerDiffersFromEnacted.sum();
  }

  /** Total phase-2-evaluated blocks across all eras (Alonzo + Babbage + Conway — ADR-0027 G3). */
  public long phase2Blocks() {
    return phase2Blocks;
  }

  /** Phase-2-evaluated Alonzo blocks (arm 5 — PlutusV1). */
  public long alonzoBlocks() {
    return alonzoBlocks;
  }

  /** Phase-2-evaluated Babbage blocks (arm 6 — PlutusV1 + PlutusV2). */
  public long babbageBlocks() {
    return babbageBlocks;
  }

  /** Phase-2-evaluated Conway blocks (arm 7 — PlutusV1 + PlutusV2 + PlutusV3). */
  public long conwayBlocks() {
    return conwayBlocks;
  }

  /**
   * NDC-1: chain-valid script txs the character Text measure would fail (count mode); must be 0.
   */
  public long textMeasureHarmful() {
    return textHarmful.sum();
  }

  /** NDC-1: chain-invalid script txs the character Text measure fails, as the chain did. */
  public long textMeasureRepaired() {
    return textRepaired.sum();
  }

  /** Script-bearing txs evaluated across all phase-2 eras. */
  public long phase2ScriptTxs() {
    return phase2ScriptTxs.sum();
  }

  /**
   * Legacy accessor — the script-bearing txs evaluated. Pre-G3 this counted only Conway; now it
   * counts every phase-2 era (Alonzo V1, Babbage V1/V2, Conway V1/V2/V3), i.e. {@link
   * #phase2ScriptTxs()}. Retained so existing callers/tests are unchanged.
   */
  public long conwayScriptTxs() {
    return phase2ScriptTxs.sum();
  }

  public long redeemersEvaluated() {
    return redeemersEvaluated.sum();
  }

  public long matched() {
    return matched.sum();
  }

  public long unjudged() {
    return unjudged.sum();
  }

  /** Bean VALID but chain {@code is_valid=false} — the safety violation; MUST be 0. */
  public long dangerous() {
    return dangerous.sum();
  }

  /** Bean INVALID but chain {@code is_valid=true} — conservative (safe-direction). */
  public long safeDirection() {
    return safeDirection.sum();
  }

  /** Phase-2 evaluation that threw (counted as a divergence to investigate). */
  public long threw() {
    return threw.sum();
  }

  /** Seed one full-output UTxO entry — for tests + pre-Conway carry. */
  void seed(Transaction.Input in, UtxoEntry entry) {
    utxo.put(in, entry);
  }
}
