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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T25: a governed {@code maxTxSize}/{@code maxValSize} of {@code 0} binds (upstream {@code
 * failureUnless} enforces {@code 0} limits verbatim); only a defaulted (presence-unset) zero leaves
 * the cap unchecked. The ({@code -}) tests govern a zero and declare positive sizes; the ({@code
 * +}) tests pin the valid neighbours.
 */
final class Regression_t25_governed_zero_size_caps {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 12-arg parameter set with the given tx/value size caps (presence-unset unless raised). */
  private static ProtocolParams caps(long maxTxSize, long maxValSize) {
    return new ProtocolParams(44, 155_381, 0, 0, maxTxSize, 0, Ratio.ZERO, 0, maxValSize, 0, 0, 0);
  }

  private static Transaction txWithOneOutput() {
    return new Transaction(
        filled(32, 0x25),
        List.of(),
        // A wire-decoded-shaped output: the value really occupies 30 bytes on the wire.
        List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(1_000_000), 40, 30)),
        0);
  }

  private static void requireMaxTxSize(ProtocolParams pp, long size) throws Exception {
    Method m = LedgerValidator.class.getDeclaredMethod("requireMaxTxSize", long.class);
    m.setAccessible(true);
    try {
      m.invoke(new LedgerValidator(new HashMap<>(), pp), size);
    } catch (java.lang.reflect.InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new AssertionError(cause);
    }
  }

  private static void requireValueSize(ProtocolParams pp, Transaction tx) throws Exception {
    Method m = LedgerValidator.class.getDeclaredMethod("requireValueSize", Transaction.class);
    m.setAccessible(true);
    try {
      m.invoke(new LedgerValidator(new HashMap<>(), pp), tx);
    } catch (java.lang.reflect.InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new AssertionError(cause);
    }
  }

  // ---- presence flags --------------------------------------------------------------------

  @Test
  void convenienceFormsLeaveBothSizePresenceFlagsUnset() {
    assertFalse(
        new ProtocolParams(0, 0).maxTxSizePresent(), "a defaulted (0, 0) set governs no size cap");
    assertFalse(new ProtocolParams(0, 0).maxValSizePresent(), "likewise for the value cap");
    assertFalse(caps(0, 0).maxTxSizePresent(), "explicit (0, 0) is not governed either");
    assertFalse(caps(0, 0).maxValSizePresent(), "likewise for the value cap");
  }

  @Test
  void explicitPositiveSizeCapsArePresent() {
    assertTrue(
        caps(16_384, 0).maxTxSizePresent(),
        "an explicitly supplied positive maxTxSize is governed");
    assertTrue(
        caps(0, 5_000).maxValSizePresent(),
        "an explicitly supplied positive maxValSize is governed");
  }

  @Test
  void snapshotArraySetsPresenceEvenForZeroSizeCaps() {
    ProtocolParams decoded = SnapshotLoader.protocolParamsFromArray(arrayWithZeroSizeCaps());
    assertTrue(
        decoded.maxTxSizePresent(),
        "fieldCount > 30 means the array carries maxTxSize, even when governed to 0");
    assertTrue(
        decoded.maxValSizePresent(),
        "fieldCount > 30 means the array carries maxValSize, even when governed to 0");
  }

  @Test
  void shortArrayLeavesSizePresenceUnset() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i <= 14; i++) {
      w.writeUInt(0);
    }
    ProtocolParams decoded = SnapshotLoader.protocolParamsFromArray(w.toByteArray());
    assertFalse(decoded.maxTxSizePresent(), "an array without the field stays unchecked");
    assertFalse(decoded.maxValSizePresent(), "an array without the field stays unchecked");
  }

  // ---- (-) a governed zero rejects positive sizes ------------------------------------------

  @Test
  void governedZeroMaxTxSizeRejectsPositiveSize() {
    ProtocolParams governedZero = caps(0, 0).withMaxTxSizePresent();
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> requireMaxTxSize(governedZero, 1L));
    assertTrue(
        rejected.getMessage().contains("maxTxSize"),
        "the rejection names the failure, was: " + rejected.getMessage());
  }

  @Test
  void governedZeroMaxValSizeRejectsPositiveOutput() {
    ProtocolParams governedZero = caps(0, 0).withMaxValSizePresent();
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> requireValueSize(governedZero, txWithOneOutput()));
    assertTrue(
        rejected.getMessage().contains("OutputTooBigUTxO"),
        "the rejection names the failure, was: " + rejected.getMessage());
  }

  // ---- (+) the valid neighbours ------------------------------------------------------------

  @Test
  void defaultedZeroSizeCapsStayUnchecked() {
    assertDoesNotThrow(
        () -> requireMaxTxSize(caps(0, 0), 16_384L),
        "a defaulted (presence-unset) zero maxTxSize must not reject a positive size");
    assertDoesNotThrow(
        () -> requireValueSize(caps(0, 0), txWithOneOutput()),
        "a defaulted (presence-unset) zero maxValSize must not reject a positive output");
  }

  @Test
  void zeroSizePassesUnderAGovernedZero() {
    assertDoesNotThrow(
        () -> requireMaxTxSize(caps(0, 0).withMaxTxSizePresent(), 0L),
        "an empty transaction satisfies even a governed-zero maxTxSize");
  }

  @Test
  void explicitPositiveSizeCapsStillBind() {
    ProtocolParams pp = caps(16_384L, 5_000L);
    assertThrows(ValidationException.class, () -> requireMaxTxSize(pp, 16_385L));
    assertDoesNotThrow(() -> requireMaxTxSize(pp, 16_384L));
  }

  // ---- fixtures ----------------------------------------------------------------------------

  /** A 31-field Conway array (0..30) with maxTxSize and maxValSize governed to 0. */
  private static byte[] arrayWithZeroSizeCaps() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(0); // 0  minFeeA
    w.writeUInt(0); // 1  minFeeB
    w.writeUInt(90_112); // 2  maxBlockBodySize
    w.writeUInt(0); // 3  maxTxSize, governed to 0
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
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w, 0, 1);
    rational(w, 0, 1);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    w.writeUInt(0); // 19 maxValSize, governed to 0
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

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }
}
