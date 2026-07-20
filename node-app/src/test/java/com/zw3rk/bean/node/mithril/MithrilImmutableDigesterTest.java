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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link MithrilImmutableDigester} — the produce-side orchestration: bucket bean's settled store
 * into chunks, reconstruct + SHA-256 each trio, and fold the per-file digests into the {@code
 * CardanoDatabaseMerkleRoot}. The byte-exactness of the files themselves is proven elsewhere
 * ({@link MithrilImmutableTrioByteExactTest}); here we pin the bucketing, digest wiring, root, and
 * the completeness guards that stop a partial store producing a wrong root.
 */
final class MithrilImmutableDigesterTest {

  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);
  private static final MithrilImmutableDigester DIGESTER = new MithrilImmutableDigester(TINY);

  /** A synthetic Conway-shaped body {@code [6, [h(3), bytes(0)]]} whose header sits at offset 3. */
  private static byte[] body(int seed) {
    return new byte[] {
      (byte) 0x82, 0x06, (byte) 0x82, 0x43, (byte) seed, (byte) (seed + 1), (byte) (seed + 2), 0x40
    };
  }

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) seed);
    return h;
  }

  /** Append blocks 0..n-1 at the given slots (contiguous block numbers from 0 = holds genesis). */
  private static ImmutableDb store(Path dir, long... slots) {
    ImmutableDb db = new ImmutableDb(dir);
    for (int i = 0; i < slots.length; i++) {
      db.append(i, slots[i], hash(0x40 + i), new byte[] {0x00}, body(0x10 + i));
    }
    return db;
  }

  @Test
  void digestsTwoChunksWithCorrectFileNamesAndDigests(@TempDir Path dir) {
    // chunk0: slots 0,5 ; chunk1: slots 12,15 ; chunk2 (tip, beyond range): slot 22.
    ImmutableDb db = store(dir, 0, 5, 12, 15, 22);

    MithrilImmutableDigester.Result result = DIGESTER.digest(db, 0, 1);
    Map<String, String> d = result.digests();

    assertEquals(
        List.of(
            "00000.chunk", "00000.primary", "00000.secondary",
            "00001.chunk", "00001.primary", "00001.secondary"),
        d.keySet().stream().sorted().toList());

    // Each digest equals the SHA-256 of the independently reconstructed file for that chunk
    // (rebuild the two chunks' blocks straight from the store and reconstruct them here).
    List<ImmutableBlock> c0 = blocksOf(db, 0);
    List<ImmutableBlock> c1 = blocksOf(db, 1);
    ImmutableFileReconstructor.Trio t0 = DIGESTER.reconstructChunk(0, c0, true);
    ImmutableFileReconstructor.Trio t1 = DIGESTER.reconstructChunk(1, c1, true);
    assertEquals(sha256(t0.chunk()), d.get("00000.chunk"));
    assertEquals(sha256(t0.primary()), d.get("00000.primary"));
    assertEquals(sha256(t0.secondary()), d.get("00000.secondary"));
    assertEquals(sha256(t1.chunk()), d.get("00001.chunk"));
    assertEquals(sha256(t1.primary()), d.get("00001.primary"));
    assertEquals(sha256(t1.secondary()), d.get("00001.secondary"));
  }

  @Test
  void rootMatchesIndependentMmrOverOrderedLeaves(@TempDir Path dir) {
    ImmutableDb db = store(dir, 0, 5, 12, 15, 22);
    MithrilImmutableDigester.Result result = DIGESTER.digest(db, 0, 1);

    // Independently: leaves = ASCII of each digest hex, in (number, chunk<primary<secondary) order,
    // folded by the MMR — the same tree the verify side uses.
    List<byte[]> leaves = new ArrayList<>();
    for (String name :
        List.of(
            "00000.chunk", "00000.primary", "00000.secondary",
            "00001.chunk", "00001.primary", "00001.secondary")) {
      leaves.add(result.digests().get(name).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
    String expected = HexFormat.of().formatHex(MithrilMmr.computeRoot(leaves));
    assertEquals(expected, result.rootHex());

    // And it agrees with the verify-side JSON path (produce ≡ verify ordering + MMR).
    StringBuilder json = new StringBuilder("[");
    boolean first = true;
    for (Map.Entry<String, String> e : result.digests().entrySet()) {
      if (!first) {
        json.append(',');
      }
      first = false;
      json.append("{\"immutable_file_name\":\"")
          .append(e.getKey())
          .append("\",\"digest\":\"")
          .append(e.getValue())
          .append("\"}");
    }
    json.append(']');
    assertEquals(
        CardanoDatabaseDigests.rootHex(
            json.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        result.rootHex());
  }

  @Test
  void reconstructsASingleChunkStraightFromTheStore(@TempDir Path dir) {
    ImmutableDb db = store(dir, 0, 5, 12, 15, 22);
    // The store-driven single-chunk path equals reconstructing from the explicitly-collected blocks.
    ImmutableFileReconstructor.Trio fromStore = DIGESTER.reconstructChunk(db, 1, true);
    ImmutableFileReconstructor.Trio fromBlocks = DIGESTER.reconstructChunk(1, blocksOf(db, 1), true);
    assertEquals(sha256(fromBlocks.chunk()), sha256(fromStore.chunk()));
    assertEquals(sha256(fromBlocks.primary()), sha256(fromStore.primary()));
    assertEquals(sha256(fromBlocks.secondary()), sha256(fromStore.secondary()));
  }

  @Test
  void reconstructChunkFromStoreRejectsAbsentChunk(@TempDir Path dir) {
    ImmutableDb db = store(dir, 0, 5, 22); // nothing in chunk 1
    assertThrows(IllegalArgumentException.class, () -> DIGESTER.reconstructChunk(db, 1, true));
  }

  @Test
  void reconstructChunkRejectsForeignBlock(@TempDir Path dir) {
    ImmutableDb db = store(dir, 0, 12, 22); // block at slot 12 is chunk 1, not chunk 0
    List<ImmutableBlock> mixed =
        List.of(
            ImmutableBlock.regular(findSlot(db, 0)), ImmutableBlock.regular(findSlot(db, 12)));
    assertThrows(IllegalArgumentException.class, () -> DIGESTER.reconstructChunk(0, mixed, true));
  }

  @Test
  void refusesToDigestFromChunkZeroWithoutGenesis(@TempDir Path dir) {
    // First block is block 0 but its slot is in chunk 1 — chunk 0 has no blocks at all.
    ImmutableDb db = store(dir, 12, 15, 22);
    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> DIGESTER.digest(db, 0, 1));
    assertTrue(ex.getMessage().contains("chunk 0"), ex.getMessage());
  }

  @Test
  void refusesPartialOpeningChunk(@TempDir Path dir) {
    // A store whose earliest block is already in chunk 1 cannot guarantee chunk 1 is complete.
    ImmutableDb db = store(dir, 12, 15, 35); // firstChunk = 1, tip chunk = 3
    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> DIGESTER.digest(db, 1, 2));
    assertTrue(ex.getMessage().contains("partial"), ex.getMessage());
  }

  @Test
  void refusesUnsettledClosingChunk(@TempDir Path dir) {
    // Tip is in chunk 2, so chunk 2 is not fully settled and must not be digested.
    ImmutableDb db = store(dir, 0, 12, 22);
    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> DIGESTER.digest(db, 0, 2));
    assertTrue(ex.getMessage().contains("not fully settled"), ex.getMessage());
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static ImmutableDb.StoredBlock findSlot(ImmutableDb db, long slot) {
    byte[] cursor = null;
    while (true) {
      var next = db.next(cursor);
      if (next.isEmpty()) {
        throw new IllegalStateException("no block at slot " + slot);
      }
      ImmutableDb.StoredBlock b = next.get();
      if (b.slotNo() == slot) {
        return b;
      }
      cursor = b.hash();
    }
  }

  private static List<ImmutableBlock> blocksOf(ImmutableDb db, long chunkNo) {
    List<ImmutableBlock> out = new ArrayList<>();
    byte[] cursor = null;
    while (true) {
      var next = db.next(cursor);
      if (next.isEmpty()) {
        break;
      }
      ImmutableDb.StoredBlock b = next.get();
      cursor = b.hash();
      if (TINY.chunkNoOfSlot(b.slotNo()) == chunkNo) {
        out.add(ImmutableBlock.regular(b));
      }
    }
    return out;
  }

  private static String sha256(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }
}
