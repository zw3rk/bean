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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The streaming validate-and-store core: a batch of real Alonzo blocks must validate (no witness
 * violations), chain-link cleanly, and land in the {@link ImmutableDb} keyed by header hash — and a
 * reopened store must resume (continue the block numbering + chain-linking) across a restart.
 */
final class ChainStoreTest {

  private static byte[] previewAlonzoHead() throws IOException {
    try (InputStream in =
        ChainStoreTest.class.getResourceAsStream("/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      return in.readAllBytes();
    }
  }

  private static List<byte[]> alonzoBlocks() throws IOException {
    List<byte[]> blocks = new ArrayList<>();
    for (ImmutableChunk.Block b : ImmutableChunk.blocks(previewAlonzoHead())) {
      blocks.add(b.raw());
    }
    return blocks;
  }

  /** The expected header hash of an era-tagged block: Blake2b-256 of its header CBOR. */
  private static byte[] headerHash(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    r.readUInt(); // arm
    r.readArrayHeader(); // eraBlock
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  @Test
  void validatesAndStoresASegwitBatch(@TempDir Path dir) throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      MultiEraReplay replay = new MultiEraReplay(2_000_000L);
      ChainStore store = new ChainStore(replay, db);
      store.applyAndStore(blocks);

      assertEquals(3, store.storedBlocks(), "all three blocks stored");
      assertEquals(0, store.chainLinkViolations(), "the chain links cleanly");
      assertEquals(0, replay.witnessViolations(), "all vkey witnesses verify");
      assertEquals(3, db.size());
      assertArrayEquals(
          headerHash(blocks.get(2)),
          db.tip().orElseThrow().hash(),
          "the store tip is the last block, keyed by its header hash");
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void resumePointIsTheStoredTipOrEmptyForAFreshStore(@TempDir Path dir) throws IOException {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      assertTrue(store.resumePoint().isEmpty(), "a fresh store has no resume point");
      List<byte[]> blocks = alonzoBlocks();
      store.applyAndStore(blocks);
      Point rp = store.resumePoint().orElseThrow();
      ImmutableDb.StoredBlock tip = db.tip().orElseThrow();
      assertEquals(tip.slotNo(), rp.slotNo(), "resume point slot == stored tip slot");
      assertArrayEquals(tip.hash(), rp.hash(), "resume point hash == stored tip header hash");
    }
  }

  @Test
  void nextBlockNoFollowsTheTipNotTheDistinctHashCount(@TempDir Path dir) {
    // Regression (M8-net #28): a buggy run that re-streamed from origin re-appended already-stored
    // blocks; their duplicate hashes leave db.size() (the distinct-hash count) frozen below the tip
    // block number. A resume that numbered the next append from size() then crashed with an
    // out-of-order append. ChainStore must number from tip.blockNo()+1, the authoritative counter.
    byte[] hashA = filled(32, 0xAA);
    byte[] header = filled(8, 0x01);
    byte[] body = filled(16, 0x02);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      db.append(0, 0, hashA, header, body);
      db.append(
          1, 10, hashA, header, body); // same hash → blockCount stays 1, but the tip is block 1
      assertEquals(1, db.size(), "distinct-hash count is frozen at 1");
      assertEquals(1, db.tip().orElseThrow().blockNo(), "but the stored tip is block 1");
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      assertEquals(2, store.nextBlockNo(), "resume numbers from tip+1 (2), not size() (1)");
    }
  }

  @Test
  void resumesAcrossAReopen(@TempDir Path dir) throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    Path file = dir.resolve("chain.db");
    // First session: store the first two blocks, then close.
    try (ImmutableDb db = new ImmutableDb(file)) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(List.of(blocks.get(0), blocks.get(1)));
      assertEquals(2, db.size());
    }
    // Second session: reopen and store the third — must continue numbering + chain-link to block 1.
    try (ImmutableDb db = new ImmutableDb(file)) {
      assertEquals(2, db.size(), "the store survived the reopen");
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      store.applyAndStore(List.of(blocks.get(2)));
      assertEquals(1, store.storedBlocks(), "one block stored this session");
      assertEquals(0, store.chainLinkViolations(), "block 2 links to the resumed tip (block 1)");
      assertEquals(3, db.size());
      assertArrayEquals(headerHash(blocks.get(2)), db.tip().orElseThrow().hash());
    }
  }
}
