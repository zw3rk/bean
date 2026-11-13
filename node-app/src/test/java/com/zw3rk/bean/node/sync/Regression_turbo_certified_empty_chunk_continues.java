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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A chunk no block landed in is a legitimate file (the ImmutableDB writes one per chunk number;
 * preprod has runs of them from chunk 166). When the source checked it against the certified list
 * ({@link ChunkSource#certifiesEmptyChunks()}), turbo applies the chain across it. An uncertified
 * source still gets the P33 refusal, see {@code Regression_b127_p33_turbo_refuses_an_empty_chunk}.
 * Found by the turbo-sync end-to-end test over preprod chunks 0..1199.
 */
final class Regression_turbo_certified_empty_chunk_continues {

  @Test
  void aCertifiedEmptyChunkInTheMiddleAndAtTheEndIsSkipped(@TempDir Path dir) {
    List<byte[]> c = Regression_b127_p33_turbo_refuses_an_empty_chunk.chain(4);
    byte[][] chunks = {
      Regression_b127_p33_turbo_refuses_an_empty_chunk.chunkOf(c.subList(0, 2)),
      new byte[0],
      Regression_b127_p33_turbo_refuses_an_empty_chunk.chunkOf(c.subList(2, 4)),
      new byte[0]
    };
    ChunkSource src =
        new ChunkSource() {
          @Override
          public long chunkCount() {
            return chunks.length;
          }

          @Override
          public byte[] fetchChunk(long index) {
            return chunks[(int) index];
          }

          @Override
          public boolean certifiesEmptyChunks() {
            return true;
          }
        };
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      TurboChunkSync.Result r = new TurboChunkSync(src, store, 2).run(0);
      assertEquals(4, r.chunksApplied());
      assertEquals(4, r.blocksStored());
      assertEquals(0, r.chainLinkViolations());
    }
  }
}
