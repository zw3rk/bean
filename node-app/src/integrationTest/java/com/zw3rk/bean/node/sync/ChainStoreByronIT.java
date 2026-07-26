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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ChainStore} stores and chain-links the real <b>mainnet Byron</b> blocks (EBB + main, arm
 * 0/1) — exercising the Byron path of the from-genesis sync's validate-and-store core against the
 * actual chain. The structural invariant: every Byron block in the window chain-links (each {@code
 * prev_hash} equals the previously stored block's {@code ByronBlock} hash), so {@code
 * chainLinkViolations == 0} and the store holds exactly the blocks fed.
 *
 * <p>Opt-in: skipped unless {@code -Dcardano.bean.mainnet.immutable=<dir>} resolves to a synced
 * mainnet ImmutableDB. {@code -Dcardano.bean.mainnet.byron.chunks=N} bounds the scan (default 2 —
 * the first two Byron chunks are plenty to prove EBB + main linkage).
 */
final class ChainStoreByronIT {

  @Test
  void storesAndChainLinksMainnetByronBlocks(@TempDir Path dir) throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.mainnet.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "mainnet immutable DB not present (set -Dcardano.bean.mainnet.immutable=<dir>)");

    int maxChunks = Integer.getInteger("cardano.bean.mainnet.byron.chunks", 2);
    List<byte[]> byronBlocks = new ArrayList<>();
    boolean reachedShelley = false;
    for (int c = 0; c < maxChunks && !reachedShelley; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        if (b.eraTag() > 1) {
          reachedShelley = true; // arm >= 2 — past Byron
          break;
        }
        byronBlocks.add(b.raw());
      }
    }
    assertTrue(byronBlocks.size() > 1, "need at least a couple of Byron blocks to test linkage");

    try (ImmutableDb db = new ImmutableDb(dir.resolve("byron-chain.db"))) {
      MultiEraReplay replay = new MultiEraReplay(2_000_000L);
      ChainStore store = new ChainStore(replay, db); // mainnet Byron epoch length (21600)
      store.applyAndStore(byronBlocks);

      System.out.printf(
          "[chainstore-byron] stored %d Byron blocks; chainLinkViolations=%d; liveStore=%d%n",
          store.storedBlocks(), store.chainLinkViolations(), db.size());
      assertEquals(byronBlocks.size(), store.storedBlocks(), "every Byron block stored");
      assertEquals(
          0, store.chainLinkViolations(), "Byron blocks chain-link (prev_hash == prior hash)");
      assertEquals(byronBlocks.size(), db.size());
    }
  }
}
