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
 * P38: a chunk resumed after a partial store continues from the stored tip.
 *
 * <p>Bean-only tooling: the Haskell node has no chunk-mirror sync, so there is no rule to cite at
 * the pin (cardano-ledger a8202cd7f3) or at the relays' revision. The chain-link rule stays as it
 * is (prtlSeqChecks, TPraos/Rules/Prtcl.hs): a block must link onto the stored tip. A resumed chunk
 * is aligned to that tip first, by dropping the blocks the store already holds.
 */
final class Regression_b127_p38_turbo_resumes_a_partly_stored_chunk {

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
  void aChunkStoredInPartIsContinuedFromTheTip(@TempDir Path dir) {
    List<byte[]> c = chain(6);
    ChunkSource src = source(chunkOf(c.subList(0, 3)), chunkOf(c.subList(3, 6)));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      // chunk 0 whole and the first two blocks of chunk 1, as a run killed mid-chunk leaves them.
      store.applyAndStore(c.subList(0, 5));
      TurboChunkSync.Result r = new TurboChunkSync(src, store, 2).run(1);
      assertEquals(6, db.size(), "the remaining block is stored, nothing twice");
      assertEquals(1, r.chunksApplied());
      assertArrayEqualsTip(db, c.get(5));
    }
  }

  @Test
  void aFullyStoredChunkIsSkipped(@TempDir Path dir) {
    List<byte[]> c = chain(6);
    ChunkSource src = source(chunkOf(c.subList(0, 3)), chunkOf(c.subList(3, 6)));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(c);
      new TurboChunkSync(src, store, 2).run(1);
      assertEquals(6, db.size());
    }
  }

  @Test
  void aRestartAtAChunkBoundaryStillWorks(@TempDir Path dir) {
    List<byte[]> c = chain(6);
    ChunkSource src = source(chunkOf(c.subList(0, 3)), chunkOf(c.subList(3, 6)));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(c.subList(0, 3));
      new TurboChunkSync(src, store, 2).run(1);
      assertEquals(6, db.size());
    }
  }

  @Test
  void aChunkThatDoesNotLinkAndIsNotStoredStillFails(@TempDir Path dir) {
    List<byte[]> c = chain(6);
    // chunk 1 is blocks 4,5: block 3 is missing, so block 4 links onto nothing stored.
    ChunkSource src = source(chunkOf(c.subList(0, 3)), chunkOf(c.subList(4, 6)));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(c.subList(0, 3));
      assertThrows(RuntimeException.class, () -> new TurboChunkSync(src, store, 2).run(1));
      assertEquals(3, db.size());
    }
  }

  private static void assertArrayEqualsTip(ImmutableDb db, byte[] block) {
    assertArrayEquals(SyntheticConwayChain.hashOf(block), db.tip().orElseThrow().hash());
  }
}
