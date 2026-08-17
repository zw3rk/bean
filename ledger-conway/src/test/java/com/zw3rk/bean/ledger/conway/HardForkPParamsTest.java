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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.HardForkPParams.AlonzoGenesisParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.ConwayGenesisParams;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Synthetic ground-truth tests for {@link HardForkPParams}: a hand-built Shelley-shape pparams
 * array walked forward across every pre-Conway hard fork, asserting the <b>exact positional-slot
 * values</b> each translation produces. The Alonzo/Conway launch fields are the <b>real vendored
 * preview genesis</b> values (transcribed from the published {@code preview-alonzo-genesis.json}
 * and {@code preview-conway-genesis.json}); everything else is synthetic so the expected output
 * is hand-computable.
 */
final class HardForkPParamsTest {

  // ---- Real preview alonzo-genesis launch defaults (preview-alonzo-genesis.json)
  // ------------------
  private static final long PREVIEW_COINS_PER_UTXO_WORD = 34482; // lovelacePerUTxOWord (UNDIVIDED)
  private static final long PREVIEW_COINS_PER_UTXO_BYTE = 4310; // 34482 / 8, round down
  private static final Ratio PREVIEW_PRICE_MEM = Ratio.of(577, 10000);
  private static final Ratio PREVIEW_PRICE_STEPS = Ratio.of(721, 10000000);
  private static final long PREVIEW_MAX_TX_EX_MEM = 10000000L;
  private static final long PREVIEW_MAX_TX_EX_STEPS = 10000000000L;
  private static final long PREVIEW_MAX_BLOCK_EX_MEM = 50000000L;
  private static final long PREVIEW_MAX_BLOCK_EX_STEPS = 40000000000L;
  private static final long PREVIEW_MAX_VAL_SIZE = 5000L;
  private static final long PREVIEW_COLLATERAL_PCT = 150L;
  private static final long PREVIEW_MAX_COLLATERAL_INPUTS = 3L;

  // ---- Real preview conway-genesis launch defaults (preview-conway-genesis.json)
  // ------------------
  private static final long PREVIEW_COMMITTEE_MIN_SIZE = 0L;
  private static final long PREVIEW_COMMITTEE_MAX_TERM = 365L;
  private static final long PREVIEW_GOV_ACTION_LIFETIME = 30L;
  private static final long PREVIEW_GOV_ACTION_DEPOSIT = 100000000000L;
  private static final long PREVIEW_DREP_DEPOSIT = 500000000L;
  private static final long PREVIEW_DREP_ACTIVITY = 20L;

  // ---- Synthetic Shelley-shape values (distinct per slot so drops/shifts are unambiguous)
  // ---------
  private static final long S_MIN_FEE_A = 44;
  private static final long S_MIN_FEE_B = 155381;
  private static final long S_MAX_BB_SIZE = 90112;
  private static final long S_MAX_TX_SIZE = 16384;
  private static final long S_MAX_BH_SIZE = 1100;
  private static final long S_KEY_DEPOSIT = 2000000;
  private static final long S_POOL_DEPOSIT = 500000000;
  private static final long S_EMAX = 18;
  private static final long S_NOPT = 500;
  private static final Ratio S_A0 = Ratio.of(3, 10);
  private static final Ratio S_RHO = Ratio.of(3, 1000);
  private static final Ratio S_TAU = Ratio.of(2, 10);
  private static final Ratio S_D = Ratio.of(1, 1); // fully-decentralised at Shelley launch
  private static final long S_PV_MAJOR = 7;
  private static final long S_PV_MINOR = 0;
  private static final long S_MIN_UTXO_VALUE = 1000000; // dropped at Mary→Alonzo
  private static final long S_MIN_POOL_COST = 340000000;

