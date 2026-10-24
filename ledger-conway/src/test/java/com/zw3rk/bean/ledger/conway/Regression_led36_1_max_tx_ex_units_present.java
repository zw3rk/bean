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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LED36-1: a governed {@code maxTxExUnits} binds even when a dimension is {@code 0} (upstream
 * {@code ExUnitsTooBigUTxO} enforces {@code 0} limits); only a defaulted (presence-unset) cap skips
 * the check. The ({@code -}) tests govern a zero and declare positive units; the ({@code +}) tests
 * pin the valid neighbours (defaulted zero stays unchecked, zero usage under a governed zero
 * passes, explicit positive caps still bind).
 */
final class Regression_led36_1_max_tx_ex_units_present {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 12-arg parameter set with the given tx ExUnits caps (presence-unset unless raised). */
  private static ProtocolParams caps(long mem, long steps) {
    return new ProtocolParams(44, 155_381, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, mem, steps);
  }

  private static WitnessSet.Redeemer redeemer(long mem, long steps) {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, mem, steps);
  }

  private static Transaction tx() {
    return new Transaction(filled(32, 0x36), List.of(), List.of(), 0, 0, 0, Certificates.NONE);
  }

  private static void requireExUnits(ProtocolParams pp, long mem, long steps) {
    new LedgerValidator(new HashMap<>(), pp).requireExUnits(tx(), List.of(redeemer(mem, steps)));
  }

  // ---- presence flag ---------------------------------------------------------------------

  @Test
  void convenienceConstructorsLeavePresenceUnset() {
    assertFalse(
        new ProtocolParams(0, 0).maxTxExUnitsPresent(), "a defaulted (0, 0) cap is not governed");
    assertFalse(caps(0, 0).maxTxExUnitsPresent(), "explicit (0, 0) is not governed either");
  }

  @Test
  void explicitPositiveCapsArePresent() {
    assertTrue(
        caps(14_000_000L, 10_000_000_000L).maxTxExUnitsPresent(),
        "explicitly supplied positive caps are governed");
  }

  @Test
  void snapshotArraySetsPresenceEvenForZeroCaps() {
    ProtocolParams decoded = SnapshotLoader.protocolParamsFromArray(conwayArrayWithZeroExUnits());
    assertEquals(0L, decoded.maxTxExUnitsMem());
    assertEquals(0L, decoded.maxTxExUnitsSteps());
    assertTrue(
        decoded.maxTxExUnitsPresent(),
        "fieldCount > 30 means the array carries maxTxExUnits, even when governed to 0");
  }

  @Test
  void shortArrayLeavesPresenceUnset() {
    ProtocolParams decoded = SnapshotLoader.protocolParamsFromArray(shortArray());
    assertFalse(decoded.maxTxExUnitsPresent(), "an array without the field stays unchecked");
  }

  // ---- (-) a governed zero rejects positive units ------------------------------------------

  @Test
  void governedZeroMemRejectsPositiveMem() {
    ProtocolParams governedZero = caps(0, 0).withMaxTxExUnitsPresent();
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> requireExUnits(governedZero, 1L, 0L));
    assertTrue(
        rejected.getMessage().contains("ExUnitsTooBigUTxO"),
        "the rejection names the failure, was: " + rejected.getMessage());
  }

  @Test
  void governedZeroStepsRejectsPositiveSteps() {
    ProtocolParams governedZero = caps(0, 0).withMaxTxExUnitsPresent();
    assertThrows(ValidationException.class, () -> requireExUnits(governedZero, 0L, 1L));
  }

  // ---- (+) the valid neighbours ------------------------------------------------------------

  @Test
  void defaultedZeroCapsStayUnchecked() {
    assertDoesNotThrow(
        () -> requireExUnits(caps(0, 0), 1_000_000L, 1_000_000L),
        "a defaulted (presence-unset) zero cap must not reject positive units");
  }

  @Test
  void zeroUsagePassesUnderAGovernedZero() {
    assertDoesNotThrow(
        () -> requireExUnits(caps(0, 0).withMaxTxExUnitsPresent(), 0L, 0L),
        "a zero budget with zero usage is valid");
  }

  @Test
  void explicitPositiveCapsStillBind() {
    ProtocolParams pp = caps(1_000L, 1_000L);
    assertThrows(ValidationException.class, () -> requireExUnits(pp, 1_001L, 0L));
    assertDoesNotThrow(() -> requireExUnits(pp, 999L, 999L));
  }

  // ---- fixtures ----------------------------------------------------------------------------

  /** The 31 Conway positional fields (0..30) with maxTxExUnits governed to (0, 0). */
  private static byte[] conwayArrayWithZeroExUnits() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(0); // 0  minFeeA
    w.writeUInt(0); // 1  minFeeB
    w.writeUInt(90_112); // 2  maxBlockBodySize
    w.writeUInt(0); // 3  maxTxSize (0 = unchecked)
    w.writeUInt(1_100); // 4  maxBlockHeaderSize
    w.writeUInt(0); // 5  keyDeposit
    w.writeUInt(0); // 6  poolDeposit
    w.writeUInt(18); // 7  eMax
    w.writeUInt(500); // 8  nOpt
    rational(w, 3, 10); // 9  a0
    rational(w, 3, 1000); // 10 rho
    rational(w, 2, 10); // 11 tau
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0); // 12 protocolVersion
    w.writeUInt(170); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte (0 = min-UTxO unchecked)
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w, 0, 1);
    rational(w, 0, 1);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 17 maxTxExUnits = (0, 0), governed
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    w.writeUInt(5_000); // 19 maxValSize
    w.writeUInt(150); // 20 collateralPercentage
    w.writeUInt(3); // 21 maxCollateralInputs
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0); // 22 poolVotingThresholds .. 26 govActionLifetime
    }
    w.writeUInt(0); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(20); // 29 dRepActivity
    rational(w, 15, 1); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  /** A 15-field array (indices 0..14): old enough to predate the TX-8 limits. */
  private static byte[] shortArray() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i <= 7; i++) {
      w.writeUInt(0); // 0 minFeeA .. 7 eMax
    }
    for (int i = 8; i <= 12; i++) {
      w.writeUInt(0); // 8 nOpt .. 12 protocolVersion
    }
    w.writeUInt(170); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    return w.toByteArray();
  }

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }
}
