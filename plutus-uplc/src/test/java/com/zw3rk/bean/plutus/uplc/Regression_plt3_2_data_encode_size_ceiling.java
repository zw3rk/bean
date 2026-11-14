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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * <p>Oracle, superseded by HC9 (owner decision 2026-11-15, option c): the 2 MiB ceiling this test
 * once pinned rejected budget-legal scripts upstream runs. The container builtins now build
 * structure-sharing nodes that never encode (O(1) per call, as upstream), so the doubling attack
 * allocates nothing proportional to the value; an encoding is produced only after a
 * size-proportional charge. The encoder keeps its checked {@code int} length arithmetic.
 */
final class Regression_plt3_2_data_encode_size_ceiling {

  private static UplcAst.Const.DataValue bigData(int bytes) {
    // PLT31-1: constructors measure only the first CBOR Data item, so the probe must be a valid
    // large item (a definite bytestring) rather than raw zero bytes.
    return new UplcAst.Const.DataValue(BuiltinCbor.encodeCborByteString(new byte[bytes]));
  }

  private static UplcAst.Const.ProtoList dataList(UplcAst.Const... elems) {
    return new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(elems));
  }

  @Test
  void repeatedListDataDoublingStaysConstantMemory() {
    // The attack shape from the audit, now through the builtin: 64 doublings of x = [x, x] would
    // be 2^64 bytes eagerly; as nodes nothing is encoded.
    UplcAst.Const x = new UplcAst.Const.DataValue(new byte[] {0x00});
    for (int depth = 0; depth < 64; depth++) {
      x = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.LIST_DATA, List.of(dataList(x, x)));
    }
    var d = (UplcAst.Const.DataValue) x;
    assertTrue(d.isNode());
    assertNull(d.encodedOrNull());
  }

  @Test
  void encodingsBeyondTheFormerCeilingAreProduced() {
    int each = 1024 * 1024 + 1;
    var list = dataList(bigData(each), bigData(each));
    // 0x9f, two (5-byte head + payload) items, 0xff.
    assertEquals(2 + 2 * (5 + each), BuiltinCbor.encodeCborList(list).length);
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