  private static AlonzoGenesisParams previewAlonzo() {
    return new AlonzoGenesisParams(
        PREVIEW_COINS_PER_UTXO_WORD,
        HardForkPParams.emptyCostModels(),
        PREVIEW_PRICE_MEM,
        PREVIEW_PRICE_STEPS,
        PREVIEW_MAX_TX_EX_MEM,
        PREVIEW_MAX_TX_EX_STEPS,
        PREVIEW_MAX_BLOCK_EX_MEM,
        PREVIEW_MAX_BLOCK_EX_STEPS,
        PREVIEW_MAX_VAL_SIZE,
        PREVIEW_COLLATERAL_PCT,
        PREVIEW_MAX_COLLATERAL_INPUTS);
  }

  private static ConwayGenesisParams previewConway() {
    List<Ratio> pool =
        List.of(
            Ratio.of(51, 100), // motionNoConfidence
            Ratio.of(51, 100), // committeeNormal
            Ratio.of(51, 100), // committeeNoConfidence
            Ratio.of(51, 100), // hardForkInitiation
            Ratio.of(51, 100)); // ppSecurityGroup
    List<Ratio> drep =
        List.of(
            Ratio.of(67, 100), // motionNoConfidence
            Ratio.of(67, 100), // committeeNormal
            Ratio.of(6, 10), // committeeNoConfidence
            Ratio.of(75, 100), // updateToConstitution
            Ratio.of(6, 10), // hardForkInitiation
            Ratio.of(67, 100), // ppNetworkGroup
            Ratio.of(67, 100), // ppEconomicGroup
            Ratio.of(67, 100), // ppTechnicalGroup
            Ratio.of(75, 100), // ppGovGroup
            Ratio.of(67, 100)); // treasuryWithdrawal
    return new ConwayGenesisParams(
        pool,
        drep,
        PREVIEW_COMMITTEE_MIN_SIZE,
        PREVIEW_COMMITTEE_MAX_TERM,
        PREVIEW_GOV_ACTION_LIFETIME,
        PREVIEW_GOV_ACTION_DEPOSIT,
        PREVIEW_DREP_DEPOSIT,
        PREVIEW_DREP_ACTIVITY);
  }

  /**
   * The synthetic 18-slot Shelley pparams array (protocolVersion as an inline major/minor group).
   */
  private static byte[] shelleyArray() {
    CborWriter w = new CborWriter(128).writeArrayHeader(18);
    w.writeUInt(S_MIN_FEE_A); // 0
    w.writeUInt(S_MIN_FEE_B); // 1
    w.writeUInt(S_MAX_BB_SIZE); // 2
    w.writeUInt(S_MAX_TX_SIZE); // 3
    w.writeUInt(S_MAX_BH_SIZE); // 4
    w.writeUInt(S_KEY_DEPOSIT); // 5
    w.writeUInt(S_POOL_DEPOSIT); // 6
    w.writeUInt(S_EMAX); // 7
    w.writeUInt(S_NOPT); // 8
    rational(w, S_A0); // 9
    rational(w, S_RHO); // 10
    rational(w, S_TAU); // 11
    rational(w, S_D); // 12 d
    w.writeArrayHeader(1).writeUInt(0); // 13 extraEntropy: neutral nonce [0]
    w.writeUInt(S_PV_MAJOR); // 14 protocolVersion group: major
    w.writeUInt(S_PV_MINOR); // 15 protocolVersion group: minor
    w.writeUInt(S_MIN_UTXO_VALUE); // 16 minUTxOValue
    w.writeUInt(S_MIN_POOL_COST); // 17 minPoolCost
    return w.toByteArray();
  }

  // =================================================================================================
  // Identity hard forks: Shelley→Allegra→Mary
  // =================================================================================================

  @Test
  void shelleyToAllegraIsByteExactIdentity() {
    byte[] shelley = shelleyArray();
    byte[] allegra = HardForkPParams.shelleyToAllegra(shelley);
    assertArrayEquals(shelley, allegra, "Allegra reuses ShelleyPParams — zero pparam changes");
    assertNotSame(shelley, allegra, "returns a distinct array so callers may mutate freely");
  }

