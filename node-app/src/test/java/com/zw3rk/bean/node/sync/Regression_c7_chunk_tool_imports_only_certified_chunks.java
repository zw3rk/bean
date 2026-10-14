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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C7 (option 1A): the chunk tool imports a chunk only when its bytes are the Mithril-certified
 * {@code NNNNN.chunk}; a chunk that is not refuses the run before its blocks reach the store.
 *
 * <p>The fold's rules cannot judge script spends, withdrawals, deposits of unregistered
 * credentials, or Byron witnesses, and so a chunk that breaks only those passed into the store. The
 * Haskell node judges all of them before a block reaches its immutable DB: script and witness rules
 * {@code validateFailedNativeScripts} / {@code validateNeededWitnesses} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:377-434} at the pin cardano-ledger
 * {@code a8202cd7f3}, {@code :375-432} at the relays' cardano-ledger-conway-1.22.1.0), the input
 * and value rules ({@code Shelley/Rules/Utxo.hs:468-526} pin, {@code :466-524} relays), the Byron
 * transaction witnesses ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs:298-331}, identical). The certified
 * list is SHA-256 of the files of that DB (mithril {@code immutable_file.rs:126-134} at {@code
 * 3f6cb73f}); the owner ruled it the import authority.
 */
final class Regression_c7_chunk_tool_imports_only_certified_chunks {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);

  /** A linked chain of {@code n} empty-body Conway blocks after {@code prev}, VRF seed from vrf. */
  private static List<byte[]> chain(int from, int n, byte[] prev, int vrf) {
    List<byte[]> out = new ArrayList<>();
    for (int i = from; i < from + n; i++) {
      byte[] b = SyntheticConwayChain.block(i, 10L + i, prev, vrf + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  private static byte[] chunkOf(List<byte[]> blocks) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    blocks.forEach(o::writeBytes);
    return o.toByteArray();
  }

  /** A digest list naming {@code chunks[i]} as {@code 0000i.chunk}. */
  static byte[] digestList(byte[]... chunks) {
    StringBuilder j = new StringBuilder("[");
    for (int i = 0; i < chunks.length; i++) {
      if (chunks[i] == null) {
        continue;
      }
      j.append(j.length() > 1 ? "," : "")
          .append("{\"immutable_file_name\":\"")
          .append("%05d.chunk".formatted(i))
          .append("\",\"digest\":\"")
          .append(CertifiedChunkDigests.sha256Hex(chunks[i]))
          .append("\"}");
    }
    return j.append(']').toString().getBytes(StandardCharsets.UTF_8);
  }

  static CertifiedChunkDigests certified(byte[] list) throws IOException {
    return CertifiedChunkDigests.certify(list, json -> {});
  }

  private static Path dirOf(Path dir, byte[]... chunks) throws IOException {
    Path immutable = Files.createDirectories(dir.resolve("immutable"));
    for (int i = 0; i < chunks.length; i++) {
      Files.write(immutable.resolve("%05d.chunk".formatted(i)), chunks[i]);
    }
    return immutable;
  }

  private static TurboChunkSyncMain.Options dirOptions(Path immutable, Path db) {
    return TurboChunkSyncMain.Options.parse(
        new String[] {"--dir", immutable.toString(), "--db", db.toString()});
  }

  private static ChainStore store(ImmutableDb db) {
    return new ChainStore(new MultiEraReplay(2_000_000L), db);
  }

  @Test
  void aChunkThatIsNotTheCertifiedOneIsRefusedBeforeItsBlocksAreStored(@TempDir Path dir)
      throws IOException {
    List<byte[]> honest = chain(0, 6, new byte[0], 0x30);
    byte[] chunk0 = chunkOf(honest.subList(0, 3));
    byte[] chunk1 = chunkOf(honest.subList(3, 6));
    // The served chunk 1 links onto chunk 0 and is valid to the fold, but it is not the chain's:
    // other blocks at the same heights.
    List<byte[]> fork = chain(3, 3, SyntheticConwayChain.hashOf(honest.get(2)), 0x60);
    byte[] served1 = chunkOf(fork);
    Path immutable = dirOf(dir, chunk0, served1);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkSource source =
          TurboChunkSyncMain.openSource(
              dirOptions(immutable, dir.resolve("chain.db")),
              certified(digestList(chunk0, chunk1)));
      RuntimeException refused =
          assertThrows(
              RuntimeException.class, () -> new TurboChunkSync(source, store(db), 2).run(0));
      CertifiedChunkDigests.NotCertified cause =
          assertInstanceOf(CertifiedChunkDigests.NotCertified.class, refused.getCause());
      assertEquals(1, cause.chunkNo());
      String m = cause.getMessage();
      assertTrue(m.contains("00001.chunk"), "names the chunk: " + m);
      assertTrue(m.contains(CertifiedChunkDigests.sha256Hex(chunk1)), "certified digest: " + m);
      assertTrue(m.contains(CertifiedChunkDigests.sha256Hex(served1)), "served digest: " + m);
      // The fetchers run ahead of the store: chunk 0 is stored or not by the time the refusal of
      // chunk 1 stops the run, but no block of the refused chunk ever is.
      assertTrue(db.size() == 0 || db.size() == 3, "at most the certified chunk 0: " + db.size());
      for (byte[] b : fork) {
        assertTrue(
            db.blockNo(SyntheticConwayChain.hashOf(b)).isEmpty(), "a refused block was stored");
      }
    }
  }

  @Test
  void theCertifiedChunksAreStored(@TempDir Path dir) throws IOException {
    List<byte[]> honest = chain(0, 6, new byte[0], 0x30);
    byte[] chunk0 = chunkOf(honest.subList(0, 3));
    byte[] chunk1 = chunkOf(honest.subList(3, 6));
    Path immutable = dirOf(dir, chunk0, chunk1);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkSource source =
          TurboChunkSyncMain.openSource(
              dirOptions(immutable, dir.resolve("chain.db")),
              certified(digestList(chunk0, chunk1)));
      TurboChunkSync.Result r = new TurboChunkSync(source, store(db), 2).run(0);
      assertEquals(2, r.chunksApplied());
      assertEquals(6, db.size());
      assertFalse(source.stopsAtCertifiedTip());
    }
  }

  @Test
  void theRunEndsAtTheCertifiedTipAndNeverReadsAChunkPastIt(@TempDir Path dir) throws IOException {
    List<byte[]> honest = chain(0, 9, new byte[0], 0x30);
    byte[][] chunks = {
      chunkOf(honest.subList(0, 3)), chunkOf(honest.subList(3, 6)), chunkOf(honest.subList(6, 9))
    };
    AtomicInteger past = new AtomicInteger();
    ChunkSource all =
        new ChunkSource() {
          @Override
          public long chunkCount() {
            return chunks.length;
          }

          @Override
          public byte[] fetchChunk(long index) {
            if (index >= 2) {
              past.incrementAndGet();
            }
            return chunks[(int) index];
          }
        };
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkSource source =
          new CertifiedChunkSource(all, certified(digestList(chunks[0], chunks[1])));
      TurboChunkSync.Result r = new TurboChunkSync(source, store(db), 3).run(0);
      assertEquals(2, r.chunksApplied());
      assertEquals(6, db.size(), "chunks 0 and 1, the certified ones");
      assertEquals(0, past.get(), "chunk 2 is not certified and is never read");
      assertTrue(source.stopsAtCertifiedTip());
      assertTrue(
          TurboChunkSyncMain.certifiedTipLine(source).contains("node's own follow"),
          TurboChunkSyncMain.certifiedTipLine(source));
    }
  }

  @Test
  void aChunkTheListLeavesOutEndsTheRunBeforeIt(@TempDir Path dir) throws IOException {
    List<byte[]> honest = chain(0, 9, new byte[0], 0x30);
    byte[][] chunks = {
      chunkOf(honest.subList(0, 3)), chunkOf(honest.subList(3, 6)), chunkOf(honest.subList(6, 9))
    };
    Path immutable = dirOf(dir, chunks);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkSource source =
          TurboChunkSyncMain.openSource(
              dirOptions(immutable, dir.resolve("chain.db")),
              certified(digestList(chunks[0], null, chunks[2])));
      assertEquals(1, source.chunkCount(), "the certified run from chunk 0 ends at the gap");
      new TurboChunkSync(source, store(db), 2).run(0);
      assertEquals(3, db.size());
      assertThrows(CertifiedChunkDigests.NotCertified.class, () -> source.fetchChunk(1));
    }
  }

  @Test
  void aListThatDoesNotCertifyIsNotParsedOrUsed() {
    byte[] list = "not even json".getBytes(StandardCharsets.UTF_8);
    IOException refused =
        assertThrows(
            IOException.class,
            () ->
                CertifiedChunkDigests.certify(
                    list,
                    json -> {
                      throw new IOException("no certificate carries this root");
                    }));
    assertTrue(refused.getMessage().contains("no certificate"), refused.getMessage());
  }
}
