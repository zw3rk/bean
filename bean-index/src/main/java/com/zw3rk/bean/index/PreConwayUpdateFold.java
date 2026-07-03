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
package com.zw3rk.bean.index;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.index.GenesisAccounting.PreConwayConfig;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Enact.PreConwayUpdateResult;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.AlonzoGenesisParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.ConwayGenesisParams;
import com.zw3rk.bean.ledger.conway.PreConwayUpdateState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.lang.foreign.MemorySegment;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.LongUnaryOperator;

/**
 * The from-genesis <b>pre-Conway protocol-parameter update fold</b> (task&nbsp;T5.4-F) — walks a
 * positional pparams array forward from a Shelley-shape genesis seed across each pre-Conway hard
 * fork, applying the genesis-key {@code update} proposals (Shelley..Babbage UPEC) the chain carried
 * in between, so a from-genesis replay reconstructs the deployed pparams the same way the node's
 * cross-era {@code translatePParams}/UPEC rule does. This is the mutable driver that threads
 * together the four landed building blocks:
 *
 * <ul>
 *   <li><b>A</b> {@code UpdateProposals} decodes each tx-body key-6 {@code update} field;
 *   <li><b>C</b> {@link PreConwayUpdateState} accumulates the proposals + runs the genesis-quorum
 *       tally at each epoch boundary;
 *   <li><b>B (shape-aware)</b> {@link Enact#applyPreConwayUpdateInShape} overlays the boundary's
 *       quorum winner onto the current era-shape array (and surfaces {@code d} for the
 *       decentralisation schedule);
 *   <li><b>D</b> {@link HardForkPParams} translates the array across each era hard fork, detected
 *       from the block's era proto-major (<b>E</b>).
 * </ul>
 *
 * <p><b>Per-word invariant.</b> The array is held in the <em>current era's pre-Conway shape</em>
 * (Shelley 18 slots → Alonzo 25 → Babbage 23 → Conway 30), with coins-per-UTxO in <b>per-word</b>
 * units from Mary→Alonzo until the single ÷8 at Alonzo→Babbage — so an Alonzo {@code
 * coinsPerUTxOWord} update lands per-word before that division. Once the array reaches Conway shape
 * ({@link #arrayIsConway()}) this fold is done: the Conway-era {@code ParameterChange} governance
 * actions are owned by the RATIFY/ENACT path (#71), which takes over the 30-slot array.
 *
 * <p><b>Mutable but journal-friendly.</b> The driver mutates in place, but every field is either
 * immutable ({@link PreConwayUpdateState}, the {@code byte[]} array replaced wholesale) or a small
 * copyable map, so {@link #snapshot()} / {@link #restore(Snapshot)} give the projection the same
 * last-write-wins rollback the enactment state uses — a reorg across a boundary reverts the applied
 * update <em>and</em> any hard-fork translation. Confined to the single index-writer thread.
 */
public final class PreConwayUpdateFold {

  /**
   * The ordered pre-Conway era sequence whose boundaries change the pparams array shape; the
   * ordinal is the fold's shape cursor. Byron carries no pparams and is not represented (its blocks
   * map to a negative ordinal and are ignored). {@code floorMajor} is the era's lowest protocol
   * major (the {@code Era.protocolMajorLow} tag {@link
   * com.zw3rk.bean.index.ingest.MultiEraBlockDecoder} carries on each block), used to map an
   * observed block era to a shape ordinal.
   */
  private enum Shape {
    SHELLEY(2),
    ALLEGRA(3),
    MARY(4),
    ALONZO(5),
    BABBAGE(7),
    CONWAY(9);

    private final int floorMajor;

    Shape(int floorMajor) {
      this.floorMajor = floorMajor;
    }
  }

  private static final Shape[] SHAPES = Shape.values();

  private final long updateQuorum;
  private final AlonzoGenesisParams alonzoParams;
  private final ConwayGenesisParams conwayParams;
  private final LongUnaryOperator
      firstSlotOf; // epoch → its first absolute slot (for the UPEC cutoff)

  // ---- evolving state (snapshot/restore for rollback) ----
  private PreConwayUpdateState updateState;
  private byte[] array; // the current era-shape positional pparams array (replaced wholesale)
  private int shapeOrdinal; // the array's current era shape (index into SHAPES)
  private int observedOrdinal; // the highest era observed from folded blocks (the pending target)
  // firstEpoch → enacted decentralisation d — the schedule the pre-Conway update ramp builds
  // (task #20/#42's DecentralisationSchedule, sourced from the on-chain d updates rather than a
  // hand-provided constant/step map). Seeded with the genesis d at epoch 0 so it is non-empty.
  private final NavigableMap<Long, Ratio> decentralisationSteps = new TreeMap<>();