  @Test
  void allegraToMaryIsByteExactIdentity() {
    byte[] allegra = shelleyArray();
    byte[] mary = HardForkPParams.allegraToMary(allegra);
    assertArrayEquals(allegra, mary, "Mary reuses ShelleyPParams — zero pparam changes");
  }

  @Test
  void identityHardForkRejectsWrongFieldCount() {
    byte[] notShelley =
        new CborWriter(8).writeArrayHeader(3).writeUInt(1).writeUInt(2).writeUInt(3).toByteArray();
    assertThrows(
        IllegalArgumentException.class, () -> HardForkPParams.shelleyToAllegra(notShelley));
  }

  // =================================================================================================
  // Mary→Alonzo: drop minUTxOValue, add 8 fields, coinsPerUTxOWord stays per-word
  // =================================================================================================

  @Test
  void maryToAlonzoAddsEightFieldsAndDropsMinUtxoValue() {
    byte[] alonzo = HardForkPParams.maryToAlonzo(shelleyArray(), previewAlonzo());
    assertEquals(25, len(alonzo), "Alonzo pparams array is 25 slots");

    // Prior 16 fields copied verbatim (incl. the protocolVersion group at 14/15).
    assertEquals(S_MIN_FEE_A, uintAt(alonzo, 0));
    assertEquals(S_TAU, ratAt(alonzo, 11));
    assertEquals(S_D, ratAt(alonzo, 12)); // d still present in Alonzo
    assertEquals(S_PV_MAJOR, uintAt(alonzo, 14));
    assertEquals(S_PV_MINOR, uintAt(alonzo, 15));

    // minUTxOValue (Shelley slot 16) is DROPPED: slot 16 is now minPoolCost.
    assertEquals(S_MIN_POOL_COST, uintAt(alonzo, 16));

    // The 8 new Alonzo fields at 17..24.
    assertEquals(
        PREVIEW_COINS_PER_UTXO_WORD,
        uintAt(alonzo, 17),
        "coinsPerUTxOWord stays UNDIVIDED (per-word)");
    assertArrayEquals(
        HardForkPParams.emptyCostModels(), slotAt(alonzo, 18), "costModels empty map");
    assertEquals(PREVIEW_PRICE_MEM, pairRatFirst(alonzo, 19));
    assertEquals(PREVIEW_PRICE_STEPS, pairRatSecond(alonzo, 19));
    assertEquals(PREVIEW_MAX_TX_EX_MEM, pairUIntFirst(alonzo, 20));
    assertEquals(PREVIEW_MAX_TX_EX_STEPS, pairUIntSecond(alonzo, 20));
    assertEquals(PREVIEW_MAX_BLOCK_EX_MEM, pairUIntFirst(alonzo, 21));
    assertEquals(PREVIEW_MAX_BLOCK_EX_STEPS, pairUIntSecond(alonzo, 21));
    assertEquals(PREVIEW_MAX_VAL_SIZE, uintAt(alonzo, 22));
    assertEquals(PREVIEW_COLLATERAL_PCT, uintAt(alonzo, 23));
    assertEquals(PREVIEW_MAX_COLLATERAL_INPUTS, uintAt(alonzo, 24));
  }

  @Test
  void maryToAlonzoRejectsWrongFieldCount() {
    // A 25-slot (already-Alonzo) array is not a valid Mary input.
    byte[] alonzo = HardForkPParams.maryToAlonzo(shelleyArray(), previewAlonzo());
    assertThrows(
        IllegalArgumentException.class,
        () -> HardForkPParams.maryToAlonzo(alonzo, previewAlonzo()));
  }

  // =================================================================================================
  // Alonzo→Babbage: drop d + extraEntropy, coinsPerUTxOWord ÷ 8 (exactly once)
  // =================================================================================================

