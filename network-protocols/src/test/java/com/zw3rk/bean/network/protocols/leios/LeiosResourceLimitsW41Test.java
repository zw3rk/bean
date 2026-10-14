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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 batch 2): the per-generation LeiosFetch limits, re-derived here from the upstream
 * formulas rather than read back from the constants.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41), {@code
 * ouroboros-consensus/src/ouroboros-consensus/}: {@code LeiosDemoTypes.hs:2640-2650} {@code
 * maxTxsPerEb = (maxLeiosEbBytesSize - encodeLeiosEbMaxFramingSize) div encodeLeiosEbItemSize 0};
 * {@code Ouroboros/Consensus/Leios/Types.hs:222-226} {@code encodeLeiosEbItemSize s =
 * (cborIntBytesSize 32 + 32) + cborIntBytesSize s}, {@code :256-257} {@code
 * encodeLeiosEbMaxFramingSize = cborIntBytesSize (maxBound :: Word32)}, {@code :274-282} {@code
 * cborIntBytesSize}; {@code LeiosDemoOnlyTestFetch.hs:217-218} {@code maxLeiosEbBytesSize = 600 *
 * 1000}, {@code :231-232} {@code maxLeiosTxsRequestBytesSize = 500 * 1000}, {@code :234-246} the
 * byte limits with {@code addSafetyMargin}, {@code :455-456} {@code maxBitmapEntries};
 * ouroboros-network {@code 96ee6e0e} {@code
 * cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:327-328} {@code addSafetyMargin x = x + x div
 * 10}. W36 keeps the values bean has always applied.
 */
final class LeiosResourceLimitsW41Test {

  /** Upstream {@code cborIntBytesSize}: 1, 2, 3 or 5 bytes by magnitude. */
  private static long cborIntBytesSize(long n) {
    return n < 24 ? 1 : n < 0x100 ? 2 : n < 0x10000 ? 3 : 5;
  }

  private static long addSafetyMargin(long x) {
    return x + x / 10;
  }

  @Test
  @DisplayName("(-) W41 limits follow the rc-2026w41 formulas")
  void w41LimitsFollowTheUpstreamFormulas() {
    long itemSize = (cborIntBytesSize(32) + 32) + cborIntBytesSize(0);
    long framing = cborIntBytesSize(0xFFFF_FFFFL);
    long maxTxsPerEb = (600_000 - framing) / itemSize;
    assertEquals(35, itemSize);
    assertEquals(5, framing);
    assertEquals(17_142, maxTxsPerEb);

    WireGeneration w41 = WireGeneration.W41;
    assertEquals(maxTxsPerEb, w41.maxTxsPerEb());
    assertEquals(1, w41.minTxsPerEb());
    assertEquals((maxTxsPerEb + 63) / 64, w41.maxBitmapEntries());
    assertEquals(268, w41.maxBitmapEntries());
    assertEquals(267, w41.maxBitmapChunk());
    assertEquals(addSafetyMargin(600_000), w41.maxBlockMessageBytes());
    assertEquals(addSafetyMargin(500_000), w41.maxBlockTxsMessageBytes());
    assertEquals(660_000, w41.maxBlockMessageBytes());
    assertEquals(550_000, w41.maxBlockTxsMessageBytes());
  }

  @Test
  @DisplayName("(+) W36 limits are today's constants, with no per-message byte cap")
  void w36LimitsAreTodays() {
    WireGeneration w36 = WireGeneration.W36;
    assertEquals(13_888, LeiosResourceLimits.MAX_TXS_PER_EB);
    assertEquals(LeiosResourceLimits.MAX_TXS_PER_EB, w36.maxTxsPerEb());
    assertEquals(0, w36.minTxsPerEb());
    assertEquals(LeiosResourceLimits.MAX_BITMAP_ENTRIES, w36.maxBitmapEntries());
    assertEquals(LeiosResourceLimits.MAX_BITMAP_CHUNK, w36.maxBitmapChunk());
    assertEquals(LeiosResourceLimits.NO_MESSAGE_BYTE_CAP, w36.maxBlockMessageBytes());
    assertEquals(LeiosResourceLimits.NO_MESSAGE_BYTE_CAP, w36.maxBlockTxsMessageBytes());
  }

  @Test
  @DisplayName("(+) the any-wire ceilings bound every generation")
  void anyWireCeilingsBoundEveryGeneration() {
    for (WireGeneration g : WireGeneration.values()) {
      assertTrue(g.maxTxsPerEb() <= LeiosResourceLimits.MAX_TXS_PER_EB_ANY_WIRE, g.name());
      assertTrue(g.maxBitmapEntries() <= LeiosResourceLimits.MAX_BITMAP_ENTRIES_ANY_WIRE, g.name());
    }
  }
}
