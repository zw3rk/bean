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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD171: {@code CatchUpParityRun} indexed the block list with {@code faultAt} before checking it, so
 * an out-of-range {@code --fault} index died with an {@link IndexOutOfBoundsException}. (+) an
 * in-range index tampers the first block that can carry the fault. (-) an out-of-range index is a
 * clear {@link IllegalArgumentException}.
 */
final class Regression_zd171_parity_fault_index_is_checked {

  private static List<byte[]> blocks() {
    List<byte[]> l = new ArrayList<>();
    l.add(new byte[] {1});
    l.add(new byte[] {2});
    l.add(new byte[] {3});
    return l;
  }

  /** Cannot tamper a {@code {1}} block (stands for an empty one); changes the others. */
  private static byte[] tamper(byte[] raw) {
    return raw[0] == 1 ? null : new byte[] {(byte) (raw[0] + 10)};
  }

  @Test
  void anInRangeIndexTampersTheFirstBlockThatCanCarryTheFault() {
    List<byte[]> blocks = blocks();
    int at = CatchUpParityRun.placeFault(blocks, 0, Regression_zd171_parity_fault_index_is_checked::tamper);
    assertEquals(1, at);
    assertArrayEquals(new byte[] {12}, blocks.get(1));
  }

  @Test
  void anOutOfRangeIndexIsAClearError() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CatchUpParityRun.placeFault(
                blocks(), 3, Regression_zd171_parity_fault_index_is_checked::tamper));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CatchUpParityRun.placeFault(
                blocks(), -1, Regression_zd171_parity_fault_index_is_checked::tamper));
  }
}