  @Test
  void alonzoToBabbageDropsDAndExtraEntropyAndDividesByEight() {
    byte[] alonzo = HardForkPParams.maryToAlonzo(shelleyArray(), previewAlonzo());
    byte[] babbage = HardForkPParams.alonzoToBabbage(alonzo);
    assertEquals(23, len(babbage), "Babbage pparams array is 23 slots");

    // minFeeA..tau unchanged; then d (Alonzo 12) and extraEntropy (Alonzo 13) are GONE:
    // Babbage slot 12 is now the protocolVersion group major, not d.
    assertEquals(S_TAU, ratAt(babbage, 11));
    assertEquals(S_PV_MAJOR, uintAt(babbage, 12));
    assertEquals(S_PV_MINOR, uintAt(babbage, 13));
    assertEquals(S_MIN_POOL_COST, uintAt(babbage, 14));

    // The one and only ÷8: 34482 (per-word) → 4310 (per-byte).
    assertEquals(PREVIEW_COINS_PER_UTXO_BYTE, uintAt(babbage, 15), "coinsPerUTxOByte = 34482 / 8");

    // The Alonzo tail (costModels..maxCollateralInputs) shifted down by 2, values intact.
    assertArrayEquals(HardForkPParams.emptyCostModels(), slotAt(babbage, 16));
    assertEquals(PREVIEW_PRICE_MEM, pairRatFirst(babbage, 17));
    assertEquals(PREVIEW_MAX_VAL_SIZE, uintAt(babbage, 20));
    assertEquals(PREVIEW_MAX_COLLATERAL_INPUTS, uintAt(babbage, 22));
  }

  @Test
  void alonzoToBabbageRejectsWrongFieldCount() {
    assertThrows(
        IllegalArgumentException.class, () -> HardForkPParams.alonzoToBabbage(shelleyArray()));
  }

  // =================================================================================================
  // Babbage→Conway: protocolVersion group→nested, add 8 governance fields
  // =================================================================================================

  @Test
  void babbageToConwayNestsProtocolVersionAndAddsGovFields() {
    byte[] alonzo = HardForkPParams.maryToAlonzo(shelleyArray(), previewAlonzo());
    byte[] babbage = HardForkPParams.alonzoToBabbage(alonzo);
    byte[] conway = HardForkPParams.babbageToConway(babbage, previewConway());
    assertEquals(
        30, len(conway), "Conway launch pparams array is 30 slots (no minFeeRefScript yet)");

    // protocolVersion becomes a NESTED [major, minor] array in a single slot (group→nested).
    byte[] pv = slotAt(conway, 12);
    CborReader r = new CborReader(MemorySegment.ofArray(pv));
    assertEquals(2, r.readArrayHeader(), "protocolVersion is a 2-element nested array");
    assertEquals(S_PV_MAJOR, r.readUInt());
    assertEquals(S_PV_MINOR, r.readUInt());

    // The Babbage tail shifted by +1 (protocolVersion now one slot instead of two).
    assertEquals(S_MIN_POOL_COST, uintAt(conway, 13));
    assertEquals(PREVIEW_COINS_PER_UTXO_BYTE, uintAt(conway, 14));

    // The 8 new governance fields at 22..29.
    assertEquals(5, len(slotAt(conway, 22)), "poolVotingThresholds: 5 rationals");
    assertEquals(10, len(slotAt(conway, 23)), "dRepVotingThresholds: 10 rationals");
    assertEquals(PREVIEW_COMMITTEE_MIN_SIZE, uintAt(conway, 24));
    assertEquals(PREVIEW_COMMITTEE_MAX_TERM, uintAt(conway, 25));
    assertEquals(PREVIEW_GOV_ACTION_LIFETIME, uintAt(conway, 26));
    assertEquals(PREVIEW_GOV_ACTION_DEPOSIT, uintAt(conway, 27));
    assertEquals(PREVIEW_DREP_DEPOSIT, uintAt(conway, 28));
    assertEquals(PREVIEW_DREP_ACTIVITY, uintAt(conway, 29));
  }

  @Test
  void babbageToConwayRejectsWrongFieldCount() {
    byte[] alonzo = HardForkPParams.maryToAlonzo(shelleyArray(), previewAlonzo());
    assertThrows(
        IllegalArgumentException.class,
        () -> HardForkPParams.babbageToConway(alonzo, previewConway()));
  }

