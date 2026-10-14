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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilImmutableDigester;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C7 (option 1B): the peer tool stores a chunk's blocks only after the chunk's files, rebuilt from
 * the served blocks, are the Mithril-certified ones; one chunk is held until the next begins.
 *
 * <p>The fold's rules cannot judge script spends, withdrawals, deposits of unregistered
 * credentials, or Byron witnesses; the Haskell node judges all of them before a block reaches its
 * immutable DB ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:377-434} and
 * {@code Utxo.hs:468-526} at the pin cardano-ledger {@code a8202cd7f3}; {@code :375-432} and {@code
 * :466-524} at the relays' cardano-ledger-conway-1.22.1.0; Byron {@code
 * Chain/UTxO/Validation.hs:298-331}, identical). The certified list is SHA-256 of the files of that
 * DB, only completed ones (mithril {@code immutable_file.rs:126-134}, {@code :156-170} at {@code
 * 3f6cb73f}); the owner ruled it the import authority.
 */
final class Regression_c7_peer_tool_stores_only_certified_chunks {

  static final ImmutableChunkInfo MAINNET = ImmutableChunkInfo.forNetwork("mainnet");
  private static final byte[] GENESIS = SyntheticConwayChain.filled(32, 0x5F);
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);

  /** The Byron chunk of {@code epoch}: its boundary block and {@code mains} main blocks. */
  static List<byte[]> byronChunk(long epoch, int mains, byte[] prev) {
    List<byte[]> out = new ArrayList<>();
    byte[] b = SyntheticByronChain.boundary(epoch, prev);
    out.add(b);
    for (int s = 1; s <= mains; s++) {
      b = SyntheticByronChain.main(epoch, s, SyntheticByronChain.hashOf(b));
      out.add(b);
    }
    return out;
  }

  static byte[] hashOfLast(List<byte[]> blocks) {
    return ChainStore.headerHashOf(blocks.get(blocks.size() - 1));
  }

  /** The three files of a chunk holding {@code blocks} (none: the empty chunk). */
  static ImmutableFileReconstructor.Trio trio(long chunkNo, List<byte[]> blocks) {
    if (blocks.isEmpty()) {
      return new ImmutableFileReconstructor.Trio(
          new byte[0],
          ImmutableFileReconstructor.primaryBytes(List.of(), MAINNET, true),
          new byte[0]);
    }
    List<ImmutableBlock> ib = new ArrayList<>();
    for (byte[] b : blocks) {
      ib.add(CertifiedChunkStore.immutableBlock(b, MAINNET));
    }
    return new MithrilImmutableDigester(MAINNET).reconstructChunk(chunkNo, ib, true);
  }

  /** A digest list holding the three files of each chunk. */
  static byte[] list(Map<Long, List<byte[]>> chunks) {
    StringBuilder j = new StringBuilder("[");
    chunks.forEach(
        (no, blocks) -> {
          ImmutableFileReconstructor.Trio t = trio(no, blocks);
          entry(j, no, "chunk", t.chunk());
          entry(j, no, "primary", t.primary());
          entry(j, no, "secondary", t.secondary());
        });
    return j.append(']').toString().getBytes(StandardCharsets.UTF_8);
  }

  private static void entry(StringBuilder j, long no, String ext, byte[] bytes) {
    j.append(j.length() > 1 ? "," : "")
        .append("{\"immutable_file_name\":\"")
        .append(MithrilImmutableDigester.fileName(no, ext))
        .append("\",\"digest\":\"")
        .append(CertifiedChunkDigests.sha256Hex(bytes))
        .append("\"}");
  }

  static Map<Long, List<byte[]>> chunks(Object... noAndBlocks) {
    Map<Long, List<byte[]>> m = new TreeMap<>();
    for (int i = 0; i < noAndBlocks.length; i += 2) {
      @SuppressWarnings("unchecked")
      List<byte[]> blocks = (List<byte[]>) noAndBlocks[i + 1];
      m.put(((Number) noAndBlocks[i]).longValue(), blocks);
    }
    return m;
  }

  static CertifiedChunkStore store(ImmutableDb db, byte[] list) throws IOException {
    return new CertifiedChunkStore(
        new ChainStore(new MultiEraReplay(2_000_000L), db),
        db,
        CertifiedChunkDigests.certify(list, json -> {}),
        MAINNET);
  }

  static List<byte[]> concat(List<byte[]> a, List<byte[]> b) {
    List<byte[]> out = new ArrayList<>(a);
    out.addAll(b);
    return out;
  }

  @Test
  void aChunkThatIsNotTheCertifiedOneIsRefusedBeforeItIsStored(@TempDir Path dir)
      throws IOException {
    List<byte[]> c0 = byronChunk(0, 2, GENESIS);
    List<byte[]> c1 = byronChunk(1, 2, hashOfLast(c0));
    // The served chunk 0 links and is valid to the fold, but its last block is another one.
    List<byte[]> served0 =
        List.of(
            c0.get(0),
            c0.get(1),
            SyntheticByronChain.main(0, 3, ChainStore.headerHashOf(c0.get(1))));
    byte[] next = SyntheticByronChain.boundary(1, hashOfLast(served0));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkStore store = store(db, list(chunks(0, c0, 1, c1)));
      store.applyAndStore(served0);
      CertifiedChunkDigests.NotCertified refused =
          assertThrows(
              CertifiedChunkDigests.NotCertified.class, () -> store.applyAndStore(List.of(next)));
      assertEquals(0, refused.chunkNo());
      assertTrue(refused.getMessage().contains("00000.chunk"), refused.getMessage());
      assertEquals(0, db.size(), "nothing of the refused chunk is stored");
    }
  }

  @Test
  void theCertifiedChunksAreStoredWhenTheNextChunkBegins(@TempDir Path dir) throws IOException {
    List<byte[]> c0 = byronChunk(0, 2, GENESIS);
    List<byte[]> c1 = byronChunk(1, 2, hashOfLast(c0));
    List<byte[]> c2 = byronChunk(2, 1, hashOfLast(c1));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkStore store = store(db, list(chunks(0, c0, 1, c1, 2, c2)));
      // Batches do not follow chunk boundaries.
      store.applyAndStore(c0.subList(0, 2));
      assertEquals(0, db.size(), "chunk 0 is held until it is complete");
      store.applyAndStore(List.of(c0.get(2), c1.get(0), c1.get(1)));
      assertEquals(3, db.size(), "chunk 0 is stored once chunk 1 begins");
      store.applyAndStore(List.of(c1.get(2), c2.get(0)));
      assertEquals(6, db.size());
      assertEquals(1, store.heldBlocks());
      assertEquals(2, store.heldChunk());
      assertEquals(2, store.chunksStored());
      assertFalse(store.certifiedTipReached());
      assertTrue(FromGenesisSyncMain.endLine(store).contains("not stored"));
    }
  }

  @Test
  void theImportStopsAtTheCertifiedTip(@TempDir Path dir) throws IOException {
    List<byte[]> c0 = byronChunk(0, 2, GENESIS);
    List<byte[]> c1 = byronChunk(1, 2, hashOfLast(c0));
    List<byte[]> c2 = byronChunk(2, 1, hashOfLast(c1));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkStore store = store(db, list(chunks(0, c0, 1, c1)));
      store.applyAndStore(concat(c0, c1));
      assertEquals(3, db.size());
      assertThrows(CertifiedChunkStore.CertifiedTipReached.class, () -> store.applyAndStore(c2));
      assertEquals(6, db.size(), "the last certified chunk is stored, nothing past it");
      assertTrue(store.certifiedTipReached());
      assertThrows(CertifiedChunkStore.CertifiedTipReached.class, () -> store.applyAndStore(c2));
      assertTrue(FromGenesisSyncMain.endLine(store).contains("certified tip"));
    }
  }

  @Test
  void aResumedChunkIsCheckedWithItsStoredPart(@TempDir Path dir) throws IOException {
    List<byte[]> c0 = byronChunk(0, 2, GENESIS);
    List<byte[]> c1 = byronChunk(1, 2, hashOfLast(c0));
    byte[] list = list(chunks(0, c0, 1, c1));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      // An earlier run stored the first two blocks of chunk 0.
      new ChainStore(new MultiEraReplay(2_000_000L), db).applyAndStore(c0.subList(0, 2));
      CertifiedChunkStore store = store(db, list);
      store.applyAndStore(List.of(c0.get(2), c1.get(0)));
      assertEquals(3, db.size(), "the rest of chunk 0, checked whole, is stored");
    }
  }

  @Test
  void aStoredPartThatIsNotTheCertifiedChunkIsRefused(@TempDir Path dir) throws IOException {
    List<byte[]> c0 = byronChunk(0, 2, GENESIS);
    List<byte[]> c1 = byronChunk(1, 2, hashOfLast(c0));
    byte[] other = SyntheticByronChain.main(0, 5, ChainStore.headerHashOf(c0.get(0)));
    byte[] after = SyntheticByronChain.main(0, 6, ChainStore.headerHashOf(other));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      new ChainStore(new MultiEraReplay(2_000_000L), db).applyAndStore(List.of(c0.get(0), other));
      CertifiedChunkStore store = store(db, list(chunks(0, c0, 1, c1)));
      assertThrows(
          CertifiedChunkDigests.NotCertified.class,
          () ->
              store.applyAndStore(
                  List.of(after, SyntheticByronChain.boundary(1, ChainStore.headerHashOf(after)))));
      assertEquals(2, db.size(), "nothing more is stored");
    }
  }

  @Test
  void aChunkWithNoBlockMustBeCertifiedAsEmpty(@TempDir Path dir) throws IOException {
    List<byte[]> chain = conwayChain(10, 20, 2 * 21_600 + 5, 3 * 21_600 + 1);
    Map<Long, List<byte[]>> honest =
        chunks(
            0, chain.subList(0, 2), 1, List.of(), 2, chain.subList(2, 3), 3, chain.subList(3, 4));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkStore store = store(db, list(honest));
      store.applyAndStore(chain);
      assertEquals(3, db.size(), "chunks 0 and 2 stored, the empty chunk 1 checked between");
    }
    // A list that says chunk 1 holds a block: the served chain skipped a certified chunk.
    Map<Long, List<byte[]>> withChunk1 = new TreeMap<>(honest);
    withChunk1.put(1L, conwayChain(21_600 + 7));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain2.db"))) {
      CertifiedChunkStore store = store(db, list(withChunk1));
      CertifiedChunkDigests.NotCertified refused =
          assertThrows(CertifiedChunkDigests.NotCertified.class, () -> store.applyAndStore(chain));
      assertEquals(1, refused.chunkNo());
      assertEquals(2, db.size(), "chunk 0 only");
    }
  }

  /** A linked chain of empty-body Conway blocks at {@code slots}, from the chain start. */
  static List<byte[]> conwayChain(long... slots) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = new byte[0];
    for (int i = 0; i < slots.length; i++) {
      byte[] b = SyntheticConwayChain.block(i, slots[i], prev, 0x40 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }
}
