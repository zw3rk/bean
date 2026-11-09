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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * ZD4: the pre-Conway update keys 22, 23 and 24 are not full {@code Word64}s. cardano-ledger
 * {@code 9df9f98c}, {@code Alonzo/PParams.hs:276-281}: {@code appMaxValSize :: Word32}, {@code
 * appCollateralPercentage :: Word16}, {@code appMaxCollateralInputs :: Word16}, each read by the
 * {@code DecCBOR} of its type, which fails on a larger value ({@code decodeWord16}/{@code
 * decodeWord32}). bean read all three as {@code Word64}, so a value the node refuses was accepted
 * into the update and enacted into the parameter array.
 */
final class Regression_zd4_preconway_update_keys_22_23_24_have_their_word_bounds {

  private static final HexFormat HEX = HexFormat.of();

  private static void assertRefused(String updateHex) {
    assertThrows(
        RuntimeException.class,
        () -> UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex)),
        updateHex);
  }

  private static long valueOf(String updateHex, int key) {
    return ((ParamValue.Uint)
            UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex)).value(key).orElseThrow())
        .value();
  }

  /** (−) maxValueSize (22) above 0xffffffff is refused. */
  @Test
  void maxValueSizeAboveWord32IsRefused() {
    assertRefused("a1161b0000000100000000"); // {22: 2^32}
  }

  /** (−) collateralPercentage (23) above 0xffff is refused. */
  @Test
  void collateralPercentageAboveWord16IsRefused() {
    assertRefused("a1171a00010000"); // {23: 65536}
  }

  /** (−) maxCollateralInputs (24) above 0xffff is refused. */
  @Test
  void maxCollateralInputsAboveWord16IsRefused() {
    assertRefused("a118181a00010000"); // {24: 65536}
  }

  /** (+) The largest value of each type still decodes, in any width of head. */
  @Test
  void theLargestValueOfEachTypeDecodes() {
    assertEquals(0xffff_ffffL, valueOf("a1161affffffff", 22));
    assertEquals(0xffffL, valueOf("a11719ffff", 23));
    assertEquals(0xffffL, valueOf("a1181819ffff", 24));
    assertEquals(0xffffL, valueOf("a1171a0000ffff", 23)); // a wider head for the same number
    assertEquals(0L, valueOf("a11600", 22));
  }

  /** (+) The coin keys keep the whole of Word64. */
  @Test
  void theCoinKeysStillTakeWord64() {
    assertEquals(0xffff_ffff_ffffL, valueOf("a1001b0000ffffffffffff", 0));
  }
}
