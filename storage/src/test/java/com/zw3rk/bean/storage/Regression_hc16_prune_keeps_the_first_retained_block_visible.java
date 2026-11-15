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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC16: {@link ImmutableDb#pruneBelow} runs under the store monitor, but the origin reads ({@code
 * next(null)}, {@code nextHeader(null)}, {@code firstSlot()}, {@code holdsGenesis()}) are
 * lock-free. The prune removed a segment's index entries and only advanced {@code firstNumber} in
 * its {@code finally}, after the drain, the close, the unlink and the directory fsync. In that
 * window every origin read answered "absent" for a store that still held blocks. Upstream serves
 * every read from one consistent state ({@code withOpenState}, ImmutableDB/Impl/State.hs at
 * ouroboros-consensus 0ce94ef21).
 *
 * <p>The reads are taken from inside the prune, at the segment-unlink fault point: the moment after
 * the unhook removed the entries of the segment being dropped.
 */
final class Regression_hc16_prune_keeps_the_first_retained_block_visible {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  /** One block per segment (a ~64 B record exceeds the 40 B budget), so seg id == block number. */
  private static ImmutableDb tenBlocks(Path store) {
    ImmutableDb db = new ImmutableDb(store, new SealPolicy(40, 0, 0));
    for (int i = 0; i < 10; i++) {
      db.append(i, 100L * i, hash(i), new byte[] {(byte) i, 1}, new byte[] {(byte) i, 2, 3});
    }
    return db;
  }

  @Test
  @Timeout(60)
  void originReadsMidPruneSeeTheNextRetainedBlock(@TempDir Path dir) throws Exception {
    try (ImmutableDb db = tenBlocks(dir.resolve("immutable"))) {
      List<Long> firstBlocks = new ArrayList<>();
      List<Long> firstHeaders = new ArrayList<>();
      List<OptionalLong> firstSlots = new ArrayList<>();
      List<Boolean> genesis = new ArrayList<>();
      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_UNLINK,
              () -> {
                firstBlocks.add(db.next(null).map(b -> b.blockNo()).orElse(-1L));
                firstHeaders.add(db.nextHeader(null).map(h -> h.blockNo()).orElse(-1L));
                firstSlots.add(db.firstSlot());
                genesis.add(db.holdsGenesis());
              })) {
        assertEquals(3, db.pruneBelow(300), "segments 0..2 (slots 0..200) are dropped");
      }
      // One observation per dropped segment, each taken right after its entries were removed.
      assertEquals(List.of(1L, 2L, 3L), firstBlocks, "next(null) serves the first retained block");
      assertEquals(List.of(1L, 2L, 3L), firstHeaders, "so does nextHeader(null)");
      assertEquals(
          List.of(OptionalLong.of(100), OptionalLong.of(200), OptionalLong.of(300)), firstSlots);
      assertEquals(List.of(false, false, false), genesis, "block 0 is not served once unhooked");
      // Control: after the prune, the store is the retained suffix.
      assertEquals(3L, db.next(null).orElseThrow().blockNo());
      assertEquals(OptionalLong.of(300), db.firstSlot());
      assertFalse(db.holdsGenesis());
    }
  }

  @Test
  void anUnprunedStoreServesBlockZeroFromTheOrigin(@TempDir Path dir) {
    try (ImmutableDb db = tenBlocks(dir.resolve("immutable"))) {
      assertEquals(0L, db.next(null).orElseThrow().blockNo());
      assertTrue(db.holdsGenesis());
      assertEquals(0, db.pruneBelow(0), "nothing is below slot 0");
      assertEquals(0L, db.nextHeader(null).orElseThrow().blockNo());
    }
  }
}
