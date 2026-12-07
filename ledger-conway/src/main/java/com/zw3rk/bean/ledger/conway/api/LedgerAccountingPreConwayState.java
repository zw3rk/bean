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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Enact.PreConwayUpdateResult;
import com.zw3rk.bean.ledger.conway.GenesisDelegations;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.AlonzoGenesisParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.ConwayGenesisParams;
import com.zw3rk.bean.ledger.conway.PreConwayUpdateState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Private pre-Conway protocol-parameter update state for the accounting provider.
 *
 * <p>The state starts from a Shelley-shape genesis array, accumulates genesis-key UPEC proposals,
 * applies a quorum winner at each epoch boundary, and translates the positional array across the
 * observed pre-Conway hard forks. Once the array reaches Conway shape, governance parameter changes
 * are owned by the provider's Conway accounting state.
 *
 * <p>A proposal is accumulated only under the authority of the genesis delegations the state holds
 * ({@link GenesisDelegations}, inside {@link PreConwayUpdateState}): the proposer is a genesis key
 * and its current delegate signed the transaction. The delegations start as the {@code genDelegs}
 * of the Shelley genesis and follow the chain's genesis-key delegation certificates.
 *
 * <p><b>Checkpoint format 4.</b> Format 1 held no genesis delegations, so a state restored from it
 * could not judge an update; it is refused, and the fold starts again from genesis. No build wrote
 * a format 2. Format 3 held no redeem (AVVM) stash: a state restored from it knows the stash only
 * when it is already past the Shelley-to-Allegra translation; before it the stash is unknown and
 * the translation refuses to guess ({@link #takeRedeemStash}).
 *
 * <p><b>The redeem stash.</b> Upstream stashes the Byron redeem-address (AVVM) outputs of the UTxO
 * at the Byron-to-Shelley translation ({@code stashedAVVMAddresses}, cardano-ledger {@code
 * a8202cd7f3} {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:111-118})
 * and the Shelley-to-Allegra translation removes exactly those outputs from the UTxO and adds their
 * coin to the reserves ({@code returnRedeemAddrsToReserves}, {@code
 * Shelley/LedgerState/NewEpochState.hs:126-145}, run over the stash by {@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Translation.hs:59-72} and ouroboros-consensus {@code
 * 0ce94ef21} {@code Ouroboros/Consensus/Cardano/CanHardFork.hs:441-495}). This state follows the
 * live redeem outputs while the fold is in Byron (the genesis AVVM outputs, plus any Byron
 * transaction output to a redeem address, minus those spent); the provider stops updating it at the
 * Byron-to-Shelley translation, which freezes it as the stash.
 *
 * <p>The array remains in its current era shape throughout the walk: Shelley 18 slots, Alonzo 25,
 * Babbage 23, and Conway 30. Coins-per-UTxO remain in per-word units through Alonzo and undergo the
 * single division by eight in the Alonzo-to-Babbage translation.
 */
final class LedgerAccountingPreConwayState {

  private static final String MAGIC = "bean-accounting-pre-conway";
  private static final int FORMAT_VERSION = 4;

  /** Format 3: as format 4 without the redeem stash and its returned flag. */
  private static final int FORMAT_WITHOUT_REDEEM_STASH = 3;

  /** The format without genesis delegations: refused by {@link #decode}. */
  private static final int FORMAT_WITHOUT_GENESIS_DELEGATIONS = 1;

  private static final int TOP_ARITY = 12;
  private static final int TOP_ARITY_WITHOUT_REDEEM_STASH = 9;
  private static final HexFormat HEX = HexFormat.of();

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

  /**
   * The two-segment epoch-to-slot schedule needed by the UPEC tail-window cutoff.
   *
   * <p>A network without a Byron prefix uses {@code (0, 0, epochLength, epochLength)}. Mainnet uses
   * {@code (208, 4_492_800, 21_600, 432_000)}.
   */
  record EpochSchedule(
      long transitionEpoch, long transitionSlot, long beforeEpochSlots, long afterEpochSlots) {

    EpochSchedule {
      if (transitionEpoch < 0) {
        throw new IllegalArgumentException("transitionEpoch must be non-negative");
      }
      if (transitionSlot < 0) {
        throw new IllegalArgumentException("transitionSlot must be non-negative");
      }
      if (beforeEpochSlots <= 0) {
        throw new IllegalArgumentException("beforeEpochSlots must be positive");
      }
      if (afterEpochSlots <= 0) {
        throw new IllegalArgumentException("afterEpochSlots must be positive");
      }
      long expectedTransitionSlot;
      try {
        expectedTransitionSlot = Math.multiplyExact(transitionEpoch, beforeEpochSlots);
      } catch (ArithmeticException overflow) {
        throw new IllegalArgumentException("pre-transition epoch schedule overflows", overflow);
      }
      if (transitionSlot != expectedTransitionSlot) {
        throw new IllegalArgumentException(
            "transitionSlot must equal transitionEpoch * beforeEpochSlots: expected "
                + expectedTransitionSlot
                + " but found "
                + transitionSlot);
      }
    }

    long firstSlot(long epoch) {
      if (epoch < 0) {
        throw new IllegalArgumentException("epoch must be non-negative: " + epoch);
      }
      try {
        if (epoch < transitionEpoch) {
          return Math.multiplyExact(epoch, beforeEpochSlots);
        }
        return Math.addExact(
            transitionSlot, Math.multiplyExact(epoch - transitionEpoch, afterEpochSlots));
      } catch (ArithmeticException overflow) {
        throw new IllegalArgumentException("epoch schedule overflows at epoch " + epoch, overflow);
      }
    }
  }

  private static final Shape[] SHAPES = Shape.values();

  private final AlonzoGenesisParams alonzoParams;
  private final ConwayGenesisParams conwayParams;
  private final EpochSchedule epochSchedule;

  private PreConwayUpdateState updateState;
  private byte[] array;
  private int shapeOrdinal;
  private int observedOrdinal;

  /**
   * The live Byron redeem outputs (immutable, replaced on change), which the Byron-to-Shelley
   * translation freezes as the stash; empty once the Shelley-to-Allegra translation returned it.
   * {@code null} when unknown: a state restored from a format-3 checkpoint.
   */
  private Set<Transaction.Input> redeemStash;

  /** Whether the Shelley-to-Allegra translation has returned the stash to the reserves. */
  private boolean redeemReturned;

  /** The epoch's accumulated MIR certificates ({@code dsIRewards}); empty at every boundary. */
  private InstantaneousRewards instantaneousRewards = InstantaneousRewards.EMPTY;

  /**
   * Upstream's {@code InstantaneousRewards} (cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/CertState.hs}): the per-credential MIR
   * amounts from each pot and the net pot-to-pot transfers of the epoch. Immutable.
   */
  record InstantaneousRewards(
      Map<com.zw3rk.bean.ledger.conway.Credential, Long> fromReserves,
      Map<com.zw3rk.bean.ledger.conway.Credential, Long> fromTreasury,
      long deltaReserves,
      long deltaTreasury) {
    static final InstantaneousRewards EMPTY = new InstantaneousRewards(Map.of(), Map.of(), 0L, 0L);

    InstantaneousRewards {
      fromReserves = Map.copyOf(fromReserves);
      fromTreasury = Map.copyOf(fromTreasury);
    }

    boolean isEmpty() {
      return fromReserves.isEmpty()
          && fromTreasury.isEmpty()
          && deltaReserves == 0
          && deltaTreasury == 0;
    }
  }

  /**
   * Accumulate one MIR certificate the way the DELEG rule does (cardano-ledger {@code a8202cd7f3}
   * {@code Shelley/Rules/Deleg.hs:374-420}). Below protocol major 5 a certificate's map replaces
   * the epoch's earlier amounts for the same credentials ({@code Map.union credCoinMap'
   * instantaneousRewards}, left-biased); from major 5 ({@code hardforkAlonzoAllowMIRTransfer}) the
   * amounts add ({@code Map.unionWith (<>)}) and a pot-to-pot transfer moves the epoch's deltas.
   * The chain was validated, so the rule's checks (non-negative totals, funds, the slot window)
   * hold and are not judged here.
   */
  void accumulateMir(
      com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove mir, int protocolMajor) {
    InstantaneousRewards ir = instantaneousRewards;
    if (mir.isCrossPot()) {
      if (protocolMajor < 5) {
        throw new IllegalArgumentException(
            "a MIR pot-to-pot transfer below protocol major 5 (MIRTransferNotCurrentlyAllowed)");
      }
      long coin = mir.crossPotCoin().getAsLong();
      instantaneousRewards =
          mir.fromReserves()
              ? new InstantaneousRewards(
                  ir.fromReserves(),
                  ir.fromTreasury(),
                  Math.subtractExact(ir.deltaReserves(), coin),
                  Math.addExact(ir.deltaTreasury(), coin))
              : new InstantaneousRewards(
                  ir.fromReserves(),
                  ir.fromTreasury(),
                  Math.addExact(ir.deltaReserves(), coin),
                  Math.subtractExact(ir.deltaTreasury(), coin));
      return;
    }
    Map<com.zw3rk.bean.ledger.conway.Credential, Long> pot =
        new java.util.HashMap<>(mir.fromReserves() ? ir.fromReserves() : ir.fromTreasury());
    for (Map.Entry<com.zw3rk.bean.ledger.conway.Credential, Long> e :
        mir.rewardDeltas().entrySet()) {
      if (protocolMajor >= 5) {
        pot.merge(e.getKey(), e.getValue(), Math::addExact);
      } else {
        pot.put(e.getKey(), e.getValue());
      }
    }
    instantaneousRewards =
        mir.fromReserves()
            ? new InstantaneousRewards(
                pot, ir.fromTreasury(), ir.deltaReserves(), ir.deltaTreasury())
            : new InstantaneousRewards(
                ir.fromReserves(), pot, ir.deltaReserves(), ir.deltaTreasury());
  }

  /** The epoch's MIR, handed to the boundary's MIR rule and cleared (either outcome clears it). */
  InstantaneousRewards takeInstantaneousRewards() {
    InstantaneousRewards ir = instantaneousRewards;
    instantaneousRewards = InstantaneousRewards.EMPTY;
    return ir;
  }

  private LedgerAccountingPreConwayState(
      PreConwayUpdateState updateState,
      byte[] shelleyArray,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      EpochSchedule epochSchedule) {
    this.updateState = updateState;
    this.array = shelleyArray.clone();
    this.alonzoParams = Objects.requireNonNull(alonzoParams, "alonzoParams");
    this.conwayParams = Objects.requireNonNull(conwayParams, "conwayParams");
    this.epochSchedule = Objects.requireNonNull(epochSchedule, "epochSchedule");
    this.shapeOrdinal = Shape.SHELLEY.ordinal();
    this.observedOrdinal = Shape.SHELLEY.ordinal();
    this.redeemStash = Set.of();
    this.redeemReturned = false;
  }

  private LedgerAccountingPreConwayState(
      PreConwayUpdateState updateState,
      byte[] array,
      int shapeOrdinal,
      int observedOrdinal,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      EpochSchedule epochSchedule,
      Set<Transaction.Input> redeemStash,
      boolean redeemReturned) {
    this.redeemStash = redeemStash == null ? null : Set.copyOf(redeemStash);
    this.redeemReturned = redeemReturned;
    this.updateState = Objects.requireNonNull(updateState, "updateState");
    this.array = array.clone();
    this.shapeOrdinal = shapeOrdinal;
    this.observedOrdinal = observedOrdinal;
    this.alonzoParams = Objects.requireNonNull(alonzoParams, "alonzoParams");
    this.conwayParams = Objects.requireNonNull(conwayParams, "conwayParams");
    this.epochSchedule = Objects.requireNonNull(epochSchedule, "epochSchedule");
  }

  /** As the full seed, with no genesis redeem outputs (a genesis without AVVM entries). */
  static LedgerAccountingPreConwayState seed(
      byte[] shelleyArray,
      long securityParam,
      Ratio activeSlotCoeff,
      long updateQuorum,
      GenesisDelegations genesisDelegations,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      EpochSchedule epochSchedule) {
    return seed(
        shelleyArray,
        securityParam,
        activeSlotCoeff,
        updateQuorum,
        genesisDelegations,
        alonzoParams,
        conwayParams,
        epochSchedule,
        Set.of());
  }

  static LedgerAccountingPreConwayState seed(
      byte[] shelleyArray,
      long securityParam,
      Ratio activeSlotCoeff,
      long updateQuorum,
      GenesisDelegations genesisDelegations,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      EpochSchedule epochSchedule,
      Set<Transaction.Input> genesisRedeemOutputs) {
    PreConwayUpdateState state =
        PreConwayUpdateState.initial(
            securityParam, activeSlotCoeff, updateQuorum, genesisDelegations);
    LedgerAccountingPreConwayState seeded =
        new LedgerAccountingPreConwayState(
            state, shelleyArray, alonzoParams, conwayParams, epochSchedule);
    seeded.redeemStash = Set.copyOf(genesisRedeemOutputs);
    return seeded;
  }

  /**
   * Follow one Byron transaction's effect on the live redeem outputs: its spent inputs leave them
   * and its outputs {@code redeemOutputs} (those to a redeem address) join them. Only the
   * provider's Byron fold calls this; after the Byron-to-Shelley translation the set is the frozen
   * stash.
   */
  void followByronRedeemOutputs(
      List<Transaction.Input> spent, List<Transaction.Input> redeemOutputs) {
    if (redeemStash == null || redeemReturned) {
      return;
    }
    boolean touches = !redeemOutputs.isEmpty();
    for (Transaction.Input input : spent) {
      if (redeemStash.contains(input)) {
        touches = true;
        break;
      }
    }
    if (!touches) {
      return;
    }
    java.util.HashSet<Transaction.Input> next = new java.util.HashSet<>(redeemStash);
    spent.forEach(next::remove);
    next.addAll(redeemOutputs);
    redeemStash = Set.copyOf(next);
  }

  /**
   * The Shelley-to-Allegra translation's half of {@code returnRedeemAddrsToReserves}: hand the
   * stash to the caller (who removes the outputs and credits their coin to the reserves) and mark
   * it returned. A second call returns nothing.
   *
   * @throws IllegalStateException when the stash is unknown (a format-3 checkpoint restored before
   *     the translation): the reserves would silently miss its coin
   */
  Set<Transaction.Input> takeRedeemStash() {
    if (redeemReturned) {
      return Set.of();
    }
    if (redeemStash == null) {
      throw new IllegalStateException(
          "the Shelley-to-Allegra translation returns the Byron redeem (AVVM) stash to the"
              + " reserves, but this state was restored from a checkpoint (pre-Conway format 3)"
              + " that does not hold it: fold again from genesis");
    }
    Set<Transaction.Input> stash = redeemStash;
    redeemStash = Set.of();
    redeemReturned = true;
    return stash;
  }

  /** The first slot of {@code epoch} under the network's epoch schedule. */
  long firstSlotOf(long epoch) {
    EpochSchedule e = epochSchedule;
    return epoch < e.transitionEpoch()
        ? Math.multiplyExact(epoch, e.beforeEpochSlots())
        : Math.addExact(
            e.transitionSlot(),
            Math.multiplyExact(epoch - e.transitionEpoch(), e.afterEpochSlots()));
  }

  /**
   * The decentralisation parameter {@code d} of the parameters in force, from the array's own
   * shape: index 12 of a Shelley, Allegra, Mary or Alonzo array; 0 from Babbage on, where {@code
   * ppDG} is {@code minBound} (cardano-ledger {@code a8202cd7f3} {@code Babbage/PParams.hs}, {@code
   * Conway/PParams.hs:857}).
   */
  Ratio decentralisation() {
    Shape shape = SHAPES[shapeOrdinal];
    // The array follows the blocks' era one translation per boundary; a fold that has already seen
    // a Babbage-or-later block is in an era without d even while its array still lags behind.
    if (shape == Shape.BABBAGE
        || shape == Shape.CONWAY
        || observedOrdinal >= Shape.BABBAGE.ordinal()) {
      return Ratio.ZERO;
    }
    CborReader reader = new CborReader(MemorySegment.ofArray(array));
    reader.readArrayHeader();
    for (int i = 0; i < 12; i++) {
      reader.skipValue();
    }
    // A UnitInterval: #6.30([numerator, denominator]).
    long tag = reader.readTag();
    if (tag != 30) {
      throw new IllegalStateException("decentralisation parameter must carry tag 30, found " + tag);
    }
    requireArray(reader, 2, "decentralisation parameter");
    long numerator = reader.readUInt();
    long denominator = reader.readUInt();
    return Ratio.of(numerator, denominator);
  }

  /** The live redeem outputs or frozen stash; empty once returned; {@code null} when unknown. */
  Set<Transaction.Input> redeemStash() {
    return redeemStash;
  }

  void observeBlockEra(int protoMajor) {
    int ordinal = shapeOrdinalForMajor(protoMajor);
    if (ordinal > observedOrdinal) {
      observedOrdinal = ordinal;
    }
  }

  /**
   * The tick of a block at {@code blockSlot}: adopt every pending genesis delegation whose slot has
   * come ({@link PreConwayUpdateState#adoptGenesisDelegations}). Run before the block's
   * transactions.
   */
  void adoptGenesisDelegations(long blockSlot) {
    if (arrayIsConway()) {
      return;
    }
    updateState = updateState.adoptGenesisDelegations(blockSlot);
  }

  /**
   * Fold the genesis-key delegation certificates of one transaction ({@link
   * PreConwayUpdateState#delegateGenesisKeys}).
   *
   * @throws IllegalArgumentException if a certificate is not one the chain's rules accept
   */
  void delegateGenesisKeys(
      List<GenesisDelegations.Certificate> certificates,
      GenesisDelegations.Witnesses witnesses,
      long blockSlot) {
    if (arrayIsConway() || certificates.isEmpty()) {
      return;
    }
    updateState = updateState.delegateGenesisKeys(certificates, witnesses, blockSlot);
  }

  /**
   * Accumulate the update of one transaction ({@link PreConwayUpdateState#collect}).
   *
   * @param witnesses the witnesses of the transaction that carries the update
   * @throws IllegalArgumentException if the update is not proposed by genesis keys whose delegates
   *     signed the transaction, or targets the wrong epoch
   */
  void collect(
      Update update, GenesisDelegations.Witnesses witnesses, long blockSlot, long currentEpoch) {
    if (arrayIsConway() || update.isEmpty()) {
      return;
    }
    long firstSlotNextEpoch = epochSchedule.firstSlot(Math.addExact(currentEpoch, 1L));
    updateState =
        updateState.collect(update, witnesses, blockSlot, currentEpoch, firstSlotNextEpoch);
  }

  record BoundaryResult(boolean winnerApplied, boolean hardForkApplied, boolean conwayReached) {
    boolean changed() {
      return winnerApplied || hardForkApplied;
    }
  }

  /**
   * Apply the next UPEC boundary and at most one pending hard-fork translation.
   *
   * <p>{@code completedEpoch} is validated as the caller's non-negative boundary label. UPEC's
   * boundary transition itself is epoch-independent: proposal routing already captured the target
   * epoch during {@link #collect}, and sequencing boundary labels remains the accounting provider's
   * responsibility.
   */
  BoundaryResult atEpochBoundary(long completedEpoch) {
    if (completedEpoch < 0) {
      throw new IllegalArgumentException("completedEpoch must be non-negative: " + completedEpoch);
    }
    PreConwayUpdateState.BoundaryResult tally = updateState.atEpochBoundary();
    updateState = tally.next();

    boolean winnerApplied = false;
    if (!arrayIsConway() && tally.winner().isPresent()) {
      Map<Integer, byte[]> present = new LinkedHashMap<>();
      tally.winner().orElseThrow().fields().forEach((key, value) -> present.put(key, value.raw()));
      PreConwayUpdateResult applied = Enact.applyPreConwayUpdateInShape(array, present);
      byte[] updated = withShapeOnlySlots(applied.pparamsArray(), present);
      // CN182: Ppup.hs:236-243 (votedFuturePParams) adopts the voted parameters only when
      // maxTxSize + maxBHSize < maxBBSize on the PROPOSED values; otherwise nothing is adopted
      // (the proposals are cleared above either way).
      if (blockSizesConsistent(updated)) {
        array = updated;
        winnerApplied = true;
      }
    }

    boolean hardForkApplied = false;
    if (!arrayIsConway() && observedOrdinal > shapeOrdinal) {
      array = translateOneEra();
      shapeOrdinal++;
      hardForkApplied = true;
    }
    return new BoundaryResult(winnerApplied, hardForkApplied, arrayIsConway());
  }

  /**
   * Whether {@code maxTxSize + maxBHSize < maxBBSize} holds in a pre-Conway parameter array (array
   * indices 2 {@code maxBBSize}, 3 {@code maxTxSize}, 4 {@code maxBHSize}, common to every
   * pre-Conway shape), the guard of {@code votedFuturePParams} ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:236-243}). Summed as {@code
   * BigInteger}s like the reference's {@code toInteger}, as the values are unsigned 64-bit.
   */
  static boolean blockSizesConsistent(byte[] pparamsArray) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsArray));
    r.readArrayHeader();
    r.readUInt(); // minFeeA
    r.readUInt(); // minFeeB
    java.math.BigInteger bb = unsignedBig(r.readUInt());
    java.math.BigInteger tx = unsignedBig(r.readUInt());
    java.math.BigInteger bh = unsignedBig(r.readUInt());
    return tx.add(bh).compareTo(bb) < 0;
  }

  private static java.math.BigInteger unsignedBig(long value) {
    return new java.math.BigInteger(Long.toUnsignedString(value));
  }

  /**
   * The update keys {@code Enact.applyPreConwayUpdateInShape} leaves out of the array, written to
   * their slots: {@code d} (key 12, slot 12) and {@code extraEntropy} (key 13, slot 13) of a
   * Shelley, Allegra, Mary or Alonzo array, and {@code minUTxOValue} (key 15, slot 16) of a
   * Shelley-shape array. They are parameters of those eras (cardano-ledger {@code a8202cd7f3}
   * {@code Shelley/PParams.hs}, {@code Alonzo/PParams.hs}, the {@code EncCBOR} field order), and
   * {@code d} decides the reward update and the overlay schedule: without it the fold kept the
   * genesis {@code d = 1} for ever.
   */
  private byte[] withShapeOnlySlots(byte[] updated, Map<Integer, byte[]> present) {
    Shape shape = SHAPES[shapeOrdinal];
    if (shape == Shape.BABBAGE || shape == Shape.CONWAY) {
      return updated;
    }
    Map<Integer, byte[]> slots = new LinkedHashMap<>();
    if (present.containsKey(12)) {
      slots.put(12, present.get(12));
    }
    if (present.containsKey(13)) {
      slots.put(13, present.get(13));
    }
    if (shape != Shape.ALONZO && present.containsKey(15)) {
      slots.put(16, present.get(15));
    }
    if (slots.isEmpty()) {
      return updated;
    }
    CborReader reader = new CborReader(MemorySegment.ofArray(updated));
    long count = requireArrayNonNegative(reader, "pre-Conway parameter array");
    CborWriter writer = new CborWriter(updated.length + 16).writeArrayHeader(count);
    for (int index = 0; index < count; index++) {
      byte[] item = CborSegments.bytes(reader.readRawItem());
      writer.writeEncoded(slots.getOrDefault(index, item));
    }
    requireConsumed(reader);
    return writer.toByteArray();
  }

  byte[] currentArray() {
    return array.clone();
  }

  boolean arrayIsConway() {
    return shapeOrdinal >= Shape.CONWAY.ordinal();
  }

  record Snapshot(
      PreConwayUpdateState updateState,
      byte[] array,
      int shapeOrdinal,
      int observedOrdinal,
      Set<Transaction.Input> redeemStash,
      boolean redeemReturned,
      InstantaneousRewards instantaneousRewards) {}

  Snapshot snapshot() {
    return new Snapshot(
        updateState,
        array,
        shapeOrdinal,
        observedOrdinal,
        redeemStash,
        redeemReturned,
        instantaneousRewards);
  }

  void restore(Snapshot snapshot) {
    this.updateState = snapshot.updateState();
    this.array = snapshot.array();
    this.shapeOrdinal = snapshot.shapeOrdinal();
    this.observedOrdinal = snapshot.observedOrdinal();
    this.redeemStash = snapshot.redeemStash();
    this.redeemReturned = snapshot.redeemReturned();
    this.instantaneousRewards = snapshot.instantaneousRewards();
  }

  /**
   * Encode the complete fold state as canonical, self-describing CBOR.
   *
   * <p>Proposal maps are sorted by genesis-key text; verbatim parameter-update maps remain opaque
   * byte strings, so every vote keeps the bytes it was cast in. The tally counts the votes by their
   * decoded value and picks the winning bytes by rule ({@link PreConwayUpdateState#tally}), so a
   * restored state tallies and enacts as the state it was written from. The genesis delegations
   * follow the proposals: the current ones as a map from the genesis-key hash to {@code [delegate
   * key hash, VRF key hash]}, the pending ones as a list of {@code [slot, genesis-key hash,
   * delegate key hash, VRF key hash]} in the order of slot and then genesis key, so a restored
   * state judges an update as the state it was written from.
   */
  byte[] encode() {
    validateState(array, shapeOrdinal, observedOrdinal);
    CborWriter writer = new CborWriter();
    writer.writeArrayHeader(TOP_ARITY).writeText(MAGIC).writeUInt(FORMAT_VERSION);
    writeUpdateState(writer, updateState);
    writer.writeBytes(array);
    writer.writeUInt(shapeOrdinal);
    writer.writeUInt(observedOrdinal);
    writeAlonzoParams(writer, alonzoParams);
    writeConwayParams(writer, conwayParams);
    writeEpochSchedule(writer, epochSchedule);
    writeRedeemStash(writer, redeemStash);
    writer.writeBool(redeemReturned);
    writeInstantaneousRewards(writer, instantaneousRewards);
    return writer.toByteArray();
  }

  /** The stash as a list of {@code [txId, index]} in input order, or {@code null} when unknown. */
  private static void writeRedeemStash(CborWriter writer, Set<Transaction.Input> stash) {
    if (stash == null) {
      writer.writeNull();
      return;
    }
    List<Transaction.Input> ordered = new ArrayList<>(stash);
    ordered.sort(null);
    writer.writeArrayHeader(ordered.size());
    for (Transaction.Input input : ordered) {
      writer.writeArrayHeader(2).writeBytes(input.txId()).writeUInt(input.index());
    }
  }

  private static void writeInstantaneousRewards(CborWriter writer, InstantaneousRewards ir) {
    writer.writeArrayHeader(4);
    writeCredentialCoins(writer, ir.fromReserves());
    writeCredentialCoins(writer, ir.fromTreasury());
    writeSigned(writer, ir.deltaReserves());
    writeSigned(writer, ir.deltaTreasury());
  }

  private static void writeSigned(CborWriter writer, long value) {
    writer.writeInt(value);
  }

  private static long readSigned(CborReader reader) {
    return reader.readInt();
  }

  private static void writeCredentialCoins(
      CborWriter writer, Map<com.zw3rk.bean.ledger.conway.Credential, Long> coins) {
    List<Map.Entry<com.zw3rk.bean.ledger.conway.Credential, Long>> entries =
        new ArrayList<>(coins.entrySet());
    entries.sort(
        (a, b) -> {
          int c = Boolean.compare(a.getKey().isScript(), b.getKey().isScript());
          return c != 0 ? c : Arrays.compareUnsigned(a.getKey().hash(), b.getKey().hash());
        });
    writer.writeArrayHeader(entries.size());
    for (Map.Entry<com.zw3rk.bean.ledger.conway.Credential, Long> e : entries) {
      writer.writeArrayHeader(3).writeBool(e.getKey().isScript()).writeBytes(e.getKey().hash());
      writeSigned(writer, e.getValue());
    }
  }

  private static Map<com.zw3rk.bean.ledger.conway.Credential, Long> readCredentialCoins(
      CborReader reader) {
    long count = requireArrayNonNegative(reader, "instantaneous rewards");
    Map<com.zw3rk.bean.ledger.conway.Credential, Long> out = new LinkedHashMap<>();
    for (long i = 0; i < count; i++) {
      requireArray(reader, 3, "instantaneous reward entry");
      boolean script = reader.readBool();
      byte[] hash = readBytes(reader);
      com.zw3rk.bean.ledger.conway.Credential c =
          script
              ? com.zw3rk.bean.ledger.conway.Credential.scriptHash(hash)
              : com.zw3rk.bean.ledger.conway.Credential.keyHash(hash);
      if (out.put(c, readSigned(reader)) != null) {
        throw new IllegalStateException("duplicate instantaneous reward credential");
      }
    }
    return out;
  }

  private static InstantaneousRewards readInstantaneousRewards(CborReader reader) {
    requireArray(reader, 4, "instantaneous rewards");
    return new InstantaneousRewards(
        readCredentialCoins(reader),
        readCredentialCoins(reader),
        readSigned(reader),
        readSigned(reader));
  }

  private static Set<Transaction.Input> readRedeemStash(CborReader reader) {
    if (reader.peekMajorType() == 7) {
      reader.readNull();
      return null;
    }
    long count = requireArrayNonNegative(reader, "redeem stash");
    java.util.HashSet<Transaction.Input> stash = new java.util.HashSet<>();
    for (long i = 0; i < count; i++) {
      requireArray(reader, 2, "redeem stash entry");
      Transaction.Input input =
          new Transaction.Input(readBytes(reader), requireNonNegative(reader.readUInt(), "index"));
      if (!stash.add(input)) {
        throw new IllegalStateException("duplicate redeem stash entry " + input);
      }
    }
    return Set.copyOf(stash);
  }

  /**
   * Decode a complete fold state, rejecting wrong magic/version/arity, malformed state,
   * non-canonical outer CBOR, and trailing data.
   */
  static LedgerAccountingPreConwayState decode(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    long arity = requireArrayNonNegative(reader, "pre-Conway accounting state");
    String magic = reader.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported pre-Conway accounting state magic: " + magic);
    }
    long version = reader.readUInt();
    if (version == FORMAT_WITHOUT_GENESIS_DELEGATIONS) {
      throw new IllegalStateException(
          "pre-Conway accounting state version "
              + version
              + " holds no genesis delegations and cannot judge a protocol-parameter update;"
              + " refusing it: fold again from genesis");
    }
    if (version != FORMAT_VERSION && version != FORMAT_WITHOUT_REDEEM_STASH) {
      throw new IllegalStateException(
          "unsupported pre-Conway accounting state version: " + version);
    }
    long expectedArity = version == FORMAT_VERSION ? TOP_ARITY : TOP_ARITY_WITHOUT_REDEEM_STASH;
    if (arity != expectedArity) {
      throw new IllegalStateException(
          "pre-Conway accounting state expected " + expectedArity + " entries but found " + arity);
    }

    PreConwayUpdateState updateState = readUpdateState(reader);
    byte[] array = readBytes(reader);
    int shapeOrdinal = Math.toIntExact(reader.readUInt());
    int observedOrdinal = Math.toIntExact(reader.readUInt());
    AlonzoGenesisParams alonzoParams = readAlonzoParams(reader);
    ConwayGenesisParams conwayParams = readConwayParams(reader);
    EpochSchedule epochSchedule = readEpochSchedule(reader);
    Set<Transaction.Input> redeemStash = null;
    boolean redeemReturned = false;
    InstantaneousRewards instantaneousRewards = InstantaneousRewards.EMPTY;
    if (version == FORMAT_VERSION) {
      redeemStash = readRedeemStash(reader);
      redeemReturned = reader.readBool();
      if (redeemReturned && (redeemStash == null || !redeemStash.isEmpty())) {
        throw new IllegalStateException("a returned redeem stash must be empty");
      }
      instantaneousRewards = readInstantaneousRewards(reader);
    } else if (shapeOrdinal > Shape.SHELLEY.ordinal()) {
      // Format 3 past the Shelley-to-Allegra translation: the stash has been returned.
      redeemStash = Set.of();
      redeemReturned = true;
    }
    requireConsumed(reader);
    validateState(array, shapeOrdinal, observedOrdinal);

    LedgerAccountingPreConwayState decoded =
        new LedgerAccountingPreConwayState(
            updateState,
            array,
            shapeOrdinal,
            observedOrdinal,
            alonzoParams,
            conwayParams,
            epochSchedule,
            redeemStash,
            redeemReturned);
    decoded.instantaneousRewards = instantaneousRewards;
    // Canonical: a format-4 state re-encodes to its own bytes; a format-3 one is accepted as the
    // older layout (its re-encoding is format 4).
    if (version == FORMAT_VERSION && !Arrays.equals(bytes, decoded.encode())) {
      throw new IllegalStateException("non-canonical pre-Conway accounting state CBOR");
    }
    return decoded;
  }

  private static void writeUpdateState(CborWriter writer, PreConwayUpdateState state) {
    writer.writeArrayHeader(6).writeUInt(state.stabilityWindow()).writeUInt(state.updateQuorum());
    writeProposalMap(writer, state.proposals());
    writeProposalMap(writer, state.futureProposals());
    GenesisDelegations delegations = state.genesisDelegations();
    writer.writeMapHeader(delegations.current().size());
    delegations
        .current()
        .forEach(
            (genesisKey, delegate) -> {
              writer.writeBytes(HEX.parseHex(genesisKey)).writeArrayHeader(2);
              writeDelegate(writer, delegate);
            });
    writer.writeArrayHeader(delegations.pending().size());
    for (GenesisDelegations.Pending pending : delegations.pending()) {
      writer
          .writeArrayHeader(4)
          .writeUInt(pending.slot())
          .writeBytes(HEX.parseHex(pending.genesisKey()));
      writeDelegate(writer, pending.delegate());
    }
  }

  private static void writeDelegate(CborWriter writer, GenesisDelegations.Delegate delegate) {
    writer
        .writeBytes(HEX.parseHex(delegate.keyHash()))
        .writeBytes(HEX.parseHex(delegate.vrfHash()));
  }

  private static GenesisDelegations.Delegate readDelegate(CborReader reader) {
    return new GenesisDelegations.Delegate(
        HEX.formatHex(readBytes(reader)), HEX.formatHex(readBytes(reader)));
  }

  private static GenesisDelegations readGenesisDelegations(CborReader reader) {
    try {
      long count = requireMap(reader, "genesis delegation map");
      Map<String, GenesisDelegations.Delegate> current = new LinkedHashMap<>();
      for (long index = 0; index < count; index++) {
        String genesisKey = HEX.formatHex(readBytes(reader));
        requireArray(reader, 2, "genesis delegate");
        if (current.put(genesisKey, readDelegate(reader)) != null) {
          throw new IllegalStateException("duplicate genesis key: " + genesisKey);
        }
      }
      long pendingCount = requireArrayNonNegative(reader, "pending genesis delegations");
      List<GenesisDelegations.Pending> pending = new ArrayList<>();
      for (long index = 0; index < pendingCount; index++) {
        requireArray(reader, 4, "pending genesis delegation");
        long slot = requireNonNegative(reader.readUInt(), "pending genesis delegation slot");
        String genesisKey = HEX.formatHex(readBytes(reader));
        pending.add(new GenesisDelegations.Pending(slot, genesisKey, readDelegate(reader)));
      }
      return GenesisDelegations.restore(current, pending);
    } catch (IllegalArgumentException malformed) {
      throw new IllegalStateException(
          "malformed genesis delegations in pre-Conway accounting state", malformed);
    }
  }

  private static void writeProposalMap(CborWriter writer, Map<String, ParamsUpdate> proposals) {
    List<String> keys = new ArrayList<>(proposals.keySet());
    keys.sort((left, right) -> Arrays.compareUnsigned(encodedTextKey(left), encodedTextKey(right)));
    writer.writeMapHeader(keys.size());
    for (String key : keys) {
      writer.writeText(key).writeBytes(proposals.get(key).rawBytes());
    }
  }

  private static byte[] encodedTextKey(String key) {
    return new CborWriter().writeText(key).toByteArray();
  }

  private static PreConwayUpdateState readUpdateState(CborReader reader) {
    requireArray(reader, 6, "pre-Conway update state");
    long stabilityWindow = requirePositive(reader.readUInt(), "stabilityWindow");
    long updateQuorum = requirePositive(reader.readUInt(), "updateQuorum");
    Map<String, ParamsUpdate> proposals = readProposalMap(reader);
    Map<String, ParamsUpdate> futureProposals = readProposalMap(reader);
    GenesisDelegations genesisDelegations = readGenesisDelegations(reader);
    return PreConwayUpdateState.restore(
        stabilityWindow, updateQuorum, proposals, futureProposals, genesisDelegations);
  }

  private static Map<String, ParamsUpdate> readProposalMap(CborReader reader) {
    long count = requireMap(reader, "pre-Conway proposal map");
    Map<String, ParamsUpdate> proposals = new LinkedHashMap<>();
    for (long index = 0; index < count; index++) {
      String key = reader.readTextString();
      byte[] rawUpdate = readBytes(reader);
      validateSingleMap(rawUpdate, "protocol parameter update");
      ParamsUpdate previous = proposals.put(key, UpdateProposals.decodeParamsUpdate(rawUpdate));
      if (previous != null) {
        throw new IllegalStateException("duplicate pre-Conway proposal key: " + key);
      }
    }
    return proposals;
  }

  private static void writeAlonzoParams(CborWriter writer, AlonzoGenesisParams params) {
    writer.writeArrayHeader(11).writeUInt(params.coinsPerUtxoWord());
    writer.writeBytes(params.costModelsCbor());
    writeRatio(writer, params.priceMem());
    writeRatio(writer, params.priceSteps());
    writer
        .writeUInt(params.maxTxExUnitsMem())
        .writeUInt(params.maxTxExUnitsSteps())
        .writeUInt(params.maxBlockExUnitsMem())
        .writeUInt(params.maxBlockExUnitsSteps())
        .writeUInt(params.maxValueSize())
        .writeUInt(params.collateralPercentage())
        .writeUInt(params.maxCollateralInputs());
  }

  /**
   * The Alonzo genesis parameters of a checkpoint. A21: the four execution-unit limits are 64-bit
   * unsigned words ({@code ExUnits}, a {@code Natural} within {@code maxBound @Word64}: {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:120-130} at {@code a8202cd7f3};
   * {@code :115-125} at {@code cardano-ledger-conway-1.22.1.0}), so every unsigned integer the
   * encoder wrote is read back as its bit pattern; one at or above {@code 2^63} is not refused as
   * negative.
   */
  private static AlonzoGenesisParams readAlonzoParams(CborReader reader) {
    requireArray(reader, 11, "Alonzo genesis parameters");
    long coinsPerUtxoWord = requireNonNegative(reader.readUInt(), "coinsPerUtxoWord");
    byte[] costModels = readBytes(reader);
    validateSingleMap(costModels, "Alonzo cost models");
    Ratio priceMem = readRatio(reader);
    Ratio priceSteps = readRatio(reader);
    return new AlonzoGenesisParams(
        coinsPerUtxoWord,
        costModels,
        priceMem,
        priceSteps,
        reader.readUInt(),
        reader.readUInt(),
        reader.readUInt(),
        reader.readUInt(),
        requireNonNegative(reader.readUInt(), "maxValueSize"),
        requireNonNegative(reader.readUInt(), "collateralPercentage"),
        requireNonNegative(reader.readUInt(), "maxCollateralInputs"));
  }

  private static void writeConwayParams(CborWriter writer, ConwayGenesisParams params) {
    writer.writeArrayHeader(8);
    writeRatios(writer, params.poolVotingThresholds());
    writeRatios(writer, params.dRepVotingThresholds());
    writer
        .writeUInt(params.committeeMinSize())
        .writeUInt(params.committeeMaxTermLength())
        .writeUInt(params.govActionLifetime())
        .writeUInt(params.govActionDeposit())
        .writeUInt(params.dRepDeposit())
        .writeUInt(params.dRepActivity());
  }

  private static ConwayGenesisParams readConwayParams(CborReader reader) {
    requireArray(reader, 8, "Conway genesis parameters");
    List<Ratio> poolVotingThresholds = readRatios(reader, "pool voting thresholds");
    List<Ratio> dRepVotingThresholds = readRatios(reader, "DRep voting thresholds");
    return new ConwayGenesisParams(
        poolVotingThresholds,
        dRepVotingThresholds,
        requireNonNegative(reader.readUInt(), "committeeMinSize"),
        requireNonNegative(reader.readUInt(), "committeeMaxTermLength"),
        requireNonNegative(reader.readUInt(), "govActionLifetime"),
        requireNonNegative(reader.readUInt(), "govActionDeposit"),
        requireNonNegative(reader.readUInt(), "dRepDeposit"),
        requireNonNegative(reader.readUInt(), "dRepActivity"));
  }

  private static void writeRatios(CborWriter writer, List<Ratio> ratios) {
    writer.writeArrayHeader(ratios.size());
    for (Ratio ratio : ratios) {
      writeRatio(writer, ratio);
    }
  }

  private static List<Ratio> readRatios(CborReader reader, String what) {
    long count = requireArrayNonNegative(reader, what);
    // ZD136: never size a list from the wire count.
    List<Ratio> ratios = new ArrayList<>((int) Math.min(count, 65_536L));
    for (long index = 0; index < count; index++) {
      ratios.add(readRatio(reader));
    }
    return List.copyOf(ratios);
  }

  private static void writeRatio(CborWriter writer, Ratio ratio) {
    writer
        .writeArrayHeader(2)
        .writeBytes(ratio.numerator().toByteArray())
        .writeBytes(ratio.denominator().toByteArray());
  }

  private static Ratio readRatio(CborReader reader) {
    requireArray(reader, 2, "ratio");
    return new Ratio(new BigInteger(readBytes(reader)), new BigInteger(readBytes(reader)));
  }

  private static void writeEpochSchedule(CborWriter writer, EpochSchedule schedule) {
    writer
        .writeArrayHeader(4)
        .writeUInt(schedule.transitionEpoch())
        .writeUInt(schedule.transitionSlot())
        .writeUInt(schedule.beforeEpochSlots())
        .writeUInt(schedule.afterEpochSlots());
  }

  private static EpochSchedule readEpochSchedule(CborReader reader) {
    requireArray(reader, 4, "epoch schedule");
    return new EpochSchedule(
        requireNonNegative(reader.readUInt(), "transitionEpoch"),
        requireNonNegative(reader.readUInt(), "transitionSlot"),
        requirePositive(reader.readUInt(), "beforeEpochSlots"),
        requirePositive(reader.readUInt(), "afterEpochSlots"));
  }

  private static byte[] readBytes(CborReader reader) {
    return CborSegments.bytes(reader.readByteString());
  }

  private static long requirePositive(long value, String what) {
    if (value <= 0) {
      throw new IllegalStateException(what + " must be positive: " + value);
    }
    return value;
  }

  private static long requireNonNegative(long value, String what) {
    if (value < 0) {
      throw new IllegalStateException(what + " must be non-negative: " + value);
    }
    return value;
  }

  private static long requireArray(CborReader reader, long expected, String what) {
    long count = reader.readArrayHeader();
    if (count != expected) {
      throw new IllegalStateException(
          what + " expected " + expected + " entries but found " + count);
    }
    return count;
  }

  private static long requireArrayNonNegative(CborReader reader, String what) {
    long count = reader.readArrayHeader();
    if (count < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    return count;
  }

  private static long requireMap(CborReader reader, String what) {
    long count = reader.readMapHeader();
    if (count < 0) {
      throw new IllegalStateException(what + " must be definite-length");
    }
    return count;
  }

  private static void requireConsumed(CborReader reader) {
    if (reader.hasRemaining()) {
      throw new IllegalStateException("trailing data after pre-Conway accounting state");
    }
  }

  private static void validateSingleMap(byte[] bytes, String what) {
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    if (reader.peekMajorType() != 5) {
      throw new IllegalStateException(what + " must be a CBOR map");
    }
    reader.skipValue();
    if (reader.hasRemaining()) {
      throw new IllegalStateException("trailing data after " + what);
    }
  }

  private static void validateState(byte[] array, int shapeOrdinal, int observedOrdinal) {
    if (shapeOrdinal < 0 || shapeOrdinal >= SHAPES.length) {
      throw new IllegalStateException("invalid pre-Conway shape ordinal: " + shapeOrdinal);
    }
    if (observedOrdinal < shapeOrdinal || observedOrdinal >= SHAPES.length) {
      throw new IllegalStateException(
          "invalid observed pre-Conway shape ordinal: " + observedOrdinal);
    }
    int expectedSlots =
        switch (SHAPES[shapeOrdinal]) {
          case SHELLEY, ALLEGRA, MARY -> 18;
          case ALONZO -> 25;
          case BABBAGE -> 23;
          case CONWAY -> 30;
        };
    CborReader reader = new CborReader(MemorySegment.ofArray(array));
    requireArray(reader, expectedSlots, "current pre-Conway parameter array");
    for (int index = 0; index < expectedSlots; index++) {
      reader.skipValue();
    }
    requireConsumed(reader);
  }

  private byte[] translateOneEra() {
    Shape from = SHAPES[shapeOrdinal];
    return switch (from) {
      case SHELLEY -> HardForkPParams.shelleyToAllegra(array);
      case ALLEGRA -> HardForkPParams.allegraToMary(array);
      case MARY -> HardForkPParams.maryToAlonzo(array, alonzoParams);
      case ALONZO -> HardForkPParams.alonzoToBabbage(array);
      case BABBAGE -> HardForkPParams.babbageToConway(array, conwayParams);
      case CONWAY -> array;
    };
  }

  private static int shapeOrdinalForMajor(int protoMajor) {
    int best = -1;
    for (int index = 0; index < SHAPES.length; index++) {
      if (protoMajor >= SHAPES[index].floorMajor) {
        best = index;
      }
    }
    return best;
  }
}
