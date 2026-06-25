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
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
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
 * <p><b>Cost model.</b> Incr 1 seeds the deployed <b>V3</b> cost model <em>statically</em> from a
 * Conway snapshot's {@link ProtocolParams} (the A6/preprod windowed approach, which reached 0
 * divergences) — passed straight into {@link Phase2Validator#evaluateScripts}. A {@code
 * cost_models}-change governance action inside the replayed span is the only thing the static seed
 * misses; that would surface here as a divergence (a finding), and tracking {@code cost_models} via
 * the governance enactor across boundaries is the Incr 2/3 refinement.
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

  /** The deployed V3 cost-model pparams seeded statically from a Conway snapshot. */
  private final ProtocolParams pparams;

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
   * @param pparams the deployed V3 cost-model protocol parameters (from a Conway snapshot)
   * @param slotTime the network slot→POSIX conversion, or {@code null} for the legacy raw-slot path
   * @param progressEvery print a running tally every N script-bearing Conway blocks (0 = silent)
   */
  public Phase2GenesisSoak(ProtocolParams pparams, SlotTime slotTime, int progressEvery) {
    this.pparams = pparams;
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
      // All-era body decode: BlockView only populates bodySegments() for Conway, so the earlier
      // segwit eras (Shelley→Babbage) — which the from-genesis stream traverses — need the segments
      // read directly from the cardanoBlock. ConwayBlockBody.decode is era-agnostic given those
      // segments (preConway selects the lenient value domain for Shelley→Babbage).
      ConwayBlockBody body = ConwayBlockBody.decode(bodySegments(slice.raw()), arm < CONWAY_ARM);
      if (arm == CONWAY_ARM) {
        checkConwayBlock(body);
      } else {
        // Earlier segwit era (Shelley→Babbage): no phase-2 yet (Incr 3 backfill), but carry its
        // outputs so a later Conway script tx can resolve an input produced here.
        applyOutputsAndConsume(body);
      }
    }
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
   * Phase-2 cross-check + UTxO carry for one Conway block. Package-private so a test can drive the
   * hook on a constructed {@link ConwayBlockBody} (the production CBOR-decode path is exercised by
   * {@link #observeChunk}). Increments {@link #conwayBlocks} as {@code observeChunk} would.
   */
  void checkConwayBlock(ConwayBlockBody body) {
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
        evaluate(bt, working);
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
   * Evaluate one script-bearing tx's phase-2 through the production {@link Phase2Validator} and
   * classify the verdict vs the chain's {@code is_valid} flag.
   */
  private void evaluate(
      ConwayBlockBody.BlockTransaction bt, Map<Transaction.Input, UtxoEntry> working) {
    String id = HEX.formatHex(bt.tx().txId());
    try {
      Phase2Validator.Result r =
          Phase2Validator.evaluateScripts(bt.tx(), bt.witnessSet(), pparams, working, slotTime);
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
