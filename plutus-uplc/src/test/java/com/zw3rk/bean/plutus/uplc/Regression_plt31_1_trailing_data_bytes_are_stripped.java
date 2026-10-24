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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLT31-1 — a Flat {@code con data} constant may carry trailing bytes after its first valid CBOR
 * {@code Data} item (the decoder tolerates them, matching {@code FlatViaSerialise} / {@code
 * Codec.Serialise.deserialiseOrFail}). Constructing {@code Constr}, {@code Map} and {@code List}
 * values from such a {@code DataValue} must copy only the first item: the tail must not leak in as
 * extra elements.
 *
 * <p>{@code 01 02} below is {@code I 1} followed by a trailing {@code 02}; every destructured
 * result must see the single semantic {@code I 1} only.
 */
final class Regression_plt31_1_trailing_data_bytes_are_stripped {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  private static UplcAst.Const.DataValue trailing() {
    return new UplcAst.Const.DataValue(hex("01 02"));
  }

  private static UplcAst.Const.DataValue clean(int value) {
    return new UplcAst.Const.DataValue(BuiltinCbor.encodeCborInteger(BigInteger.valueOf(value)));
  }

  private static BigInteger intOf(UplcAst.Const c) {
    return BuiltinCbor.decodeCborInteger(((UplcAst.Const.DataValue) c).cbor());
  }

  // ── firstItemLength ──────────────────────────────────────────────────────────

  @Test
  void firstItemLengthStopsAfterTheFirstItem() {
    assertEquals(1, BuiltinCbor.firstItemLength(hex("01 02")));
    assertEquals(1, BuiltinCbor.firstItemLength(hex("01")));
    assertEquals(4, BuiltinCbor.firstItemLength(hex("d8 79 81 01 02")));
  }

  // ── listData / unListData ────────────────────────────────────────────────────

  @Test
  void cleanListElementsStillRoundTrip() {
    UplcAst.Const built =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.LIST_DATA,
            List.of(new UplcAst.Const.ProtoList(List.of(clean(1), clean(2)))));
    UplcAst.Const back =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_LIST_DATA, List.of(built));
    var elems = ((UplcAst.Const.ProtoList) back).elements();
    assertEquals(2, elems.size());
    assertEquals(BigInteger.ONE, intOf(elems.get(0)));
    assertEquals(BigInteger.TWO, intOf(elems.get(1)));
  }

  @Test
  void trailingBytesDoNotLeakIntoAConstructedList() {
    UplcAst.Const built =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.LIST_DATA,
            List.of(new UplcAst.Const.ProtoList(List.of(trailing()))));
    assertArrayEquals(
        hex("9f 01 ff"),
        ((UplcAst.Const.DataValue) built).cbor(),
        "only the first item (I 1) may be spliced into the list");
    UplcAst.Const back =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_LIST_DATA, List.of(built));
    var elems = ((UplcAst.Const.ProtoList) back).elements();
    assertEquals(1, elems.size(), "the trailing 02 must not destructure as a second element");
    assertEquals(BigInteger.ONE, intOf(elems.get(0)));
  }

  // ── constrData / unConstrData ────────────────────────────────────────────────

  @Test
  void cleanConstrFieldsStillRoundTrip() {
    UplcAst.Const built =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.CONSTR_DATA,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.ZERO),
                new UplcAst.Const.ProtoList(List.of(clean(1)))));
    UplcAst.Const back =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(built));
    var pair = (UplcAst.Const.ProtoPair) back;
    assertEquals(BigInteger.ZERO, ((UplcAst.Const.IntegerValue) pair.fst()).value());
    var fields = ((UplcAst.Const.ProtoList) pair.snd()).elements();
    assertEquals(1, fields.size());
    assertEquals(BigInteger.ONE, intOf(fields.get(0)));
  }

  @Test
  void trailingBytesDoNotLeakIntoAConstructedConstr() {
    UplcAst.Const built =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.CONSTR_DATA,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.ZERO),
                new UplcAst.Const.ProtoList(List.of(trailing()))));
    assertArrayEquals(
        hex("d8 79 81 01"),
        ((UplcAst.Const.DataValue) built).cbor(),
        "only the first item (I 1) may be spliced into the constr fields");
    UplcAst.Const back =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(built));
    var fields = ((UplcAst.Const.ProtoList) ((UplcAst.Const.ProtoPair) back).snd()).elements();
    assertEquals(1, fields.size());
    assertEquals(BigInteger.ONE, intOf(fields.get(0)));
  }

  // ── mapData / unMapData ──────────────────────────────────────────────────────

  @Test
  void cleanMapPairsStillRoundTrip() {
    UplcAst.Const built =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MAP_DATA,
            List.of(
                new UplcAst.Const.ProtoList(
                    List.of(new UplcAst.Const.ProtoPair(clean(1), clean(2))))));
    UplcAst.Const back =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_MAP_DATA, List.of(built));
    var pairs = ((UplcAst.Const.ProtoList) back).elements();
    assertEquals(1, pairs.size());
    var pair = (UplcAst.Const.ProtoPair) pairs.get(0);
    assertEquals(BigInteger.ONE, intOf(pair.fst()));
    assertEquals(BigInteger.TWO, intOf(pair.snd()));
  }

  @Test
  void trailingBytesDoNotLeakIntoAConstructedMap() {
    var key = new UplcAst.Const.DataValue(hex("01 02"));
    var value = new UplcAst.Const.DataValue(hex("03 04"));
    UplcAst.Const built =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MAP_DATA,
            List.of(new UplcAst.Const.ProtoList(List.of(new UplcAst.Const.ProtoPair(key, value)))));
    assertArrayEquals(
        hex("a1 01 03"),
        ((UplcAst.Const.DataValue) built).cbor(),
        "only the first items (I 1, I 3) may be spliced into the map");
    UplcAst.Const back =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_MAP_DATA, List.of(built));
    var pairs = ((UplcAst.Const.ProtoList) back).elements();
    assertEquals(1, pairs.size());
    var pair = (UplcAst.Const.ProtoPair) pairs.get(0);
    assertEquals(BigInteger.ONE, intOf(pair.fst()));
    assertEquals(BigInteger.valueOf(3), intOf(pair.snd()));
  }
}
