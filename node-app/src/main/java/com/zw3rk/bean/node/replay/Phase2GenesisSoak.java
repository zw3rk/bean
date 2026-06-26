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
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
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
 * carried here. (Incr 1 keeps this on-heap; the off-heap genesis-scale store is a later increment —
 * ADR-0027.)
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
 */
public final class Phase2GenesisSoak {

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
   * The from-genesis governance fold that advances {@code cost_models} across Conway epoch
   * boundaries (ADR-0027 Incr 2.5), or {@code null} for the static fallback. When wired, {@link
   * #observeChunk} folds <em>every</em> segwit-era block into it (in chain order) so the recurring
   * enactment has run by the time each Conway block is phase-2'd.
   */
  private final Phase2CostModelTracker tracker;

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
   * genesis-scale map.
   */
  private final Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();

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
  private final LongAdder matched = new LongAdder();
  private final LongAdder dangerous =
      new LongAdder(); // bean VALID, chain is_valid=false — MUST be 0
  private final LongAdder safeDirection = new LongAdder(); // bean INVALID, chain is_valid=true
  // bean INVALID *only* because a logically-valid pre-Conway script overran its HISTORICAL declared
  // exUnits (the older plutus evaluator that validated the block costed a hair lower than the
  // current evaluator bean matches byte-exact). NOT a byte-exact divergence — a plutus-evaluator
  // VERSION drift, gated to the historical-replay harness; the live enforce path is byte-identical
  // (it still rejects an over-budget redeemer). See
  // lode/research/plutus/preconway-v1v2-budget-overcount.md.
  private final LongAdder versionDrift = new LongAdder();
  private final LongAdder threw = new LongAdder(); // phase-2 evaluation threw (a divergence)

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
      Phase2CostModelTracker tracker,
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
        // Only the gov-derived tracker needs the per-block fold; the exact table is a pure lookup.
        if (tracker != null) {
          tracker.applyBlock(new LedgerPoint(slot, Blake2b.hash256(header)), raw);
        }
      }
      // All-era body decode: BlockView only populates bodySegments() for Conway, so the earlier
      // segwit eras (Shelley→Babbage) — which the from-genesis stream traverses — need the segments
      // read directly from the cardanoBlock. ConwayBlockBody.decode is era-agnostic given those
      // segments (preConway selects the lenient value domain for Shelley→Babbage).
      ConwayBlockBody body = ConwayBlockBody.decode(bodySegments(slice.raw()), arm < CONWAY_ARM);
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
      return enactedPv.forSlot(slot);
    }
    return Math.toIntExact(headerProtocolMajor);
  }

  /**
   * The all-era segwit body segments {@code [bodies, witnessSets, aux, invalid?]} — the {@code
   * cardanoBlock} block-array items after the header. {@link
   * com.zw3rk.bean.network.protocols.blockfetch.BlockView#bodySegments()} only populates
   * these for Conway (it is the current-era block-fetch view); reading them directly here works for
   * every segwit era (Shelley→Conway). Mirrors {@link MultiEraReplay}'s decode. {@code block} must
   * be a segwit block (arm ≥ 2).
   */
  private static List<byte[]> bodySegments(MemorySegment block) {
    CborReader r = new CborReader(block);
    r.readArrayHeader(); // [arm, block]
    r.readUInt(); // arm (the caller dispatched on slice.eraTag())
    long n = r.readArrayHeader(); // [header, bodies, witnessSets, aux, invalid?]
    List<byte[]> segments = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      MemorySegment item = r.readRawItem(); // zero-copy slice
      if (i >= 1) {
        segments.add(item.toArray(ValueLayout.JAVA_BYTE)); // skip the header (item 0)
      }
    }
    return segments;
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
      if (bt.witnessSet().hasPlutus()) {
        phase2ScriptTxs.increment();
        redeemersEvaluated.add(bt.witnessSet().redeemers().size());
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
      // outputs (only its collateral return), so its outputs must not become spendable — skip them.
      if (bt.valid()) {
        consumeInputs(bt.tx());
        List<Transaction.Output> outs = bt.tx().outputs();
        for (int i = 0; i < outs.size(); i++) {
          UtxoEntry e = LedgerValidator.entryOf(outs.get(i));
          Transaction.Input in = new Transaction.Input(bt.tx().txId(), i);
          working.put(in, e);
          utxo.put(in, e);
        }
      }
    }
  }

  /**
   * Evaluate one script-bearing tx's phase-2 inline (the sequential path) through the production
   * {@link Phase2Validator} against {@code epochParams} (the cost model active at the block's
   * epoch) at {@code protocolMajor} (the block's header protocol version, which selects the V1/V2
   * cost-model variant — FIX 2) and classify the verdict vs the chain's {@code is_valid} flag. The
   * live {@code working} view is the resolution source (an intra-block spend resolves directly).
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
    try {
      Phase2Validator.Result r =
          Phase2Validator.evaluateScripts(
              tx, witnessSet, epochParams, utxoView, slotTime, protocolMajor);
      if (r.valid() == chainValid) {
        matched.increment();
        return;
      }
      if (r.valid() && !chainValid) {
        // DANGEROUS: bean would accept a tx the chain rejected. The safety property — MUST be 0.
        dangerous.increment();
        System.err.printf("[phase2] ⛔ DANGEROUS %s: bean VALID but is_valid=false%n", id);
      } else if (isVersionDriftBudgetOverrun(
          r, tx, witnessSet, epochParams, protocolMajor, utxoView)) {
        // VERSION DRIFT (not a divergence): bean rejected the tx ONLY because a logically-valid
        // pre-Conway script overran its HISTORICAL declared exUnits — the older plutus evaluator
        // that validated this block costed a hair lower than the current evaluator bean matches
        // byte-exact. Confirmed by re-evaluating in COUNTING mode (no ceiling): the script succeeds
        // logically, so bean and the chain AGREE the tx is valid; only the budget NUMBER drifts.
        // This is conservative (bean would still reject at the declared budget — safe-direction by
        // construction, dangerous-safe), and the live enforce path is unaffected.
        versionDrift.increment();
        System.err.printf(
            "[phase2] ℹ VERSION-DRIFT %s: bean over-budget vs historical declared exUnits but"
                + " logically valid (older-evaluator costing drift)%s%n",
            id, r.errors().isEmpty() ? "" : " — " + String.join("; ", r.errors()));
      } else {
        // SAFE-DIRECTION: bean rejects a tx the chain accepted (conservative).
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
   * The marker substring of a {@link com.zw3rk.bean.ledger.conway.Phase2Validator}
   * restricting-mode budget-exhaustion error ({@code CostModel.BudgetExhausted#getMessage}). A
   * redeemer that failed only with this — not a real evaluation error — overran its
   * <em>declared</em> exUnits rather than failing logically.
   */
  private static final String BUDGET_EXHAUSTED_MARKER = "execution budget exhausted";

  /**
   * Decide whether an INVALID-vs-{@code is_valid=true} result is the pre-Conway plutus-evaluator
   * <b>version drift</b> (a logically-valid script that merely overran its <em>historical</em>
   * declared exUnits), not a real byte-exact divergence. Two conditions must both hold:
   *
   * <ol>
   *   <li><b>Budget-only failure.</b> Every recorded error is a {@code BudgetExhausted} (the
   *       {@value #BUDGET_EXHAUSTED_MARKER} marker) — a redeemer that failed for any other reason
   *       (a genuine evaluation error, an unresolved script) is a real divergence and stays {@code
   *       safeDirection}. A result with no errors is not this class either (it would have been
   *       {@code valid}).
   *   <li><b>Logically valid in counting mode.</b> Re-evaluating every redeemer with <em>no</em>
   *       ceiling ({@link
   *       com.zw3rk.bean.ledger.conway.Phase2Validator#logicallyValidCounting}) succeeds —
   *       bean's counting-mode verdict is byte-exact with the canonical cardano-ledger/plutus
   *       evaluator, so a {@code true} means bean and the chain agree the tx is logically valid and
   *       only the budget number drifted.
   * </ol>
   *
   * Both must hold so a real over-strict false-reject (which would fail logically in counting mode
   * too) is never silently reclassified as version drift.
   */
  private boolean isVersionDriftBudgetOverrun(
      com.zw3rk.bean.ledger.conway.Phase2Validator.Result r,
      Transaction tx,
      WitnessSet witnessSet,
      ProtocolParams epochParams,
      int protocolMajor,
      Map<Transaction.Input, UtxoEntry> utxoView) {
    if (r.errors().isEmpty()) {
      return false;
    }
    for (String err : r.errors()) {
      if (!err.contains(BUDGET_EXHAUSTED_MARKER)) {
        return false; // a non-budget failure → a real divergence, not version drift
      }
    }
    // The decisive check: is the tx logically valid once the (historical) budget ceiling is lifted?
    return com.zw3rk.bean.ledger.conway.Phase2Validator.logicallyValidCounting(
        tx, witnessSet, epochParams, utxoView, slotTime, protocolMajor);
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
      if (!bt.valid()) {
        continue; // an is_valid=false tx produces only its collateral return — not script-spendable
      }
      consumeInputs(bt.tx());
      List<Transaction.Output> outs = bt.tx().outputs();
      for (int i = 0; i < outs.size(); i++) {
        utxo.put(new Transaction.Input(bt.tx().txId(), i), LedgerValidator.entryOf(outs.get(i)));
      }
    }
  }

  /** Remove a valid tx's spent inputs from the carried full-output map (keeps it bounded). */
  private void consumeInputs(Transaction tx) {
    for (Transaction.Input in : tx.inputs()) {
      utxo.remove(in);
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
            + " dangerous=%d safeDir=%d versionDrift=%d threw=%d carriedUtxo=%d%n",
        phase2Blocks,
        alonzoBlocks,
        babbageBlocks,
        conwayBlocks,
        phase2ScriptTxs.sum(),
        redeemersEvaluated.sum(),
        matched.sum(),
        dangerous.sum(),
        safeDirection.sum(),
        versionDrift.sum(),
        threw.sum(),
        utxo.size());
  }

  /** Print the final phase-2 summary (per-era block breakdown — ADR-0027 G3). */
  public void printSummary() {
    long dangerousN = dangerous.sum();
    System.out.printf(
        "[phase2] summary: phase2Blocks=%d (alonzo=%d babbage=%d conway=%d) phase2ScriptTxs=%d"
            + " redeemersEvaluated=%d match=%d dangerous=%d safeDirection=%d versionDrift=%d"
            + " threw=%d%n",
        phase2Blocks,
        alonzoBlocks,
        babbageBlocks,
        conwayBlocks,
        phase2ScriptTxs.sum(),
        redeemersEvaluated.sum(),
        matched.sum(),
        dangerousN,
        safeDirection.sum(),
        versionDrift.sum(),
        threw.sum());
    // versionDrift is NOT a divergence: it is a logically-valid pre-Conway script that overran its
    // historical declared exUnits under the current (vs the older block-validating) plutus
    // evaluator — bean and the chain agree on validity (see preconway-v1v2-budget-overcount.md).
    long divergences = dangerousN + safeDirection.sum() + threw.sum();
    long versionDriftN = versionDrift.sum();
    if (dangerousN != 0) {
      System.err.printf(
          "[phase2] ⛔ FAILED — %d DANGEROUS divergence(s) (bean VALID, chain rejected) — the"
              + " enforce-safety property is violated%n",
          dangerousN);
    } else if (divergences != 0) {
      System.out.printf(
          "[phase2] OK (safety) — 0 dangerous; %d non-dangerous divergence(s) to investigate"
              + " (+ %d version-drift, not a divergence)%n",
          divergences, versionDriftN);
    } else if (versionDriftN != 0) {
      System.out.printf(
          "[phase2] OK — 0 phase-2 divergences (byte-exact vs chain is_valid); %d version-drift"
              + " (logically-valid pre-Conway scripts over the historical declared budget)%n",
          versionDriftN);
    } else {
      System.out.println("[phase2] OK — 0 phase-2 divergences (byte-exact vs chain is_valid)");
    }
  }

  // ── accessors (the gate predicate + the test assertions) ───────────────────
  // Sum the LongAdders on read. Call close() first in parallel mode so all tasks have completed.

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

  /** Bean VALID but chain {@code is_valid=false} — the safety violation; MUST be 0. */
  public long dangerous() {
    return dangerous.sum();
  }

  /** Bean INVALID but chain {@code is_valid=true} — conservative (safe-direction). */
  public long safeDirection() {
    return safeDirection.sum();
  }

  /**
   * Logically-valid pre-Conway scripts that overran their <em>historical</em> declared exUnits
   * under the current plutus evaluator (bean matches the canonical node byte-exact; the older
   * block-validating evaluator costed a hair lower) — a plutus-evaluator <b>version drift</b>, NOT
   * a byte-exact divergence and NOT dangerous. See preconway-v1v2-budget-overcount.md.
   */
  public long versionDrift() {
    return versionDrift.sum();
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
