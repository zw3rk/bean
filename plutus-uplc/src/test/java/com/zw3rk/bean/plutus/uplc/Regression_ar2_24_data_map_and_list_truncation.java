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

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * AR2-24 — the -42 truncation/wrap guards covered only the <b>array</b> path; the definite-map,
 * indefinite-list and empty-Constr paths still truncated silently.
 *
 * <p>Four concrete holes, all of which yielded a shorter-but-usable {@code Data} value instead of a
 * decode failure:
 *
 * <ul>
 *   <li>{@code decodeCborMap}'s loop carried {@code && pos < cbor.length}, so a map header
 *       promising N pairs over truncated bytes returned fewer;
 *   <li>{@code numPairs} had no {@code < 0} guard, so {@code 0x5b FFFFFFFFFFFFFFFF} wrapped
 *       negative and decoded as an <em>empty map</em>;
 *   <li>a truncated indefinite list (no break) returned the prefix it had managed to read;
 *   <li>a Constr tag with nothing after it decoded as a zero-field Constr.
 * </ul>
 *
 * <p>Oracle: {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4},
 * {@code plutus-core/plutus-core/src/PlutusCore/Data.hs:268-296} — every sequence goes through
 * {@code decodeListOf}, i.e. {@code decodeSequenceLenN} for the definite form (exactly {@code n}
 * decoder runs, end-of-input is a failure) or {@code decodeSequenceLenIndef} for the indefinite one
 * (terminates only on a break), and {@code decodeConstr} runs {@code decodeListOf decodeData}
 * unconditionally after the tag.
 */
final class Regression_ar2_24_data_map_and_list_truncation {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  // ── maps ─────────────────────────────────────────────────────────────────────────────────────

  @Test
  void aDefiniteMapPromisingMorePairsThanItCarriesIsRejected() {
    // a2 = map(2); only one (key,value) pair follows.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborMap(hex("a2 01 02")),
        "a map claiming two pairs but carrying one must fail, not silently yield one");
  }

  @Test
  void anUnsatisfiableMapLengthIsRejectedRatherThanDecodingAsEmpty() {
    // bb FFFFFFFFFFFFFFFF = map(2^64-1) — wraps to -1 as a signed long, so the loop ran zero times
    // and produced `Map []`: a map conjured out of nine bytes.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborMap(hex("bb FFFFFFFFFFFFFFFF")),
        "an unsatisfiable map length must be refused, not decoded as an empty map");
  }

  @Test
  void anUnterminatedIndefiniteMapIsRejected() {
    // bf = map(*) with one pair and no break.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborMap(hex("bf 01 02")),
        "an indefinite map must reach its break");
  }

  @Test
  void wellFormedMapsStillDecode() {
    assertEquals(
        2,
        BuiltinCbor.decodeCborMap(hex("a2 01 02 03 04")).elements().size(),
        "a complete two-pair map must decode both pairs");
    assertEquals(
        1,
        BuiltinCbor.decodeCborMap(hex("bf 01 02 ff")).elements().size(),
        "a properly terminated indefinite map must decode");
    assertEquals(
        0, BuiltinCbor.decodeCborMap(hex("a0")).elements().size(), "an empty map is still empty");
  }

  // ── indefinite lists ─────────────────────────────────────────────────────────────────────────

  @Test
  void anUnterminatedIndefiniteListIsRejected() {
    // 9f = array(*) with two items and no break.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborList(hex("9f 01 02")),
        "an indefinite list must reach its break, not return the prefix it managed to read");
  }

  @Test
  void wellFormedListsStillDecode() {
    assertEquals(
        2,
        BuiltinCbor.decodeCborList(hex("9f 01 02 ff")).elements().size(),
        "a properly terminated indefinite list must decode both items");
    assertEquals(
        3,
        BuiltinCbor.decodeCborList(hex("83 01 02 03")).elements().size(),
        "a definite list is unaffected");
    assertEquals(
        0,
        BuiltinCbor.decodeCborList(hex("9f ff")).elements().size(),
        "an empty indefinite list is still empty");
  }

  // ── Constr with no field array at all ────────────────────────────────────────────────────────

  @Test
  void aConstrTagWithNothingAfterItIsRejected() {
    // d879 = tag(121) "Constr 0" and then the data simply ends.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborConstr(hex("d879")),
        "a Constr tag with no field array must fail, not decode as a zero-field Constr");
  }

  @Test
  void aGenuinelyEmptyConstrStillDecodes() {
    // d879 80 = Constr 0 [] — the over-rejection guard.
    UplcAst.Const.ProtoPair decoded = BuiltinCbor.decodeCborConstr(hex("d879 80"));
    assertEquals(
        0,
        ((UplcAst.Const.ProtoList) decoded.snd()).elements().size(),
        "an explicitly empty Constr field array must still decode");
  }

  @Test
  void anUnterminatedIndefiniteConstrFieldListIsRejected() {
    // d879 9f 01 — indefinite field array, one field, no break.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborConstr(hex("d879 9f 01")),
        "a Constr's indefinite field array must reach its break");
  }
}
