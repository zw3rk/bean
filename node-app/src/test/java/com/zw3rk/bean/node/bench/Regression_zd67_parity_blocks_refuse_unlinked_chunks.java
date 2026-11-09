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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD67: {@code ParityBlocks.fromChunks} returned an empty list when no block linked onto the
 * snapshot hash, so the catch-up parity gate passed vacuously. (+) the chunk whose block links onto
 * the hash yields it. (-) a chunk directory that links onto nothing is refused.
 */
final class Regression_zd67_parity_blocks_refuse_unlinked_chunks {

  private static byte[] fixture() throws IOException {
    try (InputStream in =
        Regression_zd67_parity_blocks_refuse_unlinked_chunks.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  @Test
  void aBlockLinkedOntoTheSnapshotIsReturned(@TempDir Path dir) throws Exception {
    byte[] block = fixture();
    Files.write(dir.resolve("00000.chunk"), block);
    byte[] parent = BlockView.decode(block).header().prevHash();
    List<byte[]> blocks = ParityBlocks.fromChunks(dir, parent, 0);
    assertEquals(1, blocks.size());
  }

  @Test
  void nothingLinkedOntoTheSnapshotIsRefused(@TempDir Path dir) throws Exception {
    Files.write(dir.resolve("00000.chunk"), fixture());
    assertThrows(
        IllegalStateException.class, () -> ParityBlocks.fromChunks(dir, new byte[32], 0));
  }
}
