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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The real-chain (+) half of the D-HDRARITY tightening for the block fixtures vendored in this
 * module: every real Conway and Dijkstra block must still parse its header through the exact-arity
 * decoder, and the header it yields must decode on its own. A stricter-than-the-chain header
 * decoder false-rejects every block and wedges the follower (the #156 class), so this pins that it
 * does not, on genuine Preview and magic-164 history.
 */
final class Regression_d_hdrarity_real_block_headers_still_decode {

  private static byte[] resource(String path) throws IOException {
    try (InputStream in =
        Regression_d_hdrarity_real_block_headers_still_decode.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void everyRealConwayAndDijkstraBlockStillParsesItsHeader() throws IOException {
    for (String block :
        List.of(
            "/block/preview-conway-block.cbor",
            "/block/preview-conway-block-txs.cbor",
            "/leios/blk-17246-conway.cbor",
            "/leios/rb-67555-dijkstra-nonseg-330tx.cbor",
            "/leios/rb-81117-dijkstra.cbor")) {
      BlockView view = assertDoesNotThrow(() -> BlockView.decode(resource(block)), block);
      assertTrue(view.header() != null, block + " must parse its header");
      BlockHeader alone = assertDoesNotThrow(() -> BlockHeader.decodeConway(view.headerCbor()));
      assertArrayEquals(view.headerHash(), alone.headerHash(), block);
    }
  }
}
