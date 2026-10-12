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

import com.zw3rk.bean.cbor.CborException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The enactment reader is the typed {@code protocol_param_update} reader of the transaction gate
 * ({@code PParamUpdateGrammar}): it reads what {@code DecCBOR (PParamsUpdate era)} reads and
 * refuses what that refuses. Inputs are hand-built; a sample id names the shape mirrored.
 */
final class EnactedParamUpdateTypedTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  /**
   * protocol_param_update/valid (Dijkstra): a rational written as an indefinite list is a valid
   * update; the earlier enactment reader refused it, so a ratified {@code a0} / {@code rho} / {@code
   * tau} in that spelling never reached σ.
   */
  @Test
  void aRationalAsAnIndefiniteListIsRead() {
    EnactedParamUpdate u = EnactedParamUpdate.decode(hex("a2 09 d81e9f0102ff 0a d81e82 030a"));
    assertEquals(Optional.of(Ratio.of(1, 2)), u.a0());
    assertEquals(Optional.of(Ratio.of(3, 10)), u.rho());
  }

  @Test
  void anIndefiniteMapAndAnUnreducedRationalAreRead() {
    EnactedParamUpdate u = EnactedParamUpdate.decode(hex("bf 08 1901f4 0b d81e82 0204 ff"));
    assertEquals(OptionalLong.of(500), u.nOpt());
    assertEquals(Optional.of(Ratio.of(1, 2)), u.tau());
  }

  @Test
  void aKeyOfTheDijkstraSetIsSkippedNotRefused() {
    EnactedParamUpdate u = EnactedParamUpdate.decode(hex("a2 1828 01 181d 07"));
    assertEquals(OptionalLong.of(7), u.govActionLifetime());
  }

  /** protocol_param_update/invalid-zap-2/00032-7c8364ad241936d3: a zero denominator. */
  @Test
  void aZeroDenominatorIsRefused() {
    assertThrows(CborException.class, () -> EnactedParamUpdate.decode(hex("a1 0a d81e820100")));
  }

  /** protocol_param_update/invalid-zap-1/00042-3fe3d7a49cba572e: no tag 30. */
  @Test
  void aRationalWithoutTag30IsRefused() {
    assertThrows(CborException.class, () -> EnactedParamUpdate.decode(hex("a1 09 820102")));
  }

  @Test
  void aWordPastItsWidthAndAnUnknownKeyAreRefused() {
    assertThrows(CborException.class, () -> EnactedParamUpdate.decode(hex("a1 08 1a00010000")));
    assertThrows(CborException.class, () -> EnactedParamUpdate.decode(hex("a1 0c 01")));
  }

  @Test
  void aUnitIntervalAboveOneIsRefused() {
    assertThrows(CborException.class, () -> EnactedParamUpdate.decode(hex("a1 0a d81e820302")));
  }
}
