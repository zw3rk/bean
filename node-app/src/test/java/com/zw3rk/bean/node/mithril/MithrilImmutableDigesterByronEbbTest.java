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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link MithrilImmutableDigester#digest} must frame a Byron epoch-boundary block (EBB) as the
 * ouroboros-consensus ImmutableDB does: relative slot 0, {@code blockOrEBB} = its epoch (the {@code
 * .primary}/{@code .secondary} layout of {@code Ouroboros.Consensus.Storage.ImmutableDB.
 * Impl.Index.Primary} / {@code Secondary}; storage layout is consensus, not ledger, so there is no
 * cardano-ledger rule at a8202cd7f3 or at conway-1.22.1.0). Ground truth is the SHA-256 of the real
 * preprod {@code 00000.primary}/{@code .secondary}, as in {@link
 * IncrementalTrioDigesterByronEbbRealDataTest}.
 */
final class MithrilImmutableDigesterByronEbbTest {

  private static final ImmutableChunkInfo PREPROD = ImmutableChunkInfo.forNetwork("preprod");
  private static final String REAL_CHUNK_SHA256 =
      "836a1ba1c349e99dbaa470029dd5cd7260013084759bc5f8df4bcbbd18c7250b";
  private static final String REAL_PRIMARY_SHA256 =
      "c9f5fdd0130909b44faabc6d5b052aa2434ba879fe50bbcd17d169701841f917";
  private static final String REAL_SECONDARY_SHA256 =
      "78712484b1036062ec5f9a571ffdb1fb9fbe96588aecf7bf662d198f5d490dfb";

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        MithrilImmutableDigesterByronEbbTest.class.getResourceAsStream("/mithril/byron/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource: mithril/byron/" + name);
      }
      return in.readAllBytes();
    }
  }

  private static ImmutableDb realChunk0PlusSeal(Path dir) throws IOException {
    List<ImmutableChunk.Block> raw = ImmutableChunk.blocks(resource("00000.chunk"));
    ImmutableDb db = new ImmutableDb(dir.resolve("db"));
    for (int i = 0; i < raw.size(); i++) {
      ByronBlock b = ByronBlock.decode(raw.get(i).raw());
      db.append(
          i,
          b.absoluteSlot(PREPROD.numRegularBlocks()),
          b.hash(),
          new byte[] {0},
          raw.get(i).raw());
    }
    byte[] h = new byte[32];
    java.util.Arrays.fill(h, (byte) 0x99);
    db.append(
        raw.size(),
        PREPROD.firstSlotOfChunk(1),
        h,
        new byte[] {0},
        new byte[] {(byte) 0x82, 0x06, (byte) 0x82, 0x43, 0x10, 0x11, 0x12, 0x40});
    return db;
  }

  @Test
  void digestFramesTheRealPreprodChunkZeroEbbByteExact(@TempDir Path dir) throws IOException {
    ImmutableDb db = realChunk0PlusSeal(dir);
    MithrilImmutableDigester.Result r = new MithrilImmutableDigester(PREPROD).digest(db, 0, 0);
    assertEquals(REAL_CHUNK_SHA256, r.digests().get("00000.chunk"));
    assertEquals(REAL_PRIMARY_SHA256, r.digests().get("00000.primary"));
    assertEquals(REAL_SECONDARY_SHA256, r.digests().get("00000.secondary"));
  }

  @Test
  void reconstructChunkFromTheStoreFramesTheEbbToo(@TempDir Path dir) throws Exception {
    ImmutableDb db = realChunk0PlusSeal(dir);
    ImmutableFileReconstructor.Trio t =
        new MithrilImmutableDigester(PREPROD).reconstructChunk(db, 0, true);
    assertEquals(
        REAL_PRIMARY_SHA256,
        HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(t.primary())));
  }
}