  private PreConwayUpdateFold(
      PreConwayUpdateState updateState,
      byte[] shelleyArray,
      long updateQuorum,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      LongUnaryOperator firstSlotOf) {
    this.updateState = updateState;
    this.array = shelleyArray.clone();
    this.updateQuorum = updateQuorum;
    this.alonzoParams = alonzoParams;
    this.conwayParams = conwayParams;
    this.firstSlotOf = firstSlotOf;
    this.shapeOrdinal = Shape.SHELLEY.ordinal();
    this.observedOrdinal = Shape.SHELLEY.ordinal();
    // Seed the decentralisation schedule with the genesis d (Shelley array slot 12) at epoch 0.
    this.decentralisationSteps.put(0L, decodeRational(rationalSlot(shelleyArray, 12)));
  }

  /**
   * Seed the fold from a network's genesis: the Shelley-shape 18-slot pparams array ({@link
   * GenesisAccounting#assembleShelleyPParamsArray}), the UPEC config (k/f/updateQuorum), the
   * per-word Alonzo + Conway hard-fork launch defaults, and the epoch→first-slot function (the UPEC
   * tail-window cutoff). The stability window is derived {@code ceiling(3k/f)} inside {@link
   * PreConwayUpdateState#initial}.
   */
  public static PreConwayUpdateFold seed(
      byte[] shelleyArray,
      PreConwayConfig config,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      LongUnaryOperator firstSlotOf) {
    PreConwayUpdateState state =
        PreConwayUpdateState.initial(
            config.securityParam(), config.activeSlotCoeff(), config.updateQuorum());
    return new PreConwayUpdateFold(
        state, shelleyArray, config.updateQuorum(), alonzoParams, conwayParams, firstSlotOf);
  }

  // ---- collection
  // --------------------------------------------------------------------------------

  /**
   * Observe a folded block's era (from its proto-major tag, {@link
   * com.zw3rk.bean.index.IngestBlock#protoMajor()}), raising the pending target era so the
   * next boundary applies any hard-fork translation the era transition requires. Blocks with no
   * captured proto version, or Byron blocks (no pparams), are ignored.
   */
  public void observeBlockEra(int protoMajor) {
    int ord = shapeOrdinalForMajor(protoMajor);
    if (ord > observedOrdinal) {
      observedOrdinal = ord;
    }
  }

  /**
   * Fold one accepted tx's decoded {@code update} into the tally, routing it (current- vs
   * next-epoch window) via {@link PreConwayUpdateState#collect}. The tx's block is at {@code
   * blockSlot} in {@code currentEpoch}; the next epoch's first slot (the UPEC cutoff base) is
   * derived from the fold's epoch→first-slot function. No-op once the array has reached Conway
   * shape (Conway retired the pre-Conway {@code update} mechanism for on-chain governance).
   */
  public void collect(Update update, long blockSlot, long currentEpoch) {
    if (arrayIsConway() || update.isEmpty()) {
      return;
    }
    long firstSlotNextEpoch = firstSlotOf.applyAsLong(currentEpoch + 1);
    updateState = updateState.collect(update, blockSlot, currentEpoch, firstSlotNextEpoch);
  }

  // ---- boundary
  // ----------------------------------------------------------------------------------

  /** The outcome of an epoch-boundary fold: whether the served array changed and how. */
  public record BoundaryResult(
      boolean winnerApplied, boolean hardForkApplied, boolean conwayReached) {
    /** Whether the boundary changed the evolving pparams array at all. */
    public boolean changed() {
      return winnerApplied || hardForkApplied;
    }
  }

  /**
   * Run one epoch boundary (leaving {@code completedEpoch}, entering {@code completedEpoch + 1}) in
   * the byte-exact order <b>update → hard fork</b>:
   *
   * <ol>
   *   <li>tally the genesis-quorum winner over {@code completedEpoch}'s proposals and advance the
   *       tally state ({@link PreConwayUpdateState#atEpochBoundary});
   *   <li>if a winner cleared quorum, overlay it onto the current era-shape array ({@link
   *       Enact#applyPreConwayUpdateInShape}) and record any enacted {@code d} into the
   *       decentralisation schedule for the entering epoch;
   *   <li>apply one hard-fork translation ({@link HardForkPParams}) if the entering epoch has
   *       crossed into a new era (per the observed block eras) — walking the array shape one era
   *       forward, at most once per boundary (one hard fork per boundary).
   * </ol>
   *
   * <p>Once the array reaches Conway shape the pre-Conway mechanism is retired: the winner overlay
   * is skipped (Conway uses {@code ParameterChange}) and no further hard fork is applied here.
   */
  public BoundaryResult atEpochBoundary(long completedEpoch) {
    PreConwayUpdateState.BoundaryResult tally = updateState.atEpochBoundary();
    updateState = tally.next();

    boolean winnerApplied = false;
    if (!arrayIsConway() && tally.winner().isPresent()) {
      Map<Integer, byte[]> present = new LinkedHashMap<>();
      tally.winner().get().fields().forEach((k, v) -> present.put(k, v.raw()));
      PreConwayUpdateResult applied = Enact.applyPreConwayUpdateInShape(array, present);
      array = applied.pparamsArray();
      winnerApplied = true;
      // Route the d-sink to the decentralisation schedule: the d enacted at this boundary takes
      // effect for the epoch just entered (completedEpoch + 1) onward.
      applied
          .decentralisationParam()
          .ifPresent(d -> decentralisationSteps.put(completedEpoch + 1, decodeRational(d)));
    }

    boolean hardForkApplied = false;
    if (!arrayIsConway() && observedOrdinal > shapeOrdinal) {
      array = translateOneEra();
      shapeOrdinal++;
      hardForkApplied = true;
    }
    return new BoundaryResult(winnerApplied, hardForkApplied, arrayIsConway());
  }

