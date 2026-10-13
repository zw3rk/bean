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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>A18</b>): the list of a pre-Conway ratio was read as a header and two
 * terms, whatever the header said. The break of an indefinite list stayed in the stream, where it
 * was read as the next parameter key or cut off the stored value; a definite list of another length
 * left its other terms there.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168} ({@code
 * decodeRationalWithTag}): the terms are {@code decodeCollectionWithLen decodeListLenOrIndef
 * decodeInteger}, every element of a definite list or every element up to the break of an
 * indefinite one, and the collection must be exactly {@code [n, d]}, otherwise {@code
 * DecoderErrorSizeMismatch "Rational" 2}. The same at {@code cardano-ledger-conway-1.22.1.0}
 * ({@code Plain.hs:159-168}).
 */
final class Regression_a18_preconway_ratio_indefinite_list {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  private static void assertRefused(String updateHex) {
    assertThrows(RuntimeException.class, () -> decode(updateHex), updateHex);
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code {10: 30([_ 1, 2]), 0: 5}}: the break ends the ratio and the next key is read. */
  @Test
  void theBreakEndsTheRatioAndTheNextKeyIsRead() {
    ParamsUpdate update = decode("a20ad81e9f0102ff0005");
    assertEquals(Set.of(0, 10), update.fields().keySet());
    ParamValue.Rational rho = (ParamValue.Rational) update.value(10).orElseThrow();
    assertEquals(Ratio.of(1, 2), rho.ratio());
    assertArrayEquals(HEX.parseHex("d81e9f0102ff"), rho.raw());
    assertEquals(5L, ((ParamValue.Uint) update.value(0).orElseThrow()).value());
  }

  /** {@code {10: 30([_ 1, 2])}}: the value kept for enactment is the whole item, break included. */
  @Test
  void theStoredValueOfALastFieldHoldsItsBreak() {
    ParamValue.Rational rho =
        (ParamValue.Rational) decode("a10ad81e9f0102ff").value(10).orElseThrow();
    assertArrayEquals(HEX.parseHex("d81e9f0102ff"), rho.raw());
  }

  /** A list of one or three terms is not a ratio, in either length form. */
  @Test
  void aListOfAnotherLengthIsRefused() {
    assertRefused("a10ad81e83010203"); // 30([1, 2, 3])
    assertRefused("a10ad81e9f010203ff"); // 30([_ 1, 2, 3])
    assertRefused("a20ad81e8101051864"); // 30([1]) before {5: 100}
    assertRefused("a10ad81e9f01ff"); // 30([_ 1])
    assertRefused("a10ad81e80"); // 30([])
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** The definite pair decodes as before, also before another key. */
  @Test
  void theDefinitePairStillDecodes() {
    ParamsUpdate update = decode("a20ad81e8201020005");
    assertEquals(Set.of(0, 10), update.fields().keySet());
    ParamValue.Rational rho = (ParamValue.Rational) update.value(10).orElseThrow();
    assertEquals(Ratio.of(1, 2), rho.ratio());
    assertArrayEquals(HEX.parseHex("d81e820102"), rho.raw());
  }
}
