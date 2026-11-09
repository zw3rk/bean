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
 * <p><b>Checkpoint format 3.</b> Format 1 held no genesis delegations, so a state restored from it
 * could not judge an update; it is refused, and the fold starts again from genesis. No build wrote
 * a format 2.
 *
 * <p>The array remains in its current era shape throughout the walk: Shelley 18 slots, Alonzo 25,
 * Babbage 23, and Conway 30. Coins-per-UTxO remain in per-word units through Alonzo and undergo the
 * single division by eight in the Alonzo-to-Babbage translation.
 */
final class LedgerAccountingPreConwayState {

  private static final String MAGIC = "bean-accounting-pre-conway";
  private static final int FORMAT_VERSION = 3;

  /** The format without genesis delegations: refused by {@link #decode}. */
  private static final int FORMAT_WITHOUT_GENESIS_DELEGATIONS = 1;

  private static final int TOP_ARITY = 9;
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
  }

  private LedgerAccountingPreConwayState(
      PreConwayUpdateState updateState,
      byte[] array,
      int shapeOrdinal,
      int observedOrdinal,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      EpochSchedule epochSchedule) {
    this.updateState = Objects.requireNonNull(updateState, "updateState");
    this.array = array.clone();
    this.shapeOrdinal = shapeOrdinal;
    this.observedOrdinal = observedOrdinal;
    this.alonzoParams = Objects.requireNonNull(alonzoParams, "alonzoParams");
    this.conwayParams = Objects.requireNonNull(conwayParams, "conwayParams");
    this.epochSchedule = Objects.requireNonNull(epochSchedule, "epochSchedule");
  }

  static LedgerAccountingPreConwayState seed(
      byte[] shelleyArray,
      long securityParam,
      Ratio activeSlotCoeff,
      long updateQuorum,
      GenesisDelegations genesisDelegations,
      AlonzoGenesisParams alonzoParams,
      ConwayGenesisParams conwayParams,
      EpochSchedule epochSchedule) {
    PreConwayUpdateState state =
        PreConwayUpdateState.initial(
            securityParam, activeSlotCoeff, updateQuorum, genesisDelegations);
    return new LedgerAccountingPreConwayState(
        state, shelleyArray, alonzoParams, conwayParams, epochSchedule);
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
      array = applied.pparamsArray();
      winnerApplied = true;
    }

    boolean hardForkApplied = false;
    if (!arrayIsConway() && observedOrdinal > shapeOrdinal) {
      array = translateOneEra();
      shapeOrdinal++;
      hardForkApplied = true;
    }
    return new BoundaryResult(winnerApplied, hardForkApplied, arrayIsConway());
  }

  byte[] currentArray() {
    return array.clone();
  }

  boolean arrayIsConway() {
    return shapeOrdinal >= Shape.CONWAY.ordinal();
  }

  record Snapshot(
      PreConwayUpdateState updateState, byte[] array, int shapeOrdinal, int observedOrdinal) {}

  Snapshot snapshot() {
    return new Snapshot(updateState, array, shapeOrdinal, observedOrdinal);
  }

  void restore(Snapshot snapshot) {
    this.updateState = snapshot.updateState();
    this.array = snapshot.array();
    this.shapeOrdinal = snapshot.shapeOrdinal();
    this.observedOrdinal = snapshot.observedOrdinal();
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
    return writer.toByteArray();
  }

  /**
   * Decode a complete fold state, rejecting wrong magic/version/arity, malformed state,
   * non-canonical outer CBOR, and trailing data.
   */
  static LedgerAccountingPreConwayState decode(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    requireArray(reader, TOP_ARITY, "pre-Conway accounting state");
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
    if (version != FORMAT_VERSION) {
      throw new IllegalStateException(
          "unsupported pre-Conway accounting state version: " + version);
    }

    PreConwayUpdateState updateState = readUpdateState(reader);
    byte[] array = readBytes(reader);
    int shapeOrdinal = Math.toIntExact(reader.readUInt());
    int observedOrdinal = Math.toIntExact(reader.readUInt());
    AlonzoGenesisParams alonzoParams = readAlonzoParams(reader);
    ConwayGenesisParams conwayParams = readConwayParams(reader);
    EpochSchedule epochSchedule = readEpochSchedule(reader);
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
            epochSchedule);
    if (!Arrays.equals(bytes, decoded.encode())) {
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
