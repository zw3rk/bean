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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The live-node store TURBO catch-up drives over the settled residue: a batch of real (Alonzo)
 * settled blocks must batch-verify their witnesses, advance the {@link ChainDb} in chain order,
 * fold the Praos nonce per header, and resume the header stream at the snapshot point then the live
 * tip — and a batch that fails witness verification must HALT before any live state is touched.
 */
final class ResidueLedgerStoreTest {

  /** Three real Preview Alonzo blocks (valid vkey witnesses) — the proven settled fixture. */
  private static List<byte[]> alonzoBlocks() throws IOException {
    try (InputStream in =
        ResidueLedgerStoreTest.class.getResourceAsStream("/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      List<byte[]> blocks = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(in.readAllBytes())) {
        blocks.add(b.raw());
      }
      return blocks;
    }
  }

  /**
   * The prev_hash of an era-tagged segwit block — the snapshot hash the first residue block links
   * to.
   */
  private static byte[] prevHashOf(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    r.readUInt(); // arm
    r.readArrayHeader(); // eraBlock
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint.fromSegwitHeader(
            6, header)
        .prevHash();
  }

  private static byte[] headerHashOf(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint.fromSegwitHeader(
            6, header)
        .headerHash();
  }

  private static LedgerPoint base(Point p) {
    return new LedgerPoint(p.slotNo(), p.hash());
  }

  @Test
  void batchVerifiesAdvancesChainDbAndFoldsTheNoncePerHeader(@TempDir Path dir) throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    // Anchor the residue at the first block's parent so the whole batch chain-links cleanly.
    Point snapshotPoint = Point.at(0, prevHashOf(blocks.get(0)));
    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, base, overlay, base(snapshotPoint), 2160, null);
      ResidueLedgerStore store =
          new ResidueLedgerStore(
              chainDb,
              lsm,
              ResidueLedgerStore.batchVerifier(new MultiEraReplay(2_000_000L)),
              b -> noncesFolded.incrementAndGet(),
              snapshotPoint);

      assertTrue(store.resumePoint().isPresent());
      assertArrayEquals(
          snapshotPoint.hash(),
          store.resumePoint().orElseThrow().hash(),
          "before any residue is stored, the header stream resumes at the snapshot point S");

      store.applyAndStore(blocks);

      assertEquals(3, store.storedBlocks(), "all three settled blocks advanced the store");
      assertEquals(0, store.witnessViolations(), "all vkey witnesses batch-verify");
      assertEquals(0, store.chainLinkViolations(), "the residue links cleanly onto S");
      assertEquals(3, noncesFolded.get(), "the Praos nonce is folded once per settled header");
      assertArrayEquals(
          headerHashOf(blocks.get(2)),
          chainDb.tip().orElseThrow().hash(),
          "the live ChainDb tip is the last settled block");
      assertArrayEquals(
          chainDb.tip().orElseThrow().hash(),
          store.resumePoint().orElseThrow().hash(),
          "after storing, the header stream resumes at the live tip (only new blocks stream)");
    }
  }

  @Test
  void haltsOnAWitnessViolationBeforeTouchingLiveState(@TempDir Path dir) throws IOException {
    List<byte[]> blocks = alonzoBlocks();
    Point snapshotPoint = Point.at(0, prevHashOf(blocks.get(0)));
    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, base, overlay, base(snapshotPoint), 2160, null);
      // A verifier that reports a witness failure on the settled span (a torsion/forgery a settled
      // batch must never carry) — the catch-up must halt before mutating any live state.
      ResidueLedgerStore store =
          new ResidueLedgerStore(
              chainDb, lsm, blocks2 -> 1L, b -> noncesFolded.incrementAndGet(), snapshotPoint);

      assertThrows(RuntimeException.class, () -> store.applyAndStore(blocks));

      assertEquals(0, store.storedBlocks(), "no block is stored when the batch fails verification");
      assertTrue(store.witnessViolations() > 0, "the violation is recorded");
      assertEquals(0, noncesFolded.get(), "the nonce is NOT advanced past an unverified batch");
      assertTrue(chainDb.tip().isEmpty(), "the live ChainDb is untouched");
    }
  }
}
