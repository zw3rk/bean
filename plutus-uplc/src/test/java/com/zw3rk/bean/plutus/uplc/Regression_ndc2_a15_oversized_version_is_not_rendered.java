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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * NDC-A15: an oversized Plutus Core version component must not be printed as a decimal. Formatting
 * a 112,000-bit natural cost 13.5 ms in a 16 KB script (27 times a normal decode, measured), and
 * the text then travelled into the redeemer error and the N2C reject reason. Upstream decodes the
 * component as an unbounded {@code Natural} and simply never admits it, so the verdict (phase 2,
 * {@code PlcVersionUnavailableException}) is unchanged; only the message is bounded.
 */
final class Regression_ndc2_a15_oversized_version_is_not_rendered {

  private static final int PV10 = 10;

  /** A 16 KB program whose major version is an all-ones natural of 7 * (bytes - 1 + 1) bits. */
  private static byte[] programWithHugeMajor(int majorBytes) {
    byte[] normal =
        UplcFlatEncoder.encode(
            new UplcAst.Program(
                new UplcAst.Version(1, 1, 0),
                new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())));
    // normal = [major=1][minor=1][patch=0][term...]; replace the one-chunk major by many chunks.
    byte[] out = new byte[majorBytes + normal.length - 1];
    Arrays.fill(out, 0, majorBytes - 1, (byte) 0xFF); // more=1, payload 0x7f
    out[majorBytes - 1] = 0x7F; // last chunk: more=0, payload 0x7f
    System.arraycopy(normal, 1, out, majorBytes, normal.length - 1);
    return out;
  }

  private static byte[] normalScript() {
    return UplcFlatEncoder.encode(
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())));
  }

  // ---- (-) the oversized component is named by its width, never printed -----------------------

  @Test
  void anOversizedMajorIsReportedByBitLengthNotAsADecimal() {
    byte[] bytes = programWithHugeMajor(16_000);
    UplcFlatDecoder.PlcVersionUnavailableException e =
        assertThrows(
            UplcFlatDecoder.PlcVersionUnavailableException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertTrue(e.getMessage().contains("<112000-bit natural>.1.0"), e.getMessage());
    assertTrue(
        e.getMessage().length() < 200,
        "no decimal rendering: " + e.getMessage().length() + " chars");
  }

  @Test
  void theUngatedToolingPathIsBoundedToo() {
    byte[] bytes = programWithHugeMajor(16_000);
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(bytes));
    assertTrue(e.getMessage().contains("<112000-bit natural>"), e.getMessage());
    assertTrue(e.getMessage().length() < 200, "no decimal rendering");
  }

  // ---- (+) a component that fits 64 bits is still printed exactly ----------------------------

  @Test
  void aComponentThatFitsSixtyFourBitsStaysDecimal() {
    assertEquals("4294967297", UplcFlatDecoder.renderComponent(BigInteger.valueOf(4_294_967_297L)));
    BigInteger max64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    assertEquals("18446744073709551615", UplcFlatDecoder.renderComponent(max64));
    assertEquals("<65-bit natural>", UplcFlatDecoder.renderComponent(BigInteger.ONE.shiftLeft(64)));
  }

  @Test
  void anOrdinaryUnavailableVersionKeepsItsExactText() {
    byte[] bytes =
        UplcFlatEncoder.encode(
            new UplcAst.Program(
                new UplcAst.Version(2, 0, 0),
                new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())));
    UplcFlatDecoder.PlcVersionUnavailableException e =
        assertThrows(
            UplcFlatDecoder.PlcVersionUnavailableException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertTrue(e.getMessage().contains("Plutus Core language version 2.0.0"), e.getMessage());
  }

  // ---- timing guard ---------------------------------------------------------------------------

  /**
   * The 16 KB oversized decode stays within a small multiple of a same-size ordinary decode.
   * Measured before the fix: 13.5 ms against 0.49 ms (27x). Best of 20 after a warm-up, with a
   * generous bound so that a loaded host does not flake the guard.
   */
  @Test
  void anOversizedComponentDecodesWithinASmallMultipleOfAnOrdinaryScript() {
    byte[] huge = programWithHugeMajor(16_000);
    byte[] control = normalScript();
    for (int i = 0; i < 200; i++) {
      attempt(huge);
      attempt(control);
    }
    long hugeBest = Long.MAX_VALUE;
    long controlBest = Long.MAX_VALUE;
    for (int i = 0; i < 20; i++) {
      long t0 = System.nanoTime();
      attempt(huge);
      hugeBest = Math.min(hugeBest, System.nanoTime() - t0);
      t0 = System.nanoTime();
      attempt(control);
      controlBest = Math.min(controlBest, System.nanoTime() - t0);
    }
    // The huge program is 16 KB to read, the control a few bytes: allow the read, forbid the
    // decimal render (13.5 ms measured) with a 5 ms ceiling.
    assertTrue(
        hugeBest < 5_000_000L,
        "oversized-version decode took " + hugeBest + " ns (control " + controlBest + " ns)");
  }

  private static void attempt(byte[] bytes) {
    try {
      UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10);
    } catch (IllegalArgumentException expected) {
      // the oversized version is unavailable; the control decodes
    }
  }
}
