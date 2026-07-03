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
import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic, byte-exact translation of a <b>positional protocol-parameters CBOR array</b>
 * across each pre-Conway era hard fork — the from-genesis equivalent of the node's cross-era {@code
 * translatePParams} / {@code upgradePParams} (cardano-ledger), reproduced field-for-field on bean's
 * own array representation. The from-genesis accounting fold starts with a Shelley-shape pparams
 * array (built from {@code shelley-genesis}) and walks it forward Shelley → Allegra → Mary → Alonzo
 * → Babbage → Conway, applying each era's update proposals in between; these functions are the era
 * boundaries of that walk.
 *
 * <p><b>Positional array shapes, per era (verified against the cardano-ledger {@code EncCBOR
 * (…PParams Identity era)} instances).</b> Note {@code protocolVersion} is encoded as an inline
 * two-element <em>group</em> (major then minor as two adjacent list slots) in Shelley/Allegra/Mary,
 * Alonzo and Babbage ({@code encCBORGroup}), but as a nested {@code [major, minor]} array in a
 * single slot in Conway (the {@code CBORGroup ProtVer} deriving on the non-updatable {@code
 * cppProtocolVersion}). The Babbage→Conway translation therefore folds the two group slots into one
 * nested slot — a byte-shape change, not just an index shift.
 *
 * <pre>
 * Shelley/Allegra/Mary (18 slots):
 *   0 minFeeA 1 minFeeB 2 maxBBSize 3 maxTxSize 4 maxBHSize 5 keyDeposit 6 poolDeposit
 *   7 eMax 8 nOpt 9 a0 10 rho 11 tau 12 d 13 extraEntropy 14 pvMajor 15 pvMinor
 *   16 minUTxOValue 17 minPoolCost
 * Alonzo (25 slots):  drops minUTxOValue; adds 8 (coinsPerUTxOWord … maxCollateralInputs)
 *   0..11 (as Shelley) 12 d 13 extraEntropy 14 pvMajor 15 pvMinor 16 minPoolCost
 *   17 coinsPerUTxOWord 18 costModels 19 prices 20 maxTxExUnits 21 maxBlockExUnits
 *   22 maxValSize 23 collateralPercentage 24 maxCollateralInputs
 * Babbage (23 slots): drops d + extraEntropy; coinsPerUTxOByte = coinsPerUTxOWord `div` 8
 *   0..11 (as Shelley) 12 pvMajor 13 pvMinor 14 minPoolCost 15 coinsPerUTxOByte
 *   16 costModels 17 prices 18 maxTxExUnits 19 maxBlockExUnits 20 maxValSize
 *   21 collateralPercentage 22 maxCollateralInputs
 * Conway (30 slots):  protocolVersion group→nested; adds 8 governance fields
 *   0..11 (as Shelley) 12 protocolVersion=[major,minor] 13 minPoolCost 14 coinsPerUTxOByte
 *   15 costModels 16 prices 17 maxTxExUnits 18 maxBlockExUnits 19 maxValSize
 *   20 collateralPercentage 21 maxCollateralInputs 22 poolVotingThresholds
 *   23 dRepVotingThresholds 24 committeeMinSize 25 committeeMaxTermLength
 *   26 govActionLifetime 27 govActionDeposit 28 dRepDeposit 29 dRepActivity
 * </pre>
 *
 * <p><b>The coins-per-UTxO ÷8 invariant.</b> Alonzo introduces the parameter <em>per Haskell heap
 * word</em> ({@code coinsPerUTxOWord}, slot 17); Babbage renames it to <em>per byte</em> ({@code
 * coinsPerUTxOByte}, slot 15) with the value divided by 8 <b>rounding down</b> ({@code
 * coinsPerUTxOWordToCoinsPerUTxOByte}, the ledger-state path — <em>not</em> the non-dividing in-tx
 * variant). This class holds slot&nbsp;17/14 in <b>per-word</b> units from the Mary→Alonzo hard
 * fork until Babbage, so Alonzo-era update proposals (protocol_param_update key 17 = {@code
 * coinsPerUTxOWord}) overwrite it in the same per-word units, and the ÷8 happens <b>exactly
 * once</b>, at {@link #alonzoToBabbage}. Sanity: {@code 34482 / 8 = 4310}. Do <em>not</em> seed the
 * fold from an already-per-byte Conway array (e.g. {@code
 * GenesisAccounting.assembleConwayPParamsArray}, which pre-divides): running it through {@link
 * #alonzoToBabbage} would divide a second time.
 *
 * <p><b>{@code minFeeRefScriptCostPerByte} is out of scope here.</b> It is a <em>later</em> Conway
 * addition (protocol version 10, enacted via a {@code ParameterChange} — that path owns it), not
 * part of the Babbage→Conway hard fork. {@link #babbageToConway} produces the 30-slot Conway launch
 * array (indices 0–29); slot 30 is appended later by the governance-enactment path.
 *
 * <p><b>Genesis-parameter records.</b> The two hard forks that introduce new fields take the launch
 * defaults as {@link AlonzoGenesisParams} / {@link ConwayGenesisParams}. These mirror the ledger's
 * {@code UpgradeAlonzoPParams} / {@code UpgradeConwayPParams} (which the era-genesis files
 * <em>are</em>: {@code AlonzoGenesis == UpgradeAlonzoPParams}; Conway's {@code cgUpgradePParams}).
 * They are declared here rather than reusing {@code bean-index}'s {@code
 * GenesisAccounting.AlonzoParams}/{@code ConwayParams} for two hard reasons: (1) {@code bean-index}
 * depends on {@code ledger-conway}, so importing it here would be an illegal upward module edge
 * (rejected by {@code check-dependency-direction.sh}); and (2) that record already carries the
 * <em>divided</em> per-byte value, which would break the per-word-until-Babbage invariant above.
 * The from-genesis fold adapts its parsed genesis into these records.
 */
public final class HardForkPParams {

  private HardForkPParams() {}

  /**
   * A Haskell heap word is 8 bytes — the Babbage {@code coinsPerUTxOWord → coinsPerUTxOByte} ratio.
   */
  private static final long BYTES_PER_WORD = 8L;

  private static final int SHELLEY_SLOTS = 18;
  private static final int ALONZO_SLOTS = 25;
  private static final int BABBAGE_SLOTS = 23;
  private static final int CONWAY_SLOTS = 30;

  /**
   * The Alonzo launch defaults introduced at the Mary→Alonzo hard fork, sourced verbatim from
   * {@code alonzo-genesis.json} (which <em>is</em> the ledger's {@code UpgradeAlonzoPParams}).
   * {@code coinsPerUtxoWord} is the <b>undivided</b> per-word value ({@code lovelacePerUTxOWord});
   * the ÷8 to per-byte happens later, once, at {@link #alonzoToBabbage}. {@code costModelsCbor} is
   * the raw CBOR for the cost-models map slot — the from-genesis accounting path does no phase-2
   * evaluation, so it passes {@link #emptyCostModels()} (an empty map, matching {@code
   * GenesisAccounting.assembleConwayPParamsArray}); a caller that needs real cost models supplies
   * the genesis-encoded map.
   */
  public record AlonzoGenesisParams(
      long coinsPerUtxoWord,
      byte[] costModelsCbor,
      Ratio priceMem,
      Ratio priceSteps,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long maxBlockExUnitsMem,
      long maxBlockExUnitsSteps,
      long maxValueSize,
      long collateralPercentage,
      long maxCollateralInputs) {

    /** Validates and defensively copies the raw cost-models CBOR. */
    public AlonzoGenesisParams {
      if (coinsPerUtxoWord < 0) {
        throw new IllegalArgumentException("coinsPerUtxoWord must be non-negative");
      }
      costModelsCbor = costModelsCbor.clone();
    }

    /**
     * The raw cost-models CBOR slot. Returns a <b>defensive copy</b>, never the internal array, so
     * the record stays immutable.
     */
    @Override
    public byte[] costModelsCbor() {
      return costModelsCbor.clone();
    }
  }

  /**
   * The Conway launch defaults introduced at the Babbage→Conway hard fork, sourced verbatim from
   * {@code conway-genesis.json} ({@code cgUpgradePParams} — the ledger's {@code
   * UpgradeConwayPParams}): the two voting-threshold groups (as ordered lists of rationals,
   * positional order per the ledger {@code PoolVotingThresholds}/{@code DRepVotingThresholds}) and
   * the six scalar governance parameters. This is the exact set of 8 fields Conway adds; {@code
   * minFeeRefScriptCostPerByte} is <em>not</em> here (see the class note).
   */
  public record ConwayGenesisParams(
      List<Ratio> poolVotingThresholds,
      List<Ratio> dRepVotingThresholds,
      long committeeMinSize,
      long committeeMaxTermLength,
      long govActionLifetime,
      long govActionDeposit,
      long dRepDeposit,
      long dRepActivity) {

    /** Defensively copies the threshold lists into immutable lists. */
    public ConwayGenesisParams {
      poolVotingThresholds = List.copyOf(poolVotingThresholds);
      dRepVotingThresholds = List.copyOf(dRepVotingThresholds);
    }
  }

  /**
   * A fresh empty-map ({@code 0xA0}) cost-models CBOR slot — the from-genesis accounting default.
   */
  public static byte[] emptyCostModels() {
    return new byte[] {(byte) 0xA0};
  }

  // ---- The five era-boundary translations
  // ---------------------------------------------------------

  /**
   * Shelley→Allegra: <b>identity</b>. Allegra reuses {@code ShelleyPParams} unchanged
   * (cardano-ledger {@code Allegra/Translation.hs}: the {@code TranslateEra PParams} instance is
   * the default {@code coerce} — zero pparam changes). Returned as a distinct byte array so callers
   * may mutate freely.
   *
   * @throws IllegalArgumentException if {@code shelley} is not an 18-slot positional array
   */
  public static byte[] shelleyToAllegra(byte[] shelley) {
    return coerce(shelley, SHELLEY_SLOTS, "Shelley→Allegra");
  }

  /**
   * Allegra→Mary: <b>identity</b>. Mary reuses {@code ShelleyPParams} unchanged (cardano-ledger
   * {@code Mary/Translation.hs}: the {@code TranslateEra PParams} instance is the default {@code
   * coerce} — zero pparam changes).
   *
   * @throws IllegalArgumentException if {@code allegra} is not an 18-slot positional array
   */
  public static byte[] allegraToMary(byte[] allegra) {
    return coerce(allegra, SHELLEY_SLOTS, "Allegra→Mary");
  }

  /**
   * Mary→Alonzo (cardano-ledger {@code upgradeAlonzoPParams}): copy the prior 16 fields verbatim
   * (minFeeA … protocolVersion group … minPoolCost), <b>drop</b> {@code minUTxOValue}, and
   * <b>add</b> the 8 Alonzo fields from {@code a}. {@code coinsPerUTxOWord} enters in
   * <b>per-word</b> units (undivided) — the ÷8 is deferred to Babbage.
   *
   * @throws IllegalArgumentException if {@code mary} is not an 18-slot positional array
   */
  public static byte[] maryToAlonzo(byte[] mary, AlonzoGenesisParams a) {
    List<byte[]> in = readSlots(mary);
    requireSlots(in, SHELLEY_SLOTS, "Mary→Alonzo input (Shelley shape)");

    List<byte[]> out = new ArrayList<>(ALONZO_SLOTS);
    // 0..15: minFeeA … tau, d, extraEntropy, protocolVersion group (major, minor) — verbatim.
    for (int i = 0; i <= 15; i++) {
      out.add(in.get(i));
    }
    out.add(in.get(17)); // 16 minPoolCost  (Shelley slot 17; Shelley slot 16 minUTxOValue dropped)
    // 17..24: the 8 new Alonzo fields (coinsPerUTxOWord stays per-word).
    out.add(encodeUInt(a.coinsPerUtxoWord())); // 17 coinsPerUTxOWord (UNDIVIDED)
    out.add(a.costModelsCbor()); // 18 costModels
    out.add(encodeRationalPair(a.priceMem(), a.priceSteps())); // 19 prices [mem, steps]
    out.add(encodeUIntPair(a.maxTxExUnitsMem(), a.maxTxExUnitsSteps())); // 20 maxTxExUnits
    out.add(encodeUIntPair(a.maxBlockExUnitsMem(), a.maxBlockExUnitsSteps())); // 21 maxBlockExUnits
    out.add(encodeUInt(a.maxValueSize())); // 22 maxValSize
    out.add(encodeUInt(a.collateralPercentage())); // 23 collateralPercentage
    out.add(encodeUInt(a.maxCollateralInputs())); // 24 maxCollateralInputs
    return emitArray(out);
  }

  /**
   * Alonzo→Babbage (cardano-ledger {@code upgradeBabbagePParams}): <b>drop</b> {@code d} and {@code
   * extraEntropy}, and convert {@code coinsPerUTxOWord → coinsPerUTxOByte} by integer division by 8
   * (round down — {@code coinsPerUTxOWordToCoinsPerUTxOByte}, the ledger-state path). This is the
   * one and only division of the coins-per-UTxO value in the whole fold.
   *
   * @throws IllegalArgumentException if {@code alonzo} is not a 25-slot positional array
   */
  public static byte[] alonzoToBabbage(byte[] alonzo) {
    List<byte[]> in = readSlots(alonzo);
    requireSlots(in, ALONZO_SLOTS, "Alonzo→Babbage input (Alonzo shape)");

    List<byte[]> out = new ArrayList<>(BABBAGE_SLOTS);
    // 0..11: minFeeA … tau — verbatim. Alonzo slots 12 (d) and 13 (extraEntropy) are dropped.
    for (int i = 0; i <= 11; i++) {
      out.add(in.get(i));
    }
    out.add(in.get(14)); // 12 pvMajor  (protocolVersion stays an inline group)
    out.add(in.get(15)); // 13 pvMinor
    out.add(in.get(16)); // 14 minPoolCost
    long coinsPerWord = readUIntSlot(in.get(17)); // Alonzo slot 17: per-word
    out.add(encodeUInt(coinsPerWord / BYTES_PER_WORD)); // 15 coinsPerUTxOByte = word `div` 8
    for (int i = 18; i <= 24; i++) {
      out.add(in.get(i)); // 16..22 costModels, prices, maxTxExUnits, maxBlockExUnits, maxValSize,
      // collateralPercentage, maxCollateralInputs — verbatim.
    }
    return emitArray(out);
  }

  /**
   * Babbage→Conway (cardano-ledger {@code upgradeConwayPParams}): fold the two-slot {@code
   * protocolVersion} group into a single nested {@code [major, minor]} slot (it becomes the
   * non-updatable {@code cppProtocolVersion}, encoded via {@code CBORGroup ProtVer}), and
   * <b>add</b> the 8 Conway governance fields from {@code c}. Produces the 30-slot Conway launch
   * array (indices 0–29); {@code minFeeRefScriptCostPerByte} (slot 30) is not part of this hard
   * fork.
   *
   * @throws IllegalArgumentException if {@code babbage} is not a 23-slot positional array
   */
  public static byte[] babbageToConway(byte[] babbage, ConwayGenesisParams c) {
    List<byte[]> in = readSlots(babbage);
    requireSlots(in, BABBAGE_SLOTS, "Babbage→Conway input (Babbage shape)");

    List<byte[]> out = new ArrayList<>(CONWAY_SLOTS);
    // 0..11: minFeeA … tau — verbatim.
    for (int i = 0; i <= 11; i++) {
      out.add(in.get(i));
    }
    out.add(
        nestProtVer(in.get(12), in.get(13))); // 12 protocolVersion = [major, minor] (group→nested)
    for (int i = 14; i <= 22; i++) {
      out.add(in.get(i)); // 13..21 minPoolCost, coinsPerUTxOByte, costModels, prices, maxTxExUnits,
      // maxBlockExUnits, maxValSize, collateralPercentage, maxCollateralInputs — verbatim.
    }
    // 22..29: the 8 new Conway governance fields.
    out.add(encodeThresholds(c.poolVotingThresholds())); // 22 poolVotingThresholds
    out.add(encodeThresholds(c.dRepVotingThresholds())); // 23 dRepVotingThresholds
    out.add(encodeUInt(c.committeeMinSize())); // 24 committeeMinSize
    out.add(encodeUInt(c.committeeMaxTermLength())); // 25 committeeMaxTermLength
    out.add(encodeUInt(c.govActionLifetime())); // 26 govActionLifetime
    out.add(encodeUInt(c.govActionDeposit())); // 27 govActionDeposit
    out.add(encodeUInt(c.dRepDeposit())); // 28 dRepDeposit
    out.add(encodeUInt(c.dRepActivity())); // 29 dRepActivity
    return emitArray(out);
  }

  // ---- CBOR slot helpers
  // --------------------------------------------------------------------------

  /**
   * Split a positional-array CBOR into its top-level item slots, each captured as its exact
   * original bytes (via {@link CborReader#copyBytes}) so verbatim copies re-emit byte-for-byte.
   * Note the inline {@code protocolVersion} group appears as two adjacent scalar slots.
   */
  private static List<byte[]> readSlots(byte[] array) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long count = r.readArrayHeader();
    List<byte[]> slots = new ArrayList<>(Math.toIntExact(count));
    for (long i = 0; i < count; i++) {
      long start = r.position();
      r.skipValue();
      slots.add(r.copyBytes(start, r.position()));
    }
    return slots;
  }

  /** Emit a positional array of the given raw item slots (canonical array header). */
  private static byte[] emitArray(List<byte[]> slots) {
    CborWriter w = new CborWriter(256).writeArrayHeader(slots.size());
    for (byte[] slot : slots) {
      w.writeEncoded(slot);
    }
    return w.toByteArray();
  }

  /** The identity translation: validate the field count and return a distinct byte-exact copy. */
  private static byte[] coerce(byte[] array, int expected, String edge) {
    requireSlots(readSlots(array), expected, edge + " input");
    return array.clone();
  }

  private static void requireSlots(List<byte[]> slots, int expected, String what) {
    if (slots.size() != expected) {
      throw new IllegalArgumentException(
          what + ": expected " + expected + " positional fields, got " + slots.size());
    }
  }

  /** Decode a bare unsigned-integer slot. */
  private static long readUIntSlot(byte[] slot) {
    return new CborReader(MemorySegment.ofArray(slot)).readUInt();
  }

  private static byte[] encodeUInt(long v) {
    return new CborWriter(16).writeUInt(v).toByteArray();
  }

  private static byte[] encodeUIntPair(long a, long b) {
    return new CborWriter(24).writeArrayHeader(2).writeUInt(a).writeUInt(b).toByteArray();
  }

  /** A tag-30 {@code nonnegative_interval} — {@code 30([numerator, denominator])}. */
  private static void writeRational(CborWriter w, Ratio r) {
    w.writeTag(30).writeArrayHeader(2).writeInteger(r.numerator()).writeInteger(r.denominator());
  }

  private static byte[] encodeRationalPair(Ratio a, Ratio b) {
    CborWriter w = new CborWriter(48).writeArrayHeader(2);
    writeRational(w, a);
    writeRational(w, b);
    return w.toByteArray();
  }

  /**
   * Encode a voting-threshold group as a positional array of tag-30 rationals in the given order.
   */
  private static byte[] encodeThresholds(List<Ratio> thresholds) {
    CborWriter w = new CborWriter(64).writeArrayHeader(thresholds.size());
    for (Ratio r : thresholds) {
      writeRational(w, r);
    }
    return w.toByteArray();
  }

  /**
   * Fold the two inline protocol-version group slots into one nested {@code [major, minor]} slot.
   */
  private static byte[] nestProtVer(byte[] majorSlot, byte[] minorSlot) {
    return new CborWriter(24)
        .writeArrayHeader(2)
        .writeEncoded(majorSlot)
        .writeEncoded(minorSlot)
        .toByteArray();
  }
}
