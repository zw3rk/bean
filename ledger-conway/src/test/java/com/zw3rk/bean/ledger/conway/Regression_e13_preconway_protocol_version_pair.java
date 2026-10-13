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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>E13</b>): the {@code protocol_version} of a pre-Conway update (key 14) was
 * read as an array header and two unsigned integers. The length of the array was not compared with
 * two and the break of an indefinite array was not read.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: key 14 is {@code ppProtocolVersion}
 * ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:474-481}), read by {@code
 * decodeProtVer} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:254-264}), which
 * is {@code decCBOR} of {@code ProtVer}: {@code deriving (DecCBOR) via (CBORGroup ProtVer)} ({@code
 * :212-215}), a group of two, the major then the minor ({@code :242-245}). {@code CBORGroup} is
 * {@code decodeRecordNamed "CBORGroup"} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Group.hs:27-35}), and {@code
 * decodeRecordNamed} is {@code decodeListLikeT}: a list header in either length form, the fields,
 * then the declared length equal to the group's ({@code matchSize}) or the break ({@code
 * Decoding/Decoder.hs:644-658, :690-699, :1358-1366}). So a protocol version is {@code [major,
 * minor]} or {@code [_ major, minor]}. It is not a {@code RecD} record: the header-first form
 * {@code 9f ff major minor} is not one.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: key 14 is read with {@code From}, the same
 * {@code decCBOR} ({@code Shelley/PParams.hs:457-463}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:245-264}; {@code
 * BaseTypes.hs:209-212, :239-248}; {@code Group.hs:27-35}; {@code Decoding/Decoder.hs:619-633,
 * :665-674, :1235-1243}). The two revisions differ in the two terms (the pin bounds the major by
 * the era and reads the minor as a {@code Word32}; the tag reads the minor as a {@code Natural}
 * below decoder version 12). The terms are not this rule and these tests use none that the two
 * revisions read differently.
 */
final class Regression_e13_preconway_protocol_version_pair {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  private static ParamValue.ProtocolVersion version(String updateHex) {
    return (ParamValue.ProtocolVersion) decode(updateHex).value(14).orElseThrow();
  }

  private static void assertRefused(String updateHex) {
    assertThrows(RuntimeException.class, () -> decode(updateHex), updateHex);
  }

  // ---- fails before the fix: accepted what is not a pair -------------------------------------

  /** A definite list of three or more terms is not the group of two ({@code matchSize}). */
  @Test
  void aLongerDefiniteListIsRefused() {
    assertRefused("a10e83070000"); // {14: [7, 0, 0]}
    assertRefused("a10e8407000000"); // {14: [7, 0, 0, 0]}
  }

  /**
   * A definite list of one term: the bytes after it are not its minor. {@code a2 0e 81 07 | 00 05 |
   * 0a} was read as {@code {14: [7, 0], 5: 10}}.
   */
  @Test
  void aShorterDefiniteListIsRefused() {
    assertRefused("a20e810700050a");
  }

  /** An indefinite list with a third term before the break ("Excess terms in array"). */
  @Test
  void anIndefiniteListWithAThirdTermIsRefused() {
    assertRefused("a10e9f070000ff"); // {14: [_ 7, 0, 0]}
  }

  /** The update is refused as a whole: no sibling field of the map is returned. */
  @Test
  void theBodyCarryingALongerVersionDoesNotDecode() {
    // {6: [{h'aa…' (28 bytes): {0: 44, 14: [7, 0, 0]}}, 5]}
    byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + "a200182c0e83070000" + "05");
    assertThrows(RuntimeException.class, () -> UpdateProposals.fromTxBody(body));
  }

  // ---- fails before the fix: the indefinite form, which is a protocol version ----------------

  /** {@code {14: [_ 7, 0], 0: 5}}: the break ends the version and the next key is read. */
  @Test
  void theBreakEndsTheVersionAndTheNextKeyIsRead() {
    ParamsUpdate update = decode("a20e9f0700ff0005");
    assertEquals(Set.of(0, 14), update.fields().keySet());
    ParamValue.ProtocolVersion version =
        (ParamValue.ProtocolVersion) update.value(14).orElseThrow();
    assertEquals(7L, version.major());
    assertEquals(0L, version.minor());
    assertArrayEquals(HEX.parseHex("9f0700ff"), version.raw());
    assertEquals(5L, ((ParamValue.Uint) update.value(0).orElseThrow()).value());
  }

  /** {@code {14: [_ 7, 0]}}: the stored value is the whole item, its break included. */
  @Test
  void theIndefiniteVersionHoldsItsBreak() {
    ParamValue.ProtocolVersion version = version("a10e9f0700ff");
    assertEquals(7L, version.major());
    assertEquals(0L, version.minor());
    assertArrayEquals(HEX.parseHex("9f0700ff"), version.raw());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** {@code [7, 0]} decodes as before, alone, before a sibling, and under a wider list header. */
  @Test
  void theDefinitePairStillDecodes() {
    ParamValue.ProtocolVersion alone = version("a10e820700");
    assertEquals(7L, alone.major());
    assertEquals(0L, alone.minor());
    assertArrayEquals(HEX.parseHex("820700"), alone.raw());

    ParamsUpdate withSibling = decode("a20e8207000005"); // {14: [7, 0], 0: 5}
    assertEquals(Set.of(0, 14), withSibling.fields().keySet());
    assertEquals(7L, ((ParamValue.ProtocolVersion) withSibling.value(14).orElseThrow()).major());

    // 98 02: the length of two in a one-byte argument (cborg's decodeListLenOrIndef takes it).
    ParamValue.ProtocolVersion wideHeader = version("a10e98020801");
    assertEquals(8L, wideHeader.major());
    assertEquals(1L, wideHeader.minor());
    assertArrayEquals(HEX.parseHex("98020801"), wideHeader.raw());
  }

  /** What was refused before stays refused: no list, a missing minor, the header-first form. */
  @Test
  void whatIsNotAListOfTwoStaysRefused() {
    assertRefused("a10e07"); // {14: 7}
    assertRefused("a10e8107"); // {14: [7]} and nothing after it
    assertRefused("a10e9f07ff"); // {14: [_ 7]}
    assertRefused("a10e9fff0700"); // {14: 9f ff 7 0}: a ProtVer is not a RecD record
  }

  /**
   * The value kept for the indefinite form is written to the two version slots of a pre-Conway
   * parameter array as the definite form is: the major and the minor, and no slot more or less.
   */
  @Test
  void theIndefiniteVersionIsEnactedAsItsTwoTerms() {
    byte[] shelleyArray = HEX.parseHex("92" + "00".repeat(18)); // 18 slots, all zero
    for (String update : new String[] {"a10e9f0702ff", "a10e820702"}) { // [_ 7, 2] and [7, 2]
      byte[] applied =
          Enact.applyPreConwayUpdateInShape(shelleyArray, Map.of(14, version(update).raw()))
              .pparamsArray();
      CborReader r = new CborReader(MemorySegment.ofArray(applied));
      assertEquals(18L, r.readArrayHeader(), update);
      for (int slot = 0; slot < 18; slot++) {
        String expected = slot == 14 ? "07" : slot == 15 ? "02" : "00";
        byte[] item = CborSegments.bytes(r.readRawItem());
        assertArrayEquals(HEX.parseHex(expected), item, update + " slot " + slot);
      }
    }
  }
}
