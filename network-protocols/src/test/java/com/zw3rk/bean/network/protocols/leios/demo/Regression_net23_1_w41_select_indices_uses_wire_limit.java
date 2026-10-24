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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NET23-1: {@code DemoLeiosFetch.selectIndices} enforces the wire generation's {@code maxTxsPerEb}
 * ceiling. The W36 ceiling (13,888) is below the W41 ceiling (17,142), so a W41 EB's upper indices
 * must be selectable under W41/W42 but rejected under W36.
 */
final class Regression_net23_1_w41_select_indices_uses_wire_limit {

  @Test
  void wireCeilingsArePinned() {
    assertEquals(13_888, WireGeneration.W36.maxTxsPerEb());
    assertEquals(17_142, WireGeneration.W41.maxTxsPerEb());
    assertEquals(17_142, WireGeneration.W42.maxTxsPerEb());
    assertEquals(LeiosResourceLimits.W41_MAX_TXS_PER_EB, WireGeneration.W41.maxTxsPerEb());
  }

  @Test
  void upperW41IndicesSelectableUnderW41AndW42AndRoundTrip() {
    for (WireGeneration wire : List.of(WireGeneration.W41, WireGeneration.W42)) {
      List<DemoLeiosFetch.ChunkBitmap> bitmaps =
          DemoLeiosFetch.selectIndices(List.of(13_888, 17_141), wire);
      assertEquals(List.of(13_888, 17_141), DemoLeiosFetch.selectedIndices(bitmaps));
    }
  }

  @Test
  void indexAboveW36CeilingRejectedUnderW36() {
    assertThrows(
        IllegalArgumentException.class,
        () -> DemoLeiosFetch.selectIndices(List.of(13_888), WireGeneration.W36));
  }

  @Test
  void indexAtW41CeilingRejectedUnderW41() {
    assertThrows(
        IllegalArgumentException.class,
        () -> DemoLeiosFetch.selectIndices(List.of(17_142), WireGeneration.W41));
  }

  @Test
  void legacyOverloadKeepsTheW36Ceiling() {
    assertThrows(
        IllegalArgumentException.class, () -> DemoLeiosFetch.selectIndices(List.of(13_888)));
  }
}