  /** Advance the array one era forward via the matching {@link HardForkPParams} translation. */
  private byte[] translateOneEra() {
    Shape from = SHAPES[shapeOrdinal];
    return switch (from) {
      case SHELLEY -> HardForkPParams.shelleyToAllegra(array);
      case ALLEGRA -> HardForkPParams.allegraToMary(array);
      case MARY -> HardForkPParams.maryToAlonzo(array, alonzoParams);
      case ALONZO -> HardForkPParams.alonzoToBabbage(array);
      case BABBAGE -> HardForkPParams.babbageToConway(array, conwayParams);
      case CONWAY -> array; // already Conway — no further pre-Conway hard fork
    };
  }

  // ---- query
  // -------------------------------------------------------------------------------------

  /** The current evolving positional pparams array (a defensive copy). */
  public byte[] currentArray() {
    return array.clone();
  }

  /**
   * Whether the array has reached Conway shape — the pre-Conway fold is then complete (#71 owns).
   */
  public boolean arrayIsConway() {
    return shapeOrdinal >= Shape.CONWAY.ordinal();
  }

  /** The genesis quorum threshold (for logging / inspection). */
  public long updateQuorum() {
    return updateQuorum;
  }

  /**
   * A live {@link DecentralisationSchedule} view over the update-enacted {@code d} ramp: the
   * greatest {@code firstEpoch} step not after the queried epoch (left-continuous), seeded with the
   * genesis {@code d} at epoch 0. Reflects whatever steps the fold has enacted so far, so wiring it
   * as the projection's schedule feeds the from-genesis reward calc the on-chain {@code d} for each
   * pre-Conway epoch (task&nbsp;#20/#42) rather than a frozen genesis constant.
   */
  public DecentralisationSchedule asDecentralisationSchedule() {
    return epoch -> {
      var e = decentralisationSteps.floorEntry(epoch);
      return e != null ? e.getValue() : decentralisationSteps.firstEntry().getValue();
    };
  }

  // ---- rollback snapshot
  // -------------------------------------------------------------------------

  /**
   * An immutable snapshot of the fold's evolving state for the projection's per-block rollback
   * journal. The {@code byte[]} array is held by reference (it is always replaced wholesale, never
   * mutated in place, so the reference stays a valid snapshot); the {@link PreConwayUpdateState} is
   * already immutable; the decentralisation steps are copied.
   */
  public record Snapshot(
      PreConwayUpdateState updateState,
      byte[] array,
      int shapeOrdinal,
      int observedOrdinal,
      NavigableMap<Long, Ratio> decentralisationSteps) {}

  /** Capture the current state for rollback (see {@link #restore}). */
  public Snapshot snapshot() {
    return new Snapshot(
        updateState, array, shapeOrdinal, observedOrdinal, new TreeMap<>(decentralisationSteps));
  }

  /** Restore a previously {@linkplain #snapshot() captured} state after a reorg. */
  public void restore(Snapshot s) {
    this.updateState = s.updateState();
    this.array = s.array();
    this.shapeOrdinal = s.shapeOrdinal();
    this.observedOrdinal = s.observedOrdinal();
    this.decentralisationSteps.clear();
    this.decentralisationSteps.putAll(s.decentralisationSteps());
  }

  // ---- helpers
  // -----------------------------------------------------------------------------------

  /** The shape ordinal for a block's era proto-major, or {@code -1} for Byron / unknown. */
  private static int shapeOrdinalForMajor(int protoMajor) {
    int best = -1;
    for (int i = 0; i < SHAPES.length; i++) {
      if (protoMajor >= SHAPES[i].floorMajor) {
        best = i;
      }
    }
    return best;
  }

  /** The verbatim CBOR bytes of positional slot {@code index} of a definite-length array. */
  private static byte[] rationalSlot(byte[] array, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    for (int i = 0; i < index && i < n; i++) {
      r.skipValue();
    }
    long start = r.position();
    r.skipValue();
    return r.copyBytes(start, r.position());
  }

  /** Decode a {@code #6.30([num, den])} (optional tag) rational value to an exact {@link Ratio}. */
  private static Ratio decodeRational(byte[] value) {
    CborReader r = new CborReader(MemorySegment.ofArray(value));
    if (r.peekMajorType() == 6) {
      r.readTag(); // 30
    }
    r.readArrayHeader();
    return Ratio.of(r.readUInt(), r.readUInt());
  }
}
