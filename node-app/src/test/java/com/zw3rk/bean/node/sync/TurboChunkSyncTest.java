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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The turbo chunk path (M8-net #29): bulk chunk files are fetched in parallel and validated +
 * stored in chain order through {@link ChainStore} — <b>no ChainSync</b>. This drives it over a
 * local {@link DirChunkSource} (the real Alonzo block run laid out as one {@code .chunk}) and
 * asserts every block validates (0 witness violations), chain-links, and lands in the store — the
 * same result the ChainSync path produces, but sourced in bulk.
 */
final class TurboChunkSyncTest {

  private static byte[] previewAlonzoChunk() throws IOException {
    try (InputStream in =
        TurboChunkSyncTest.class.getResourceAsStream("/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void turboValidatesAndStoresChunksWithoutChainSync(@TempDir Path dir) throws IOException {
    // Lay the fixture out as a cardano-node-style chunk directory.
    Path immutable = Files.createDirectory(dir.resolve("immutable"));
    Files.write(immutable.resolve("00000.chunk"), previewAlonzoChunk());
    int expectedBlocks = ImmutableChunk.blocks(previewAlonzoChunk()).size();

    try (ImmutableDb db = new ImmutableDb(dir.resolve("turbo.db"))) {
      MultiEraReplay replay = new MultiEraReplay(2_000_000L);
      ChainStore store = new ChainStore(replay, db);
      ChunkSource source = new DirChunkSource(immutable);
      assertEquals(1, source.chunkCount(), "one chunk laid out");

      TurboChunkSync turbo = new TurboChunkSync(source, store, 4);
      TurboChunkSync.Result r = turbo.run(0);

      assertEquals(1, r.chunksApplied(), "the chunk was applied");
      assertEquals(expectedBlocks, r.blocksStored(), "every block in the chunk stored");
      assertEquals(0, r.witnessViolations(), "all vkey witnesses verify (sharded validate)");
      assertEquals(0, r.chainLinkViolations(), "the chunk's blocks chain-link cleanly");
      assertEquals(expectedBlocks, db.size(), "the store holds the chunk's blocks");
    }
  }

  @Test
  void turboResumesFromAChunkOffset(@TempDir Path dir) throws IOException {
    Path immutable = Files.createDirectory(dir.resolve("immutable"));
    Files.write(immutable.resolve("00000.chunk"), previewAlonzoChunk());
    try (ImmutableDb db = new ImmutableDb(dir.resolve("turbo.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      // Start past the only chunk → nothing applied (the resume-by-chunk-index path).
      TurboChunkSync.Result r = new TurboChunkSync(new DirChunkSource(immutable), store, 2).run(1);
      assertEquals(0, r.chunksApplied());
      assertTrue(db.size() == 0, "resume past the end stores nothing");
    }
  }
}
