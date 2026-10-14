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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P33: a chunk that holds no block is refused, not applied as a success.
 *
 * <p>Bean-only tooling: the Haskell node has no chunk-mirror sync, so there is no rule to cite at
 * the pin (cardano-ledger a8202cd7f3) or at the relays' revision. The invariant is the node's own
 * fail-closed chain-integrity rule (A-HIGH-07): a source that serves fewer blocks than it announced
 * must not look like a finished sync. An announced chunk of zero blocks is a truncation.
 */
final class Regression_b127_p33_turbo_refuses_an_empty_chunk {

  static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);

  /** A linked chain of {@code n} empty-body Conway blocks, starting at the chain start. */
  static List<byte[]> chain(int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = new byte[0];
    for (int i = 0; i < n; i++) {
      byte[] b = SyntheticConwayChain.block(i, 10L + i, prev, 0x30 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  static byte[] chunkOf(List<byte[]> blocks) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (byte[] b : blocks) {
      o.writeBytes(b);
    }
    return o.toByteArray();
  }

  static ChunkSource source(byte[]... chunks) {
    return new ChunkSource() {
      @Override
      public long chunkCount() {
        return chunks.length;
      }

      @Override
      public byte[] fetchChunk(long index) {
        return chunks[(int) index];
      }
    };
  }

  @Test
  void anEmptyTailIsNotASuccessfulSync(@TempDir Path dir) {
    List<byte[]> c = chain(4);
    ChunkSource src =
        source(chunkOf(c.subList(0, 2)), chunkOf(c.subList(2, 4)), new byte[0], new byte[0]);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      RuntimeException e =
          assertThrows(RuntimeException.class, () -> new TurboChunkSync(src, store, 2).run(0));
      assertTrue(e.getMessage().contains("empty"), e.getMessage());
    }
  }

  @Test
  void completeChunksStillSync(@TempDir Path dir) {
    List<byte[]> c = chain(4);
    ChunkSource src = source(chunkOf(c.subList(0, 2)), chunkOf(c.subList(2, 4)));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      TurboChunkSync.Result r = new TurboChunkSync(src, store, 2).run(0);
      assertEquals(2, r.chunksApplied());
      assertEquals(4, r.blocksStored());
    }
  }
}
