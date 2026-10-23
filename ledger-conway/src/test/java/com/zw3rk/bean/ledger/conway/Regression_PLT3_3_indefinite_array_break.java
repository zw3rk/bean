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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PLT3-3: {@code ScriptDataBuilder.pricesData}, {@code exUnitsData} and {@code thresholdsData} must
 * consume the closing {@code 0xff} break byte of indefinite-length CBOR arrays.
 *
 * <p>The rule: {@code PParamUpdateGrammar} permits indefinite-length arrays for {@code
 * pool_voting_thresholds} (key 25), {@code drep_voting_thresholds} (key 26) and the {@code
 * ex_unit_prices} / {@code ex_units} pairs. Before the fix the three helpers discarded the array
 * header and never consumed the break, leaving {@code 0xff} in the stream: on a definite outer
 * parameter map the next key read crashed with {@code CborException}, and on an indefinite outer
 * map the leftover break was mistaken for the map's own terminator, silently dropping every
 * parameter update after it from the Plutus V3 {@code ChangedParameters} script context.
 */
final class Regression_PLT3_3_indefinite_array_break {

  /** A ledger ratio {@code #6.30([num, den])}. */
  private static CborWriter ratio(int num, int den) {
    return new CborWriter().writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  /** An indefinite-length array of {@code count} {@code 1/2} ratios, closed by {@code 0xff}. */
  private static byte[] indefiniteRatios(int count) {
    CborWriter w = new CborWriter().beginIndefiniteArray();
    for (int k = 0; k < count; k++) {
      w.writeEncoded(ratio(1, 2).toByteArray());
    }
    return w.writeBreak().toByteArray();
  }

  /** A definite-length array of {@code count} {@code 1/2} ratios. */
  private static byte[] definiteRatios(int count) {
    CborWriter w = new CborWriter().writeArrayHeader(count);
    for (int k = 0; k < count; k++) {
      w.writeEncoded(ratio(1, 2).toByteArray());
    }
    return w.toByteArray();
  }

  /** Keys of the decoded {@code ChangedParameters} map, in order. */
  private static List<BigInteger> keysOf(byte[] changedParameters) {
    CborReader r = new CborReader(MemorySegment.ofArray(changedParameters));
    long n = r.readMapHeader();
    List<BigInteger> keys = new ArrayList<>();
    for (long k = 0; k < n; k++) {
      keys.add(r.readBigInteger());
      r.readRawItem(); // the value
    }
    return keys;
  }

  /**
   * (−) Indefinite thresholds on a definite outer map: the trailing parameter must survive. Before
   * the fix the unconsumed {@code 0xff} was read as the next key and decoding crashed.
   */
  @Test
  void indefiniteThresholdsLeaveTheTrailingParameterIntact() {
    byte[] update =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(25)
            .writeEncoded(indefiniteRatios(5))
            .writeUInt(0)
            .writeUInt(7)
            .toByteArray();
    byte[] context = assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(update));
    // Order-insensitive: entry sorting is PLT3-4's concern; here only survival matters.
    assertEquals(
        Set.of(BigInteger.valueOf(0), BigInteger.valueOf(25)), new HashSet<>(keysOf(context)));
  }

  /**
   * (−) Indefinite thresholds on an indefinite outer map: nothing after them may be dropped. Before
   * the fix the leftover break ended the outer map early and key 0 silently vanished.
   */
  @Test
  void indefiniteThresholdsDoNotTruncateAnIndefiniteParameterMap() {
    byte[] update =
        new CborWriter()
            .beginIndefiniteMap()
            .writeUInt(25)
            .writeEncoded(indefiniteRatios(5))
            .writeUInt(0)
            .writeUInt(7)
            .writeBreak()
            .toByteArray();
    byte[] context = assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(update));
    // Order-insensitive: entry sorting is PLT3-4's concern; here only survival matters.
    assertEquals(
        Set.of(BigInteger.valueOf(0), BigInteger.valueOf(25)), new HashSet<>(keysOf(context)));
  }

  /**
   * (−) Indefinite {@code ex_unit_prices} (key 19) and {@code ex_units} (key 20) consume their
   * breaks too; the trailing scalar still decodes.
   */
  @Test
  void indefinitePricesAndExUnitsLeaveTheTrailingParameterIntact() {
    byte[] prices =
        new CborWriter()
            .beginIndefiniteArray()
            .writeEncoded(ratio(1, 2).toByteArray())
            .writeEncoded(ratio(3, 4).toByteArray())
            .writeBreak()
            .toByteArray();
    byte[] exUnits =
        new CborWriter()
            .beginIndefiniteArray()
            .writeUInt(100)
            .writeUInt(200)
            .writeBreak()
            .toByteArray();
    byte[] update =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(19)
            .writeEncoded(prices)
            .writeUInt(20)
            .writeEncoded(exUnits)
            .writeUInt(0)
            .writeUInt(7)
            .toByteArray();
    byte[] context = assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(update));
    assertEquals(
        Set.of(BigInteger.valueOf(0), BigInteger.valueOf(19), BigInteger.valueOf(20)),
        new HashSet<>(keysOf(context)));
  }

  /**
   * (+) Definite arrays decode exactly as before: the break handling only fires on indefinite
   * headers, so this passed before the fix too.
   */
  @Test
  void definiteArraysAreUnchanged() {
    byte[] update =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(25)
            .writeEncoded(definiteRatios(5))
            .writeUInt(0)
            .writeUInt(7)
            .toByteArray();
    byte[] context = assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(update));
    // Order-insensitive: entry sorting is PLT3-4's concern; here only survival matters.
    assertEquals(
        Set.of(BigInteger.valueOf(0), BigInteger.valueOf(25)), new HashSet<>(keysOf(context)));
    byte[] indefinite =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(25)
            .writeEncoded(indefiniteRatios(5))
            .toByteArray();
    assertArrayEquals(
        ScriptDataBuilder.changedParameters(
            new CborWriter()
                .writeMapHeader(1)
                .writeUInt(25)
                .writeEncoded(definiteRatios(5))
                .toByteArray()),
        assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(indefinite)),
        "definite and indefinite thresholds of the same ratios encode identically");
  }
}
