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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verify the chain spine over a real run of Preview Alonzo blocks (M8.1/M8.2): every block's body
 * hashes to its header commitment, and each links to the previous via {@code Blake2b256(header)}.
 * The fixture is the first 3 real blocks of Preview chunk 0.
 */
final class ChainIntegrityTest {

  private static List<byte[]> previewAlonzoBlocks() throws IOException {
    try (InputStream in =
        ChainIntegrityTest.class.getResourceAsStream("/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      List<byte[]> raws = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(in.readAllBytes())) {
        raws.add(b.raw());
      }
      return raws;
    }
  }

  @Test
  void verifiesTheRealPreviewChainSpine() throws IOException {
    ChainIntegrity.Result r = ChainIntegrity.verify(previewAlonzoBlocks());
    assertEquals(3, r.blocksVerified(), "all three real Alonzo blocks link + body-hash check out");
    assertNotNull(r.tipHeaderHash());
    assertEquals(32, r.tipHeaderHash().length);
  }

  @Test
  void verifiesARealConwayBlockViaThePraosPath() throws IOException {
    // A real Conway (Praos, arm 7) block — exercises ChainIntegrity's Praos header dispatch and the
    // segwit body-hash check on a single block (first-in-run, so no predecessor link to check).
    byte[] conway;
    try (InputStream in =
        ChainIntegrityTest.class.getResourceAsStream("/block/preview-conway-block.cbor")) {
      conway = in.readAllBytes();
    }
    ChainIntegrity.Result r = ChainIntegrity.verify(List.of(conway));
    assertEquals(1, r.blocksVerified());
    assertEquals(32, r.tipHeaderHash().length);
  }

  @Test
  void detectsABrokenChainLink() throws IOException {
    // Reorder the blocks so block 1 no longer follows block 0 — the prev-hash link must break.
    List<byte[]> blocks = previewAlonzoBlocks();
    List<byte[]> swapped = List.of(blocks.get(0), blocks.get(2), blocks.get(1));
    assertThrows(IllegalStateException.class, () -> ChainIntegrity.verify(swapped));
  }
}
