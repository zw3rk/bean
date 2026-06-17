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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Tests for {@link MergedBlockView}: the RB-then-certified-EB client view, de-duplicated. */
final class MergedBlockViewTest {

  @Test
  void concatenatesRbThenEbTransactions() {
    List<byte[]> merged =
        MergedBlockView.merged(
            List.of(new byte[] {1}, new byte[] {2}), List.of(new byte[] {3}, new byte[] {4}));
    assertEquals(4, merged.size());
    assertArrayEquals(new byte[] {1}, merged.get(0));
    assertArrayEquals(new byte[] {4}, merged.get(3));
  }

  @Test
  void deduplicatesByContent() {
    List<byte[]> merged =
        MergedBlockView.merged(
            List.of(new byte[] {1}, new byte[] {2}), List.of(new byte[] {2}, new byte[] {3}));
    assertEquals(3, merged.size()); // the duplicate {2} from the EB is dropped
    assertArrayEquals(new byte[] {1}, merged.get(0));
    assertArrayEquals(new byte[] {2}, merged.get(1));
    assertArrayEquals(new byte[] {3}, merged.get(2));
  }
}
