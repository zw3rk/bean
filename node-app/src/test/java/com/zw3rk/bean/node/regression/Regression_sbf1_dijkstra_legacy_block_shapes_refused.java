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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Security-b follow-up (1): on the block path a Dijkstra block is exactly {@code [header, body]}
 * with a 3-field body {@code [txs, leios_cert?, peras_cert?]} (cardano-ledger {@code 9df9f98c},
 * {@code Dijkstra/Block.hs:29,:39}, {@code Dijkstra/BlockBody/Internal.hs:184-208}). bean's own
 * retired 7-element (six segment) block and 4-field w35 body are refused at the fetch boundary by {@link
 * ConwayShapedBody#ofFetched}; the legacy readers stay available for offline tools.
 */
final class Regression_sbf1_dijkstra_legacy_block_shapes_refused {

  private static byte[] header() {
    byte[] prev = new byte[32];
    Arrays.fill(prev, (byte) 1);
    SyntheticLeiosBlocks.Built b =
        SyntheticLeiosBlocks.v2Block(1, 100, prev, null, false, null, List.of());
    return BlockView.decode(b.block()).headerCbor();
  }

  private static byte[] block(byte[] header, byte[] body) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeEncoded(header)
        .writeEncoded(body)
        .toByteArray();
  }

  @Test
  void aThreeFieldBodyIsAccepted() {
    byte[] body = NonSegregatedBlockBody.assembleW36(List.of(), Optional.empty(), Optional.empty());
    BlockView view = BlockView.decode(block(header(), body));
    assertTrue(view.isNonSegregatedDijkstra());
    assertEquals(0, ConwayShapedBody.ofFetched(view, false).transactions().size());
  }

  @Test
  void aFourFieldW35BodyIsRefusedOnTheBlockPathButStillReadOffline() {
    byte[] body =
        NonSegregatedBlockBody.assemble(
            Optional.empty(), List.of(), Optional.empty(), Optional.empty());
    BlockView view = BlockView.decode(block(header(), body));
    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> ConwayShapedBody.ofFetched(view, false));
    assertTrue(refused.getMessage().contains("4-field"), refused.getMessage());
    // Replay and offline readers stay lenient: the same bytes decode through of(view).
    assertEquals(0, ConwayShapedBody.of(view).transactions().size());
    // The legacy reader stays for offline tools and captures.
    assertEquals(0, ConwayBlockBody.decodeNonSegregated(body, 12).transactions().size());
  }

  @Test
  void aSevenElementSegregatedDijkstraBlockIsRefusedOnTheBlockPath() {
    byte[] nil = DijkstraBlock.absentLeiosCertSegment();
    byte[] block =
        DijkstraBlock.encode(
            header(),
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0xa0},
            new byte[] {(byte) 0x80},
            nil,
            DijkstraBlock.absentPerasCertSegment());
    BlockView view = BlockView.decode(block);
    assertTrue(view.isDijkstra());
    assertEquals(6, view.bodySegments().size());
    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> ConwayShapedBody.ofFetched(view, false));
    assertTrue(refused.getMessage().contains("[header, block_body]"), refused.getMessage());
    // Replay of stored history keeps reading the legacy segregated form.
    assertEquals(0, ConwayShapedBody.of(view).transactions().size());
  }
}
