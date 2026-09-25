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

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * P-EQ instrument (default off; set {@code BEAN_MEASURE_EQUALSDATA=true}). Times the two phases of
 * an {@code equalsData} application on nested {@code Data} of growing depth: the cost measure
 * ({@link ExMemory#dataSize}, charged before the builtin runs) and the comparison itself ({@link
 * BuiltinData#equalsData}). Prints one line per depth; asserts nothing, since wall-clock is not a
 * test oracle. The shape is the one the review names: a single-element list nested {@code depth}
 * times, the deepest a byte budget allows.
 */
final class EqualsDataScalingMeasurement {

  /** {@code depth} nested one-element indefinite lists around the integer 0, as Plutus encodes. */
  static byte[] nestedList(int depth) {
    byte[] b = new byte[2 * depth + 1];
    for (int i = 0; i < depth; i++) {
      b[i] = (byte) 0x9f;
      b[2 * depth - i] = (byte) 0xff;
    }
    b[depth] = 0x00;
    return b;
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "BEAN_MEASURE_EQUALSDATA", matches = "true")
  void measure() {
    for (int depth : new int[] {500, 1_000, 2_000, 4_000, 8_000}) {
      byte[] a = nestedList(depth);
      byte[] b = nestedList(depth);
      long sizeNs = Long.MAX_VALUE;
      long eqNs = Long.MAX_VALUE;
      for (int round = 0; round < 5; round++) {
        long t0 = System.nanoTime();
        DeepStack.run("measure-size", () -> ExMemory.dataSize(a) + ExMemory.dataSize(b));
        long t1 = System.nanoTime();
        DeepStack.run(
            "measure-eq",
            () ->
                BuiltinData.equalsData(
                    List.of(new UplcAst.Const.DataValue(a), new UplcAst.Const.DataValue(b))));
        long t2 = System.nanoTime();
        sizeNs = Math.min(sizeNs, t1 - t0);
        eqNs = Math.min(eqNs, t2 - t1);
      }
      System.out.printf(
          "P-EQ-MEASURE depth=%d bytes=%d dataSize=%.3fms equalsData=%.3fms%n",
          depth, a.length, sizeNs / 1e6, eqNs / 1e6);
    }
  }
}
