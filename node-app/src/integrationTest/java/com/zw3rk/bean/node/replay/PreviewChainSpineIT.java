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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Verify the chain spine over a real cardano-node ImmutableDB, end to end (genesis-sync M8.1/M8.2).
 * Reads {@code NNNNN.chunk} files in order, iterates their blocks ({@link ImmutableChunk}), and
 * runs {@link ChainIntegrity} over the whole run — exercising intra-chunk + <b>cross-chunk</b>
 * chain links, the body-hash commitment, and the era-dispatched header decode, on millions of real
 * blocks.
 *
 * <p>Opt-in (it needs a synced node's DB, an operator resource): skipped unless {@code
 * -Dcardano.bean.preview.immutable=<dir>} points at an immutable directory. {@code
 * -Dcardano.bean.preview.chunks=N} bounds how many chunks to read (default 100; set very high to
 * run the full chain, which crosses the Alonzo→Babbage→Conway era transitions).
 */
final class PreviewChainSpineIT {

  @Test
  void verifiesTheRealChainSpineAcrossChunks() throws IOException {
    Path immutable =
        Path.of(System.getProperty("cardano.bean.preview.immutable", "db/preview/db/immutable"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "immutable DB not present: " + immutable + " (set -Dcardano.bean.preview.immutable=<dir>)");

    int maxChunks = Integer.getInteger("cardano.bean.preview.chunks", 100);
    List<byte[]> blocks = new ArrayList<>();
    int chunksRead = 0;
    for (int i = 0; i < maxChunks; i++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", i));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        blocks.add(b.raw());
      }
      chunksRead++;
    }
    Assumptions.assumeTrue(!blocks.isEmpty(), "no chunk files read under " + immutable);

    ChainIntegrity.Result result = ChainIntegrity.verify(blocks);
    System.out.printf(
        "[spine] verified %d real blocks across %d chunks; tip header hash %d bytes%n",
        result.blocksVerified(), chunksRead, result.tipHeaderHash().length);
    assertEquals(blocks.size(), result.blocksVerified(), "every block in the run was verified");
    assertTrue(result.blocksVerified() > 0);
    assertEquals(32, result.tipHeaderHash().length);
  }
}
