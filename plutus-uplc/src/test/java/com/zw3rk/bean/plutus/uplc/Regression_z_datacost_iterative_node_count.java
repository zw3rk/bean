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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Z-DATACOST (+ Z-SKIPCBOR): {@link ExMemory#dataNodeCount} must walk {@code Data} in one linear
 * cursor pass without per-child {@code skipCborValue} + {@code Arrays.copyOfRange} quadratic
 * re-decoding, and {@link BuiltinCbor#skipCborValue} must reject out-of-bounds definite array/map
 * lengths (including {@code len >= 2^62}, where {@code len * 2} overflows signed {@code long}).
 */
final class Regression_z_datacost_iterative_node_count {

  private static byte[] nestedList(int depth) {
    byte[] b = new byte[depth + 1];
    for (int i = 0; i < depth; i++) {
      b[i] = (byte) 0x81; // array(1)
    }
    b[depth] = 0x00; // integer 0
    return b;
  }

  private static byte[] nestedMap(int depth) {
    byte[] b = new byte[2 * depth + 1];
    for (int i = 0; i < depth; i++) {
      b[2 * i] = (byte) 0xA1; // map(1)
      b[2 * i + 1] = 0x00; // key: integer 0
    }
    b[2 * depth] = 0x00; // innermost value: integer 0
    return b;
  }

  private static byte[] nestedConstr(int depth) {
    byte[] b = new byte[3 * depth + 1];
    for (int i = 0; i < depth; i++) {
      b[3 * i] = (byte) 0xD8;
      b[3 * i + 1] = (byte) 0x79; // tag 121 (Constr 0)
      b[3 * i + 2] = (byte) 0x81; // 1 field
    }
    b[3 * depth] = 0x00; // integer 0
    return b;
  }

  @Test
  void dataNodeCountOnDepth1000ListMapAndConstrIsExactLinearAndUnder50ms() {
    int depth = 1_000;
    byte[] list = nestedList(depth);
    byte[] map = nestedMap(depth);
    byte[] constr = nestedConstr(depth);

    // Warm up class loading / JIT before timing the depth-1000 measure.
    assertEquals(2L, ExMemory.dataNodeCount(nestedList(1)));
    assertEquals(3L, ExMemory.dataNodeCount(nestedMap(1)));
    assertEquals(2L, ExMemory.dataNodeCount(nestedConstr(1)));

    long[] walkNodes = new long[1];
    BuiltinCbor.walkNodes = walkNodes;
    long listCount;
    long mapCount;
    long constrCount;
    long elapsedNanos;
    try {
      long t0 = System.nanoTime();
      listCount = ExMemory.dataNodeCount(list);
      mapCount = ExMemory.dataNodeCount(map);
      constrCount = ExMemory.dataNodeCount(constr);
      elapsedNanos = System.nanoTime() - t0;
    } finally {
      BuiltinCbor.walkNodes = null;
    }

    assertEquals(depth + 1L, listCount, "depth-1000 nested list node count");
    assertEquals(2L * depth + 1L, mapCount, "depth-1000 nested 1-entry map node count");
    assertEquals(depth + 1L, constrCount, "depth-1000 nested Constr node count");

    long expectedTotalNodes = (depth + 1L) + (2L * depth + 1L) + (depth + 1L);
    assertEquals(
        expectedTotalNodes,
        walkNodes[0],
        "one-pass dataNodeCount must visit each Data node exactly once (no quadratic"
            + " skipCborValue)");

    long elapsedMs = elapsedNanos / 1_000_000L;
    assertTrue(
        elapsedMs < 50,
        "depth-1000 list/map/constr dataNodeCount must complete in < 50 ms, took "
            + elapsedMs
            + " ms");
  }

  @Test
  void skipCborValueRejectsMapLengthTwoToThe62WithoutSignedOverflow() {
    // 0xbb = map with 8-byte uint64 length; 0x4000_0000_0000_0000 = 1L << 62.
    // Pre-fix: len * 2 overflowed signed long to Long.MIN_VALUE, so the loop ran 0 times
    // instead of rejecting the out-of-bounds map length.
    byte[] mapWithLen2To62 =
        new byte[] {
          (byte) 0xBB, 0x40, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x02,
        };
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.skipCborValue(mapWithLen2To62, new int[] {0}));

    // Also guard negative (unsigned >= 2^63) and truncated definite array/map lengths.
    byte[] arrayOutOfBounds = new byte[] {(byte) 0x98, 0x10, 0x01};
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.skipCborValue(arrayOutOfBounds, new int[] {0}));
  }

  // ---- reference equivalence against the pre-fix recursive definition ----

  private static long referenceNodeCount(byte[] cbor, int depth) {
    return switch (Builtins.classifyData(cbor)) {
      case 4, 5 -> 1;
      case 3 -> {
        long n = 1;
        for (var e : Builtins.decodeCborList(cbor).elements()) {
          n += referenceNodeCount(((UplcAst.Const.DataValue) e).cbor(), depth + 1);
        }
        yield n;
      }
      case 2 -> {
        long n = 1;
        for (var e : Builtins.decodeCborMap(cbor).elements()) {
          var p = (UplcAst.Const.ProtoPair) e;
          n +=
              referenceNodeCount(((UplcAst.Const.DataValue) p.fst()).cbor(), depth + 1)
                  + referenceNodeCount(((UplcAst.Const.DataValue) p.snd()).cbor(), depth + 1);
        }
        yield n;
      }
      case 1 -> {
        long n = 1;
        var fields = (UplcAst.Const.ProtoList) Builtins.decodeCborConstr(cbor).snd();
        for (var e : fields.elements()) {
          n += referenceNodeCount(((UplcAst.Const.DataValue) e).cbor(), depth + 1);
        }
        yield n;
      }
      default -> 1;
    };
  }

  private static void genRandomData(Random r, ByteArrayOutputStream o, int budget) {
    int kind = budget <= 0 ? r.nextInt(2) : r.nextInt(5);
    switch (kind) {
      case 0 -> { // I
        o.write(r.nextInt(24));
      }
      case 1 -> { // B
        byte[] b = new byte[r.nextInt(8)];
        r.nextBytes(b);
        o.write(0x40 | b.length);
        o.writeBytes(b);
      }
      case 2 -> { // List
        int n = r.nextInt(4);
        boolean indef = r.nextBoolean();
        o.write(indef ? 0x9F : (0x80 | n));
        for (int i = 0; i < n; i++) {
          genRandomData(r, o, budget - 1);
        }
        if (indef) {
          o.write(0xFF);
        }
      }
      case 3 -> { // Map
        int n = r.nextInt(3);
        boolean indef = r.nextBoolean();
        o.write(indef ? 0xBF : (0xA0 | n));
        for (int i = 0; i < 2 * n; i++) {
          genRandomData(r, o, budget - 1);
        }
        if (indef) {
          o.write(0xFF);
        }
      }
      default -> { // Constr
        int form = r.nextInt(3);
        if (form == 0) {
          o.write(0xD8);
          o.write(121 + r.nextInt(7));
        } else if (form == 1) {
          int tag = 1280 + r.nextInt(121);
          o.write(0xD9);
          o.write((tag >> 8) & 0xFF);
          o.write(tag & 0xFF);
        } else {
          o.write(0xD8);
          o.write(102);
          boolean indefWrapper = r.nextBoolean();
          o.write(indefWrapper ? 0x9F : 0x82);
          o.write(r.nextInt(24));
          int n = r.nextInt(3);
          o.write(0x80 | n);
          for (int i = 0; i < n; i++) {
            genRandomData(r, o, budget - 1);
          }
          if (indefWrapper) {
            o.write(0xFF);
          }
          return;
        }
        int n = r.nextInt(3);
        boolean indef = r.nextBoolean();
        o.write(indef ? 0x9F : (0x80 | n));
        for (int i = 0; i < n; i++) {
          genRandomData(r, o, budget - 1);
        }
        if (indef) {
          o.write(0xFF);
        }
      }
    }
  }

  @Test
  void iterativeDataNodeCountAgreesWithReferenceOnRandomData() {
    Random r = new Random(0xDA7AC057L);
    for (int i = 0; i < 5_000; i++) {
      ByteArrayOutputStream o = new ByteArrayOutputStream();
      genRandomData(r, o, 4);
      byte[] d = o.toByteArray();
      assertEquals(referenceNodeCount(d, 0), ExMemory.dataNodeCount(d));
    }
  }
}
