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
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * The {@code --phase2} hook of the from-genesis validating replay (ADR-0027, Incr 1). As {@link
 * GenesisReplayMain} replays settled history through the production path, this re-checks every
 * <b>Conway</b> script-bearing transaction's phase-2 (Plutus) validity against the chain's recorded
 * {@code is_valid} flag — the comprehensive form of the windowed HE-C5 differential, run at disk
 * speed over the full settled Conway history.
 *
 * <p>Per Conway block (cardanoBlock arm {@value BlockView#CONWAY_BLOCK}), for each transaction that
 * carries Plutus scripts/redeemers ({@code witnessSet().hasPlutus()}), it resolves the tx's inputs
 * from the carried full-output UTxO (evolved across the block via an {@link OverlayUtxoMap} so an
 * intra-block Plutus spend resolves), evaluates the scripts through the production {@link
 * Phase2Validator}, and compares the recomputed verdict to the block's {@code is_valid}. This is
 * exactly {@link com.zw3rk.bean.node.BlockValidator#phase2Divergences} on the from-genesis
 * stream, with the carried UTxO standing in for the live ledger view.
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
 * <p><b>Not thread-safe.</b> A replay is a sequential fold; feed blocks from the one replay thread.
 */
public final class Phase2GenesisSoak {

  private static final HexFormat HEX = HexFormat.of();

  /** Conway's arm in the {@code cardanoBlock} union (= 7). */
  private static final int CONWAY_ARM = Era.CONWAY.blockArm();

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

  /** The network slot→POSIX conversion for the ScriptContext validity interval. */
  private final SlotTime slotTime;

  /** Print one running-tally line every N Conway blocks carrying a script tx (0 = silent). */
  private final int progressEvery;

  /**
   * The carried full-output UTxO: {@code (txId, index) -> resolved entry}. Populated from every
   * segwit-era block's outputs (Shelley onward) and consumed as inputs are spent, so a Conway
   * script tx resolves any prior segwit output. Distinct from {@link GenesisReplayMain}'s coin-only
   * genesis-scale map.
   */
  private final Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();

  // ── running tally ────────────────────────────────────────────────────────
  private long conwayBlocks;
  private long conwayScriptTxs;
  private long redeemersEvaluated;
  private long matched;
  private long dangerous; // bean VALID, chain is_valid=false — MUST be 0
  private long safeDirection; // bean INVALID, chain is_valid=true
  private long threw; // phase-2 evaluation threw (counted as a divergence to investigate)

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
    this(pparams, null, perEpoch, slotTime, progressEvery);
  }

  /**
   * The full constructor: the {@code tracker} drives the from-genesis governance fold (the
   * gov-derived fallback), the {@code perEpoch} lookup selects the model per slot. When the exact
   * vendored table is the source, {@code tracker} is {@code null} (no fold) and {@code perEpoch} is
   * the table. A regression passes a {@code null} tracker and a deterministic {@code perEpoch} to
   * assert the per-epoch selection in isolation. Package-visible — production callers use the
   * public constructors.
   */
  Phase2GenesisSoak(
      ProtocolParams pparams,
      Phase2CostModelTracker tracker,
      PerEpochCostModel perEpoch,
      SlotTime slotTime,
      int progressEvery) {
    this.pparams = pparams;
    this.tracker = tracker;
    this.perEpoch = perEpoch;
    this.slotTime = slotTime;
    this.progressEvery = progressEvery;
  }

  /**
   * Observe a chunk's decoded block slices (in chain order). For Conway blocks, run the phase-2
   * cross-check; for any segwit-era block, accumulate its outputs into the carried full-output UTxO
   * so later Conway script txs can resolve their inputs. Byron blocks (arm &lt; 2) are skipped here
   * — their coin-only carry stays in {@link GenesisReplayMain}'s primary map.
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
        if (arm >= 6) { // Babbage(6)/Conway(7): a Praos header carrying protocol_version
          BlockHeader h = BlockHeader.decodeConway(header);
          slot = h.slot();
          // The from-genesis staking replay has no HardForkCombinator enactment, so the block
          // header is the PV source. The major selects the PlutusV1/V2 cost-model variant (B for
          // pv9/10, D for pv11; B↔D differ on the division builtins) so a division-using V1/V2
          // script at an earlier PV is costed under exactly the shape its protocol version dictated
          // (G4), not the PV-11 default.
          protocolMajor = Math.toIntExact(h.protocolMajor());
        } else {
          slot = TPraosHeader.decode(header).slot(); // the pre-Babbage segwit eras (no phase-2 yet)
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
      if (arm == CONWAY_ARM) {
        // Select the cost model active at this block's epoch (per-epoch lookup), else the static
        // fallback (slot < 0 when no per-epoch source is wired), at this block's protocol version.
        checkConwayBlock(body, paramsForBlock(slot), protocolMajor);
      } else {
        // Earlier segwit era (Shelley→Babbage): no phase-2 yet (Incr 3 backfill), but carry its
        // outputs so a later Conway script tx can resolve an input produced here.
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
   * #conwayBlocks} as {@code observeChunk} would.
   */
  void checkConwayBlock(ConwayBlockBody body) {
    checkConwayBlock(body, pparams, Phase2Validator.DEFAULT_PROTOCOL_MAJOR);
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
    checkConwayBlock(body, paramsForBlock(slot), Phase2Validator.DEFAULT_PROTOCOL_MAJOR);
  }

  /**
   * As {@link #checkConwayBlockAtSlot(ConwayBlockBody, long)} but at an explicit {@code
   * protocolMajor} — so a regression can assert the FIX 2 V1/V2 variant selection (a pv9/10 block
   * costed under variant B, a pv11 block under variant D) on constructed fixtures.
   */
  void checkConwayBlockAtSlot(ConwayBlockBody body, long slot, int protocolMajor) {
    checkConwayBlock(body, paramsForBlock(slot), protocolMajor);
  }

  /**
   * Phase-2 cross-check + UTxO carry for one Conway block, against {@code epochParams} — the cost
   * model active at the block's epoch (ADR-0027 Incr 2.5) — at protocol-major version {@code
   * protocolMajor}, which selects the PlutusV1/V2 cost-model variant (FIX 2). {@link #observeChunk}
   * passes the per-epoch model + this block's header protocol version; the test overloads default
   * to the PV-11 default. Package-private so a regression can assert the per-epoch + per-PV
   * selection.
   */
  void checkConwayBlock(ConwayBlockBody body, ProtocolParams epochParams, int protocolMajor) {
    conwayBlocks++;
    // Evolve a working view across the block so an intra-block Plutus spend resolves (the same move
    // as BlockValidator.phase2Divergences). OverlayUtxoMap overlays the carried map without
    // mutating
    // it; we fold the block's surviving outputs into the carried map afterwards.
    Map<Transaction.Input, UtxoEntry> working = new OverlayUtxoMap(utxo);
    boolean printed = false;
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.witnessSet().hasPlutus()) {
        conwayScriptTxs++;
        redeemersEvaluated += bt.witnessSet().redeemers().size();
        evaluate(bt, working, epochParams, protocolMajor);
        if (progressEvery > 0 && conwayScriptTxs % progressEvery == 0 && !printed) {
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
   * Evaluate one script-bearing tx's phase-2 through the production {@link Phase2Validator} against
   * {@code epochParams} (the cost model active at the block's epoch) at {@code protocolMajor} (the
   * block's header protocol version, which selects the V1/V2 cost-model variant — FIX 2) and
   * classify the verdict vs the chain's {@code is_valid} flag.
   */
  private void evaluate(
      ConwayBlockBody.BlockTransaction bt,
      Map<Transaction.Input, UtxoEntry> working,
      ProtocolParams epochParams,
      int protocolMajor) {
    String id = HEX.formatHex(bt.tx().txId());
    try {
      Phase2Validator.Result r =
          Phase2Validator.evaluateScripts(
              bt.tx(), bt.witnessSet(), epochParams, working, slotTime, protocolMajor);
      if (r.valid() == bt.valid()) {
        matched++;
        return;
      }
      if (r.valid() && !bt.valid()) {
        // DANGEROUS: bean would accept a tx the chain rejected. The safety property — MUST be 0.
        dangerous++;
        System.err.printf("[phase2] ⛔ DANGEROUS %s: bean VALID but is_valid=false%n", id);
      } else {
        // SAFE-DIRECTION: bean rejects a tx the chain accepted (conservative).
        safeDirection++;
        System.err.printf(
            "[phase2] ⚠ SAFE-DIRECTION %s: bean INVALID but is_valid=true%s%n",
            id, r.errors().isEmpty() ? "" : " — " + String.join("; ", r.errors()));
      }
    } catch (RuntimeException e) {
      threw++;
      System.err.printf(
          "[phase2] ⚠ THREW %s: phase-2 evaluation threw %s (is_valid=%s)%n", id, e, bt.valid());
    }
  }

  /** Carry a non-Conway segwit block's UTxO transition (consume inputs, produce outputs). */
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

  /** Print the running tally line. */
  public void printTally() {
    System.out.printf(
        "    [phase2] conwayBlocks=%d scriptTxs=%d redeemers=%d match=%d dangerous=%d"
            + " safeDir=%d threw=%d carriedUtxo=%d%n",
        conwayBlocks,
        conwayScriptTxs,
        redeemersEvaluated,
        matched,
        dangerous,
        safeDirection,
        threw,
        utxo.size());
  }

  /** Print the final phase-2 summary. */
  public void printSummary() {
    System.out.printf(
        "[phase2] summary: conwayBlocks=%d conwayScriptTxs=%d redeemersEvaluated=%d"
            + " match=%d dangerous=%d safeDirection=%d threw=%d%n",
        conwayBlocks,
        conwayScriptTxs,
        redeemersEvaluated,
        matched,
        dangerous,
        safeDirection,
        threw);
    long divergences = dangerous + safeDirection + threw;
    if (dangerous != 0) {
      System.err.printf(
          "[phase2] ⛔ FAILED — %d DANGEROUS divergence(s) (bean VALID, chain rejected) — the"
              + " enforce-safety property is violated%n",
          dangerous);
    } else if (divergences != 0) {
      System.out.printf(
          "[phase2] OK (safety) — 0 dangerous; %d non-dangerous divergence(s) to investigate%n",
          divergences);
    } else {
      System.out.println("[phase2] OK — 0 phase-2 divergences (byte-exact vs chain is_valid)");
    }
  }

  // ── accessors (the gate predicate + the test assertions) ───────────────────

  public long conwayBlocks() {
    return conwayBlocks;
  }

  public long conwayScriptTxs() {
    return conwayScriptTxs;
  }

  public long redeemersEvaluated() {
    return redeemersEvaluated;
  }

  public long matched() {
    return matched;
  }

  /** Bean VALID but chain {@code is_valid=false} — the safety violation; MUST be 0. */
  public long dangerous() {
    return dangerous;
  }

  /** Bean INVALID but chain {@code is_valid=true} — conservative (safe-direction). */
  public long safeDirection() {
    return safeDirection;
  }

  /** Phase-2 evaluation that threw (counted as a divergence to investigate). */
  public long threw() {
    return threw;
  }

  /** Seed one full-output UTxO entry — for tests + pre-Conway carry. */
  void seed(Transaction.Input in, UtxoEntry entry) {
    utxo.put(in, entry);
  }
}
