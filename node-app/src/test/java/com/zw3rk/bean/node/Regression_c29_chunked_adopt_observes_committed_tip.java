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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.ChainDbReorgExecutor.ExecReport;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * C29: the header format the detector sees must be that of the tip the executor COMMITTED. A
 * byte/count-capped forward catch-up adopts a leading chunk of the fragment, so the unadopted
 * fragment tip must not be observed. Dijkstra/Leios header versioning is bean consensus-layer
 * behaviour with no ledger rule: no Haskell rule at the pin (cardano-ledger a8202cd7f3) or in the
 * relays (conway-1.22.1.0) governs it.
 */
final class Regression_c29_chunked_adopt_observes_committed_tip {

  private static BlockHeader header(long blockNo, boolean twelveField) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeArrayHeader(twelveField ? 12 : 10);
    int n = twelveField ? 12 : 10;
    for (int i = 0; i < n; i++) {
      w.writeUInt(0);
    }
    byte[] raw = w.writeUInt(0).toByteArray();
    return new BlockHeader(
        BlockHeader.DIJKSTRA_ERA,
        blockNo,
        blockNo,
        new byte[32],
        new byte[28],
        new byte[64],
        1,
        new byte[32],
        0,
        12,
        0,
        raw);
  }

  /** 9 ten-field blocks then a 12-field fragment tip; the executor committed the first 3. */
  private static List<BlockHeader> fragment() {
    List<BlockHeader> l = new ArrayList<>();
    for (int i = 1; i <= 9; i++) {
      l.add(header(i, false));
    }
    l.add(header(10, true));
    return l;
  }

  private static ExecReport report(int suffix, int chunk) {
    return new ExecReport(ChainSelection.Outcome.SWITCHED, 0, 0, true, 0, suffix, chunk, 0, true);
  }

  @Test
  void cappedForwardChunksDoNotLatchTheUnadoptedTipFormat() {
    LeiosHeaderFormatDetector d = new LeiosHeaderFormatDetector(3);
    for (int i = 0; i < 3; i++) {
      List<BlockHeader> committed = MultiPeerFollower.committedHeaders(fragment(), report(10, 3));
      assertEquals(3, committed.size());
      BlockHeader tip = committed.get(committed.size() - 1);
      d.observe(tip.isDijkstra() && tip.hasLeiosHeaderExtension());
    }
    assertFalse(d.shouldForgeV2(), "every adopted block is 10-field");
  }

  @Test
  void fullyAdoptedTwelveFieldRunStillLatches() {
    LeiosHeaderFormatDetector d = new LeiosHeaderFormatDetector(3);
    List<BlockHeader> run = List.of(header(1, true));
    for (int i = 0; i < 3; i++) {
      List<BlockHeader> committed = MultiPeerFollower.committedHeaders(run, report(1, 1));
      BlockHeader tip = committed.get(committed.size() - 1);
      d.observe(tip.isDijkstra() && tip.hasLeiosHeaderExtension());
    }
    assertTrue(d.shouldForgeV2());
  }
}
