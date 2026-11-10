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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import org.junit.jupiter.api.Test;

/**
 * ZD64 (major): {@link PendingParentOffers} decodes a fetched block's transactions at the major of
 * the block's ERA, not at the header's version field. For a Dijkstra header that field is
 * {@code BlockHeaderVersionInfo} ("any Word32"), so {@code Math.toIntExact} of it could throw, and a
 * value like 9 would have selected the Conway rules.
 */
final class Regression_zd64_major_comes_from_the_era_not_the_header_field {

  private static BlockHeader header(int era, long versionField) {
    return new BlockHeader(
        era,
        7,
        700,
        new byte[32],
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        versionField,
        0L,
        new byte[] {0x01});
  }

  /** (+) A Dijkstra header with a huge Word32 version field still decodes at the Dijkstra major. */
  @Test
  void aDijkstraHeaderWithALargeVersionFieldDecodesAtTheDijkstraMajor() {
    long major = PendingParentOffers.decodeMajor(header(BlockHeader.DIJKSTRA_ERA, 0xFFFF_FFFFL));

    assertEquals(Era.DIJKSTRA.protocolMajorLow(), major);
    // The old path: toIntExact of the field overflows.
    org.junit.jupiter.api.Assertions.assertThrows(
        ArithmeticException.class, () -> Math.toIntExact(0xFFFF_FFFFL));
  }

  /** (-) The field no longer decides: a Dijkstra header claiming 9 is not decoded as Conway. */
  @Test
  void theHeaderFieldDoesNotSelectTheRules() {
    long dijkstra = PendingParentOffers.decodeMajor(header(BlockHeader.DIJKSTRA_ERA, 9L));
    long conway = PendingParentOffers.decodeMajor(header(BlockHeader.CONWAY_ERA, 99L));

    assertEquals(Era.DIJKSTRA.protocolMajorLow(), dijkstra);
    assertEquals(Era.CONWAY.protocolMajorLow(), conway);
    assertNotEquals(dijkstra, conway);
  }
}
