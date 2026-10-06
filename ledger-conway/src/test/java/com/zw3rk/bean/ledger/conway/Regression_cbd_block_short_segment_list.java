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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CBD cluster {@code block-indef-outer-array-crash}, defence in depth: a block-body segment list
 * shorter than the two segments the vector check indexes ({@code transaction_bodies}, {@code
 * transaction_witness_sets}) must be a clean {@link CborException}, never an {@code
 * ArrayIndexOutOfBoundsException}. Mirrors dataset samples in {@code conway:block} (CRASH
 * baseline), without their bytes.
 */
final class Regression_cbd_block_short_segment_list {

  private static final byte[] EMPTY_ARRAY = {(byte) 0x80};

  @Test
  void anEmptySegmentListIsAReject() {
    assertThrows(CborException.class, () -> StrictBlockVectorCheck.inspect(List.of()));
    assertThrows(CborException.class, () -> ConwayBlockBody.decode(List.of()));
  }

  @Test
  void aSingleSegmentIsAReject() {
    assertThrows(
        CborException.class, () -> StrictBlockVectorCheck.inspect(List.of(EMPTY_ARRAY)));
    assertThrows(CborException.class, () -> ConwayBlockBody.decode(List.of(EMPTY_ARRAY)));
  }

  @Test
  void twoEmptySegmentsStillPass() {
    assertDoesNotThrow(() -> StrictBlockVectorCheck.inspect(List.of(EMPTY_ARRAY, EMPTY_ARRAY)));
  }
}
