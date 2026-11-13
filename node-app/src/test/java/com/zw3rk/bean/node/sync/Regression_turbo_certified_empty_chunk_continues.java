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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilImmutableDigester;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A chunk no block landed in is a legitimate file (the ImmutableDB writes one per chunk number;
 * preprod has runs of them from chunk 166). Turbo accepts it only from a real {@link
 * CertifiedChunkSource}, which checked it against the certified digest list. Every other source,
 * including a wrapper that forwards {@link ChunkSource#certifiesEmptyChunks()}, keeps the P33
 * refusal (see {@code Regression_b127_p33_turbo_refuses_an_empty_chunk}).
 */
final class Regression_turbo_certified_empty_chunk_continues {

  private static final List<byte[]> CHAIN =
      Regression_b127_p33_turbo_refuses_an_empty_chunk.chain(4);

  private static byte[][] chunks() {
    return new byte[][] {
      Regression_b127_p33_turbo_refuses_an_empty_chunk.chunkOf(CHAIN.subList(0, 2)),
      new byte[0],
      Regression_b127_p33_turbo_refuses_an_empty_chunk.chunkOf(CHAIN.subList(2, 4)),
      new byte[0]
    };
  }

  /** A digest list certifying {@code certified[i]} as chunk i. */
  private static CertifiedChunkDigests listOf(byte[][] certified) throws IOException {
    StringBuilder j = new StringBuilder("[");
    for (int i = 0; i < certified.length; i++) {
      j.append(i > 0 ? "," : "")
          .append("{\"immutable_file_name\":\"")
          .append(MithrilImmutableDigester.fileName(i, "chunk"))
          .append("\",\"digest\":\"")
          .append(CertifiedChunkDigests.sha256Hex(certified[i]))
          .append("\"}");
    }
    byte[] json = j.append(']').toString().getBytes(StandardCharsets.UTF_8);
    return CertifiedChunkDigests.certify(json, x -> {});
  }

  private static TurboChunkSync.Result run(ChunkSource src, Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("t.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      return new TurboChunkSync(src, store, 2).run(0);
    }
  }

  @Test
  void aChunkCertifiedAsEmptyAndServedEmptyIsAcceptedAndSyncAdvances(@TempDir Path dir)
      throws IOException {
    byte[][] served = chunks();
    ChunkSource src =
        new CertifiedChunkSource(
            Regression_b127_p33_turbo_refuses_an_empty_chunk.source(served), listOf(served));
    TurboChunkSync.Result r = run(src, dir);
    assertEquals(4, r.chunksApplied());
    assertEquals(4, r.blocksStored());
    assertEquals(0, r.chainLinkViolations());
  }

  @Test
  void anEmptyBodyForAChunkCertifiedAsNonEmptyIsRefused(@TempDir Path dir) throws IOException {
    byte[][] certified = chunks();
    byte[][] served = chunks();
    served[2] = new byte[0]; // certified as two blocks, served empty
    ChunkSource src =
        new CertifiedChunkSource(
            Regression_b127_p33_turbo_refuses_an_empty_chunk.source(served), listOf(certified));
    Throwable t = assertThrows(Throwable.class, () -> run(src, dir));
    Throwable c = t;
    while (c != null && !(c instanceof CertifiedChunkDigests.NotCertified)) {
      c = c.getCause();
    }
    assertTrue(c != null, "expected NotCertified in the chain, got " + t);
  }

  @Test
  void aWrapperThatClaimsTheFlagButIsNotACertifiedChunkSourceGetsTheP33Refusal(@TempDir Path dir)
      throws IOException {
    byte[][] served = chunks();
    ChunkSource inner =
        new CertifiedChunkSource(
            Regression_b127_p33_turbo_refuses_an_empty_chunk.source(served), listOf(served));
    ChunkSource wrapper =
        new ChunkSource() {
          @Override
          public long chunkCount() {
            return inner.chunkCount();
          }

          @Override
          public byte[] fetchChunk(long index) {
            return inner.fetchChunk(index);
          }

          @Override
          public boolean certifiesEmptyChunks() {
            return inner.certifiesEmptyChunks();
          }
        };
    assertTrue(wrapper.certifiesEmptyChunks(), "the wrapper forwards the flag");
    Throwable t = assertThrows(Throwable.class, () -> run(wrapper, dir));
    assertTrue(String.valueOf(t.getMessage()).contains("is empty"), "P33 refusal expected: " + t);
  }
}
