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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** {@link ImmutableChunkInfo} — the ImmutableDB chunk geometry arithmetic (consensus {@code ChunkSize}). */
final class ImmutableChunkInfoTest {

  @Test
  void maxRelativeIndexReservesSlotZeroWhenEbbAllowed() {
    assertEquals(10, new ImmutableChunkInfo(10, true).maxRelativeIndex()); // 0..10 (11 slots)
    assertEquals(9, new ImmutableChunkInfo(10, false).maxRelativeIndex()); // 0..9 (10 slots)
  }

  @Test
  void mapsPreviewSlotToItsRealChunkAndRelativeSlot() {
    // Verified against the real preview 27201 trio: chunk size 4320, canContainEbb.
    ImmutableChunkInfo preview = new ImmutableChunkInfo(4_320, true);
    assertEquals(27_201, preview.chunkNoOfSlot(117_508_327L));
    assertEquals(8, preview.relativeSlotOfRegularBlock(117_508_327L)); // (slot mod 4320) + 1
    assertEquals(117_508_320L, preview.firstSlotOfChunk(27_201));
  }

  @Test
  void regularBlockRelativeSlotHasNoPlusOneWithoutEbb() {
    ImmutableChunkInfo noEbb = new ImmutableChunkInfo(4_320, false);
    assertEquals(7, noEbb.relativeSlotOfRegularBlock(117_508_327L)); // just (slot mod 4320)
  }

  @Test
  void forNetworkKnowsTheVerifiedChunkSizes() {
    assertEquals(new ImmutableChunkInfo(21_600, true), ImmutableChunkInfo.forNetwork("mainnet"));
    assertEquals(new ImmutableChunkInfo(21_600, true), ImmutableChunkInfo.forNetwork("preprod"));
    assertEquals(new ImmutableChunkInfo(4_320, true), ImmutableChunkInfo.forNetwork("preview"));
  }

  @Test
  void forNetworkRejectsAnUnverifiedNetwork() {
    // No blind guess for a network whose Byron 10*k is not pinned — force an explicit chunk info.
    assertThrows(IllegalArgumentException.class, () -> ImmutableChunkInfo.forNetwork("leios"));
  }

  @Test
  void constructorRejectsNonPositiveChunkSize() {
    assertThrows(IllegalArgumentException.class, () -> new ImmutableChunkInfo(0, true));
    assertThrows(IllegalArgumentException.class, () -> new ImmutableChunkInfo(-1, true));
  }
}