  // =================================================================================================
  // The full fold + the double-÷8 guard
  // =================================================================================================

  @Test
  void fullShelleyToConwayFoldDividesCoinsPerUtxoExactlyOnce() {
    byte[] conway =
        HardForkPParams.babbageToConway(
            HardForkPParams.alonzoToBabbage(
                HardForkPParams.maryToAlonzo(
                    HardForkPParams.allegraToMary(HardForkPParams.shelleyToAllegra(shelleyArray())),
                    previewAlonzo())),
            previewConway());

    // 34482 / 8 = 4310, NOT 34482 / 8 / 8 = 538. The per-word value survives to Babbage untouched;
    // the ÷8 fires once. Guards against seeding from an already-per-byte (pre-divided) array.
    assertEquals(PREVIEW_COINS_PER_UTXO_BYTE, uintAt(conway, 14), "coinsPerUTxOByte divided once");
    assertFalse(538 == uintAt(conway, 14), "not double-divided");
    assertEquals(30, len(conway));
  }

  @Test
  void perWordUntilBabbageInvariantHolds() {
    byte[] alonzo = HardForkPParams.maryToAlonzo(shelleyArray(), previewAlonzo());
    // Per-word from Mary→Alonzo …
    assertEquals(PREVIEW_COINS_PER_UTXO_WORD, uintAt(alonzo, 17));
    byte[] babbage = HardForkPParams.alonzoToBabbage(alonzo);
    // … converted to per-byte exactly at Babbage.
    assertEquals(PREVIEW_COINS_PER_UTXO_BYTE, uintAt(babbage, 15));
  }

  // ---- CBOR reading helpers
  // -----------------------------------------------------------------------

  private static void rational(CborWriter w, Ratio r) {
    w.writeTag(30).writeArrayHeader(2).writeInteger(r.numerator()).writeInteger(r.denominator());
  }

  /** Split a positional array into its raw item slots (mirrors HardForkPParams#readSlots). */
  private static List<byte[]> slots(byte[] array) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long count = r.readArrayHeader();
    List<byte[]> out = new ArrayList<>(Math.toIntExact(count));
    for (long i = 0; i < count; i++) {
      long start = r.position();
      r.skipValue();
      out.add(r.copyBytes(start, r.position()));
    }
    return out;
  }

  private static int len(byte[] array) {
    return Math.toIntExact(new CborReader(MemorySegment.ofArray(array)).readArrayHeader());
  }

  private static byte[] slotAt(byte[] array, int idx) {
    return slots(array).get(idx);
  }

  private static long uintAt(byte[] array, int idx) {
    return new CborReader(MemorySegment.ofArray(slotAt(array, idx))).readUInt();
  }

  private static Ratio ratAt(byte[] array, int idx) {
    return readRational(new CborReader(MemorySegment.ofArray(slotAt(array, idx))));
  }

  private static Ratio readRational(CborReader r) {
    r.readTag();
    r.readArrayHeader();
    return Ratio.of(r.readUInt(), r.readUInt());
  }

  private static long pairUIntFirst(byte[] array, int idx) {
    CborReader r = new CborReader(MemorySegment.ofArray(slotAt(array, idx)));
    r.readArrayHeader();
    return r.readUInt();
  }

  private static long pairUIntSecond(byte[] array, int idx) {
    CborReader r = new CborReader(MemorySegment.ofArray(slotAt(array, idx)));
    r.readArrayHeader();
    r.readUInt();
    return r.readUInt();
  }

  private static Ratio pairRatFirst(byte[] array, int idx) {
    CborReader r = new CborReader(MemorySegment.ofArray(slotAt(array, idx)));
    r.readArrayHeader();
    return readRational(r);
  }

  private static Ratio pairRatSecond(byte[] array, int idx) {
    CborReader r = new CborReader(MemorySegment.ofArray(slotAt(array, idx)));
    r.readArrayHeader();
    readRational(r);
    return readRational(r);
  }
}
