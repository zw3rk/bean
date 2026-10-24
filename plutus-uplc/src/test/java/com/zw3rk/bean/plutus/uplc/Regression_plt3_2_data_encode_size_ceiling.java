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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLT3-2 — {@code constrData}, {@code mapData} and {@code listData} cost a constant ~32 {@code
 * ExMemory} words upstream (Haskell's {@code Data} AST shares child pointers without serialising),
 * but bean eagerly flattened and copied every child's CBOR {@code byte[]} on each call while
 * accumulating the length in an unchecked {@code int}. Twenty-four doublings of {@code
 * listData(mkCons(x, mkCons(x, nil)))} therefore allocated &gt;512&nbsp;MiB for ~0.27% of the
 * memory budget ({@code OutOfMemoryError}), and 31 doublings overflowed the {@code int} total into
 * {@code NegativeArraySizeException}.
 *
 * <p>Oracle: checked length arithmetic plus a hard per-{@code DataValue} ceiling ({@code CEILING})
 * throwing {@code CekMachine.CekException} keeps every constructor call bounded while valid scripts
 * keep working.
 */
final class Regression_plt3_2_data_encode_size_ceiling {

  /** Pinned spec ceiling: {@code CEILING = 2 * 1024 * 1024}. */
  private static final int CEILING = 2 * 1024 * 1024;

  private static UplcAst.Const.DataValue bigData(int bytes) {
    // PLT31-1: constructors measure only the first CBOR Data item, so the probe must be a valid
    // large item (a definite bytestring) rather than raw zero bytes (which decode as a 1-byte
    // integer followed by a trailing tail that is now stripped).
    return new UplcAst.Const.DataValue(BuiltinCbor.encodeCborByteString(new byte[bytes]));
  }

  private static UplcAst.Const.ProtoList dataList(UplcAst.Const... elems) {
    return new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(elems));
  }

  @Test
  void listEncodingBeyondCeilingThrowsCek() {
    int each = CEILING / 2 + 1;
    var list = dataList(bigData(each), bigData(each));
    assertThrows(
        CekMachine.CekException.class,
        () -> BuiltinCbor.encodeCborList(list),
        "a listData encoding beyond the ceiling must throw CekException, not OOM");
  }

  @Test
  void mapEncodingBeyondCeilingThrowsCek() {
    int each = CEILING / 4 + 1;
    var pairs =
        List.of(
            new UplcAst.Const.ProtoPair(bigData(each), bigData(each)),
            new UplcAst.Const.ProtoPair(bigData(each), bigData(each)));
    assertThrows(
        CekMachine.CekException.class,
        () -> BuiltinCbor.encodeCborMap(pairs),
        "a mapData encoding beyond the ceiling must throw CekException, not OOM");
  }

  @Test
  void constrEncodingBeyondCeilingThrowsCek() {
    int each = CEILING / 2 + 1;
    var args = dataList(bigData(each), bigData(each));
    assertThrows(
        CekMachine.CekException.class,
        () -> BuiltinCbor.encodeCborConstr(BigInteger.ZERO, args),
        "a constrData encoding beyond the ceiling must throw CekException, not OOM");
  }

  @Test
  void repeatedListDataDoublingThrowsCekInsteadOfOom() {
    // The attack shape from the audit: doubling listData(x=[x, x]) must hit the ceiling as a
    // script failure long before heap exhaustion. Cap the loop so the pre-fix code fails the
    // test by completing (no CekException) instead of by exhausting the test heap.
    UplcAst.Const x = new UplcAst.Const.DataValue(new byte[] {0x00});
    for (int depth = 0; depth < 25; depth++) {
      var list = dataList((UplcAst.Const.DataValue) x, (UplcAst.Const.DataValue) x);
      try {
        x = new UplcAst.Const.DataValue(BuiltinCbor.encodeCborList(list));
      } catch (CekMachine.CekException expected) {
        return;
      }
    }
    fail("repeated listData doubling must throw CekException before 25 doublings");
  }

  @Test
  void smallEncodingsStillWork() {
    var i0 = new UplcAst.Const.DataValue(new byte[] {0x00});
    // List [I 0]: indefinite array 0x9f, item 0x00, break 0xff.
    assertArrayEquals(
        new byte[] {(byte) 0x9f, 0x00, (byte) 0xff}, BuiltinCbor.encodeCborList(dataList(i0)));
    // Empty map: major type 5, length 0.
    assertArrayEquals(new byte[] {(byte) 0xa0}, BuiltinCbor.encodeCborMap(List.of()));
    // Constr 0 []: tag 121, empty array.
    assertArrayEquals(
        new byte[] {(byte) 0xd8, 0x79, (byte) 0x80},
        BuiltinCbor.encodeCborConstr(BigInteger.ZERO, dataList()));
  }
}
