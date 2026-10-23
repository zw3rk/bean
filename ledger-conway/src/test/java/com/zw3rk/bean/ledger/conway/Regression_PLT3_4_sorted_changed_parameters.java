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
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLT3-4: {@code ScriptDataBuilder.changedParameters} sorts entries by ascending parameter tag and
 * {@code costModelsData} sorts languages by ascending language key; {@code paramValue} covers the
 * Peras non-integer keys 50, 53 and 54.
 *
 * <p>The rule, cardano-ledger {@code Cardano/Ledger/Conway/PParams.hs}: {@code ChangedParameters}
 * is emitted in fixed ascending {@code eraPParams} tag order and {@code CostModels} is a map keyed
 * by ascending {@code Language}, regardless of the wire order of the {@code protocol_param_update}
 * map. Before the fix bean preserved wire order, so a proposal whose keys were not sorted ascending
 * evaluated Phase-2 scripts against a different script context than {@code cardano-node}. Before
 * the fix the Peras keys fell into the scalar {@code default} arm and threw ({@code readBigInteger}
 * on a tagged ratio), failing Phase-2 on proposals the network accepts.
 */
final class Regression_PLT3_4_sorted_changed_parameters {

  /** A ledger ratio {@code #6.30([num, den])}. */
  private static byte[] ratio(int num, int den) {
    return new CborWriter()
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(num)
        .writeUInt(den)
        .toByteArray();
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

  /** Language keys of the decoded {@code cost_models} value, in order. */
  private static List<BigInteger> costModelLangsOf(byte[] changedParameters) {
    CborReader r = new CborReader(MemorySegment.ofArray(changedParameters));
    assertEquals(1, r.readMapHeader());
    r.readBigInteger(); // the parameter tag (18)
    long langs = r.readMapHeader();
    List<BigInteger> keys = new ArrayList<>();
    for (long k = 0; k < langs; k++) {
      keys.add(r.readBigInteger());
      r.readRawItem(); // the cost vector
    }
    return keys;
  }

  /** A single-parameter update for a scalar key. */
  private static byte[] scalarUpdate(int key, long value) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeUInt(value).toByteArray();
  }

  /**
   * (−) Reverse wire order encodes exactly like ascending wire order. Before the fix the map
   * preserved wire order and the two encodings differed.
   */
  @Test
  void reverseWireOrderEncodesLikeAscendingOrder() {
    byte[] ascending =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeUInt(7)
            .writeUInt(1)
            .writeUInt(8)
            .toByteArray();
    byte[] descending =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(1)
            .writeUInt(8)
            .writeUInt(0)
            .writeUInt(7)
            .toByteArray();
    assertArrayEquals(
        assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(ascending)),
        assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(descending)));
    assertEquals(
        List.of(BigInteger.ZERO, BigInteger.ONE),
        keysOf(ScriptDataBuilder.changedParameters(descending)));
  }

  /**
   * (−) Cost-model languages encode in ascending order whatever the wire order. Before the fix wire
   * order was preserved.
   */
  @Test
  void costModelLanguagesEncodeInAscendingOrder() {
    byte[] wire102 =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeMapHeader(3)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeUInt(11)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeUInt(10)
            .writeUInt(2)
            .writeArrayHeader(1)
            .writeUInt(12)
            .toByteArray();
    byte[] wire021 =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(18)
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeUInt(10)
            .writeUInt(2)
            .writeArrayHeader(1)
            .writeUInt(12)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeUInt(11)
            .toByteArray();
    assertArrayEquals(
        assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(wire021)),
        assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(wire102)));
    assertEquals(
        List.of(BigInteger.ZERO, BigInteger.ONE, BigInteger.TWO),
        costModelLangsOf(ScriptDataBuilder.changedParameters(wire102)));
  }

  /** (−) The Peras interval keys 50 and 54 encode exactly like the other interval keys. */
  @Test
  void perasIntervalKeysEncodeAsRatios() {
    byte[] reference =
        new CborWriter().writeMapHeader(1).writeUInt(33).writeEncoded(ratio(3, 4)).toByteArray();
    for (int key : new int[] {50, 54}) {
      byte[] update =
          new CborWriter().writeMapHeader(1).writeUInt(key).writeEncoded(ratio(3, 4)).toByteArray();
      assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(update), "key " + key);
      assertArrayEquals(
          soleValueOf(ScriptDataBuilder.changedParameters(reference)),
          soleValueOf(ScriptDataBuilder.changedParameters(update)),
          "key " + key + " must encode exactly like the other interval parameters");
    }
  }

  /**
   * (−) Peras key 53 ({@code StrictMaybe Word32}): {@code null} encodes as {@code Nothing} ({@code
   * Constr 1 []}), a uint as {@code Just I} ({@code Constr 0 [I]}). Before the fix both threw in
   * the scalar default arm.
   */
  @Test
  void perasBootstrapRoundEncodesAsStrictMaybeWord() {
    byte[] nullUpdate = new CborWriter().writeMapHeader(1).writeUInt(53).writeNull().toByteArray();
    assertArrayEquals(
        ScriptDataBuilder.nothing(),
        soleValueOf(assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(nullUpdate))));
    byte[] uintUpdate =
        new CborWriter().writeMapHeader(1).writeUInt(53).writeUInt(42).toByteArray();
    assertArrayEquals(
        ScriptDataBuilder.just(ScriptDataBuilder.iBig(BigInteger.valueOf(42))),
        soleValueOf(assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(uintUpdate))));
  }

  /** (+) An already-sorted scalar update is byte-identical before and after the fix. */
  @Test
  void sortedScalarUpdateIsUnchanged() {
    byte[] update =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeUInt(7)
            .writeUInt(1)
            .writeUInt(8)
            .toByteArray();
    assertEquals(
        List.of(BigInteger.ZERO, BigInteger.ONE),
        keysOf(assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(update))));
    assertDoesNotThrow(() -> ScriptDataBuilder.changedParameters(scalarUpdate(34, 5)));
  }

  /** The VALUE of the single entry of a one-parameter {@code ChangedParameters} map. */
  private static byte[] soleValueOf(byte[] changedParameters) {
    CborReader r = new CborReader(MemorySegment.ofArray(changedParameters));
    assertEquals(1, r.readMapHeader(), "expected a one-parameter ChangedParameters map");
    r.readRawItem(); // the I tag
    return r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
  }
}
