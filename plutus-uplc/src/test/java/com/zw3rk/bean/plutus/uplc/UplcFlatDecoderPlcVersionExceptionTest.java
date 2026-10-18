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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * NDC-2: script well-formedness (phase 1, upstream {@code deserialiseScript}) must tell a program
 * that decodes whole but declares an unavailable Plutus Core version (a PHASE-2 failure upstream,
 * {@code Eval.hs:113-122}, Note {@code :311-316}) from one that does not decode at all. {@link
 * UplcFlatDecoder.PlcVersionUnavailableException} marks exactly the first case; every other failure
 * stays a plain {@link IllegalArgumentException}.
 */
final class UplcFlatDecoderPlcVersionExceptionTest {

  private static final int PV10 = 10;

  private static byte[] script(int major, int minor, int patch) {
    return UplcFlatEncoder.encode(
        new UplcAst.Program(
            new UplcAst.Version(major, minor, patch),
            new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())));
  }

  // ---- + : the unavailable-version case is the subtype --------------------------------------

  @Test
  void aWholeProgramWithAnUnavailableVersionThrowsTheSubtype() {
    byte[] bytes = script(2, 0, 0);
    UplcFlatDecoder.PlcVersionUnavailableException e =
        assertThrows(
            UplcFlatDecoder.PlcVersionUnavailableException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertTrue(e.getMessage().contains("Plutus Core language version 2.0.0"));
  }

  @Test
  void theSubtypeIsAnIllegalArgumentExceptionSoEveryExistingCallerIsUnchanged() {
    byte[] bytes = script(1, 2, 0); // 1.2.0 is plutus 1.71's, never LEGACY_1_68's
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, PV10));
    assertTrue(e instanceof UplcFlatDecoder.PlcVersionUnavailableException);
  }

  // ---- - : every other failure is not the subtype ---------------------------------------------

  @Test
  void aTruncatedProgramWithAnUnavailableVersionIsNotTheSubtype() {
    // The version header (three naturals) and nothing else: the term cannot decode. Upstream's
    // deserialiseScript fails this in phase 1 whatever the version says.
    byte[] header = Arrays.copyOf(script(2, 0, 0), 3);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(header, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.PlcVersionUnavailableException);
    // Phase 2's contract is unchanged: the version message is what an existing caller reads.
    assertTrue(e.getMessage().contains("Plutus Core language version 2.0.0"));
    assertEquals(1, e.getSuppressed().length, "the term failure rides along as suppressed");
  }

  @Test
  void aProgramWithTrailingBytesAndAnUnavailableVersionIsNotTheSubtype() {
    byte[] whole = script(2, 0, 0);
    byte[] withRemainder = Arrays.copyOf(whole, whole.length + 2);
    withRemainder[whole.length] = (byte) 0xFF;
    withRemainder[whole.length + 1] = (byte) 0xFF;
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(withRemainder, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.PlcVersionUnavailableException);
  }

  @Test
  void aTruncatedProgramWithAnAvailableVersionIsNotTheSubtype() {
    byte[] header = Arrays.copyOf(script(1, 0, 0), 3);
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcFlatDecoder.decode(header, PlutusLanguage.PLUTUS_V3, PV10));
    assertFalse(e instanceof UplcFlatDecoder.PlcVersionUnavailableException);
  }

  @Test
  void anAvailableVersionStillDecodes() {
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(script(1, 0, 0), PlutusLanguage.PLUTUS_V3, PV10));
  }

  @Test
  void theUngatedToolingPathNeverReportsTheVersion() {
    assertDoesNotThrow(() -> UplcFlatDecoder.decode(script(2, 0, 0)));
  }
}
