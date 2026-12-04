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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The eight protocol parameters rc-2026w41 adds to the Dijkstra era: update keys 49-56, entries
 * 46-53 of the served {@code PParams} array (cardano-ledger {@code
 * 505fa72260632fca6df33e18e18719730bf9a460}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:272-299, :741-795, :1008-1121}). No
 * ledger rule reads them at that revision; a node keeps them, enacts updates to them and serves
 * them.
 *
 * <p><b>Initial values.</b> At the Conway to Dijkstra translation the parameters are {@code
 * upgradePParams dgUpgradePParams} ({@code Translation.hs:87-88}): {@code upgradeDijkstraPParams}
 * takes each of the eight from {@code dijkstra-genesis.json} as it is ({@code PParams.hs:593-599,
 * :657-664}). {@link #arrayEntries} writes them as the array does, each by its {@code EncCBOR}
 * ({@code Core/PParams.hs:204-209}), and {@link #appendTo} widens a w36 Dijkstra array (46 entries)
 * to the rc-2026w41 one (54). The pin {@code a8202cd7f3} and the relays' {@code
 * cardano-ledger-conway-1.22.1.0} have none of these parameters. A successful W42 arm may store the
 * genesis tails with {@link #installInitialEntries}. They are not spliced into the served array: a
 * 46-entry array stays 46 entries.
 */
public final class DijkstraW41Parameters {

  private static final AtomicReference<List<byte[]>> INITIAL_ENTRIES = new AtomicReference<>();

  private DijkstraW41Parameters() {}

  /** Store the eight genesis tails (entries 46–53). Does not replace the served parameter array. */
  public static void installInitialEntries(Values values) {
    INITIAL_ENTRIES.set(List.copyOf(arrayEntries(Objects.requireNonNull(values, "values"))));
  }

  /** The entries {@link #installInitialEntries} stored, or an empty list when none are stored. */
  public static List<byte[]> initialEntries() {
    List<byte[]> held = INITIAL_ENTRIES.get();
    return held == null ? List.of() : held;
  }

  /** Drop the stored tails. Tests call this through {@link LeiosPrototype#resetForTesting}. */
  public static void clearInitialEntries() {
    INITIAL_ENTRIES.set(null);
  }

  /** The first update key rc-2026w41 adds ({@code perasMinCandidateBlockAge}). */
  public static final int FIRST_UPDATE_KEY = 49;

  /** The last update key rc-2026w41 adds ({@code refInputsCostPerDatumByte}). */
  public static final int LAST_UPDATE_KEY = 56;

  /** The entries of a w36 Dijkstra array ({@code d93c6546} {@code PParams.hs:612-659}). */
  public static final int W36_ARRAY_LENGTH = 46;

  /** The entries of an rc-2026w41 Dijkstra array ({@code PParams.hs:741-795}). */
  public static final int W41_ARRAY_LENGTH = W36_ARRAY_LENGTH + 8;

  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /** {@code positiveIntervalEpsilon = 1 % 10^19} ({@code BaseTypes.hs:209-210, :505-510}). */
  private static final BigInteger POSITIVE_EPSILON_DENOMINATOR = BigInteger.TEN.pow(19);

  private static final int RATIONAL_TAG = 30;

  /**
   * The eight values, in their ledger types ({@code UpgradeDijkstraPParams}, {@code
   * PParams.hs:427-434}); each is checked against its type here.
   *
   * @param perasMinCandidateBlockAge {@code SlotInterval}, a {@code Word32} (cardano-base {@code
   *     c1e1ed8d} {@code cardano-slotting/src/Cardano/Slotting/Slot.hs:56-57})
   * @param perasHealingFactor {@code PositiveInterval}: {@code [1 % 10^19, maxBound Word64]}, terms
   *     within {@code Word64}
   * @param perasCertBoost {@code Word16}
   * @param perasTargetCommitteeSize {@code Word16}
   * @param perasBootstrapRound {@code StrictMaybe Word32}; empty for {@code SNothing}
   * @param perasQuorumThresholdSafetyMargin {@code UnitInterval}: {@code [0, 1]}
   * @param refInputsCostPerMultiAssetByte {@code Coin}, non-negative: the W49 name of the entry
   *     (cardano-ledger <a
   *     href="https://github.com/IntersectMBO/cardano-ledger/pull/6263">#6263</a> renamed the W42
   *     {@code refInputsCostPerMultiAssetPolicy}). Same position, same type, new pricing basis
   * @param refInputsCostPerDatumByte {@code CoinPerByte}, a {@code Word64}
   */
  public record Values(
      long perasMinCandidateBlockAge,
      Ratio perasHealingFactor,
      int perasCertBoost,
      int perasTargetCommitteeSize,
      OptionalLong perasBootstrapRound,
      Ratio perasQuorumThresholdSafetyMargin,
      long refInputsCostPerMultiAssetByte,
      long refInputsCostPerDatumByte) {

    /** Refuses a value outside its ledger type. */
    public Values {
      word(perasMinCandidateBlockAge, 32, "perasMinCandidateBlockAge");
      ratio(perasHealingFactor, "perasHealingFactor");
      if (perasHealingFactor
              .numerator()
              .multiply(POSITIVE_EPSILON_DENOMINATOR)
              .compareTo(perasHealingFactor.denominator())
          < 0) {
        throw new IllegalArgumentException(
            "perasHealingFactor is a PositiveInterval, at least 1/10^19: " + perasHealingFactor);
      }
      word(perasCertBoost, 16, "perasCertBoost");
      word(perasTargetCommitteeSize, 16, "perasTargetCommitteeSize");
      Objects.requireNonNull(perasBootstrapRound, "perasBootstrapRound");
      if (perasBootstrapRound.isPresent()) {
        word(perasBootstrapRound.getAsLong(), 32, "perasBootstrapRound");
      }
      ratio(perasQuorumThresholdSafetyMargin, "perasQuorumThresholdSafetyMargin");
      if (perasQuorumThresholdSafetyMargin
              .numerator()
              .compareTo(perasQuorumThresholdSafetyMargin.denominator())
          > 0) {
        throw new IllegalArgumentException(
            "perasQuorumThresholdSafetyMargin is a UnitInterval, at most 1: "
                + perasQuorumThresholdSafetyMargin);
      }
      word(refInputsCostPerMultiAssetByte, 64, "refInputsCostPerMultiAssetByte");
      word(refInputsCostPerDatumByte, 64, "refInputsCostPerDatumByte");
    }

    private static void word(long value, int bits, String name) {
      if (value < 0 || (bits < 64 && value >= (1L << bits))) {
        throw new IllegalArgumentException(name + " is a Word" + bits + ": " + value);
      }
    }

    /** A bounded ratio: reduced ({@link Ratio}), non-negative, both terms within {@code Word64}. */
    private static void ratio(Ratio r, String name) {
      Objects.requireNonNull(r, name);
      if (r.numerator().signum() < 0
          || r.numerator().compareTo(WORD64_MAX) > 0
          || r.denominator().compareTo(WORD64_MAX) > 0) {
        throw new IllegalArgumentException(name + " is a bounded ratio of Word64 terms: " + r);
      }
    }
  }

  /**
   * {@code emptyDijkstraPParams}'s eight values ({@code PParams.hs:1249-1256}): {@code SlotInterval
   * 0}, {@code minBound} ({@code 1 % 10^19}), 0, 0, {@code SNothing}, {@code minBound} (0), 0, 0.
   */
  public static final Values EMPTY =
      new Values(
          0,
          new Ratio(BigInteger.ONE, POSITIVE_EPSILON_DENOMINATOR),
          0,
          0,
          OptionalLong.empty(),
          Ratio.ZERO,
          0,
          0);

  /**
   * The eight values as entries 46-53 of the array, in {@code eraPParams} order, each written by
   * its {@code EncCBOR}: an unsigned integer for {@code SlotInterval}, {@code Word16}, {@code Coin}
   * and {@code CoinPerByte}; tag 30 over the reduced terms for a bounded ratio ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:173-178}); {@code []} or {@code
   * [x]} for the {@code StrictMaybe} ({@code Encoding/Encoder.hs:331-334}).
   */
  public static List<byte[]> arrayEntries(Values values) {
    List<byte[]> out = new ArrayList<>(8);
    out.add(uint(values.perasMinCandidateBlockAge()));
    out.add(rational(values.perasHealingFactor()));
    out.add(uint(values.perasCertBoost()));
    out.add(uint(values.perasTargetCommitteeSize()));
    CborWriter round = new CborWriter();
    if (values.perasBootstrapRound().isPresent()) {
      round.writeArrayHeader(1).writeUInt(values.perasBootstrapRound().getAsLong());
    } else {
      round.writeArrayHeader(0);
    }
    out.add(round.toByteArray());
    out.add(rational(values.perasQuorumThresholdSafetyMargin()));
    out.add(uint(values.refInputsCostPerMultiAssetByte()));
    out.add(uint(values.refInputsCostPerDatumByte()));
    return out;
  }

  /**
   * The rc-2026w41 array: a w36 Dijkstra array's 46 entries, kept as held, then {@link
   * #arrayEntries} of {@code values}.
   *
   * @throws IllegalArgumentException when {@code w36Array} is not a definite array of 46 entries
   */
  public static byte[] appendTo(byte[] w36Array, Values values) {
    CborReader r = new CborReader(MemorySegment.ofArray(w36Array));
    if (r.peekMajorType() != 4) {
      throw new IllegalArgumentException("not a w36 Dijkstra parameter array: not an array");
    }
    long n = r.readArrayHeader();
    if (n != W36_ARRAY_LENGTH) {
      throw new IllegalArgumentException(
          "not a w36 Dijkstra parameter array: " + n + " entries, expected " + W36_ARRAY_LENGTH);
    }
    long body = r.position();
    for (int i = 0; i < W36_ARRAY_LENGTH; i++) {
      r.readRawItem();
    }
    if (r.hasRemaining()) {
      throw new IllegalArgumentException("not a w36 Dijkstra parameter array: trailing bytes");
    }
    CborWriter w = new CborWriter(w36Array.length + 64).writeArrayHeader(W41_ARRAY_LENGTH);
    w.writeEncoded(r.copyBytes(body, w36Array.length));
    for (byte[] entry : arrayEntries(values)) {
      w.writeEncoded(entry);
    }
    return w.toByteArray();
  }

  private static byte[] uint(long value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  private static byte[] rational(Ratio r) {
    return new CborWriter()
        .writeTag(RATIONAL_TAG)
        .writeArrayHeader(2)
        .writeInteger(r.numerator())
        .writeInteger(r.denominator())
        .toByteArray();
  }
}
