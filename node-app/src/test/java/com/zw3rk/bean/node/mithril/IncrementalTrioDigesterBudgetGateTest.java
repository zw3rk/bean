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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.IncrementalTrioDigester.GateState;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MW5 round 2f: the per-call append budget of {@link IncrementalTrioDigester#extend(ImmutableDb,
 * ImmutableDigestCache, long)} (the live signer tick must never reconstruct a whole backlog) and
 * the diagnosable M6 gate ({@link GateState}).
 */
final class IncrementalTrioDigesterBudgetGateTest {

  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);
  private static final byte[] F = new byte[32];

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

  private static ImmutableDb store(Path dir, long firstBlockNo, long... slots) {
    ImmutableDb db = new ImmutableDb(dir);
    for (int i = 0; i < slots.length; i++) {
      db.append(firstBlockNo + i, slots[i], hash(0x40 + i), new byte[] {0}, body(0x10 + i));
    }
    return db;
  }

  private static FileImmutableDigestCache fresh(Path dir) throws IOException {
    return FileImmutableDigestCache.open(dir.resolve("mithril"), 1);
  }

  private static void seed(FileImmutableDigestCache cache, int n) throws IOException {
    for (int i = 0; i < n; i++) {
      cache.append(i, new ImmutableDigestCache.Trio(F, F, F));
    }
  }

  @Test
  void budgetOneAppendsExactlyOneChunkAndLeavesTheGateOpen(@TempDir Path dir) throws IOException {
    // chunks 0,1,2 sealed (tip slot 35 is in chunk 3)
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 15, 22, 25, 35);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = fresh(dir)) {
      assertEquals(1, digester.extend(db, cache, 1));
      assertEquals(1L, cache.contiguousFrom0());
      assertTrue(digester.canAppendNext(db, cache));
      assertEquals(GateState.READY, digester.gateState(db, cache));
      assertEquals(2, digester.extend(db, cache, 5)); // budget larger than the backlog
      assertEquals(3L, cache.contiguousFrom0());
      assertFalse(digester.canAppendNext(db, cache));
    }
  }

  @Test
  void budgetZeroAppendsNothingAndNegativeIsRejected(@TempDir Path dir) throws IOException {
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 22);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = fresh(dir)) {
      assertEquals(0, digester.extend(db, cache, 0));
      assertEquals(0L, cache.contiguousFrom0());
      assertThrows(IllegalArgumentException.class, () -> digester.extend(db, cache, -1));
    }
  }

  @Test
  void unboundedExtendStillAppendsEverything(@TempDir Path dir) throws IOException {
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 15, 22, 25, 35);
    try (FileImmutableDigestCache cache = fresh(dir)) {
      assertEquals(3, new IncrementalTrioDigester(TINY).extend(db, cache));
    }
  }

  @Test
  void gateStateNamesEachClosedReason(@TempDir Path dir) throws IOException {
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = fresh(dir)) {
      ImmutableDb empty = new ImmutableDb(dir.resolve("empty"));
      assertEquals(GateState.STORE_EMPTY, digester.gateState(empty, cache));

      ImmutableDb open = store(dir.resolve("open"), 0, 2);
      assertEquals(GateState.NEXT_CHUNK_UNSEALED, digester.gateState(open, cache));

      ImmutableDb noGenesis = store(dir.resolve("nog"), 5, 12, 15, 22);
      assertEquals(
          GateState.STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK, digester.gateState(noGenesis, cache));
    }
  }

  @Test
  void aCacheEndingAtTheChunkHoldingTheStoreStartWedgesAndSaysWhy(@TempDir Path dir)
      throws IOException {
    // Store starts at slot 12 (chunk F=1). Cache holds chunk 0 only (B=1): F == B. The seed must
    // include chunk F inclusive; here it does not, so the gate is closed for good.
    ImmutableDb db = store(dir.resolve("db"), 5, 12, 15, 22, 25, 35);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = fresh(dir)) {
      seed(cache, 1);
      assertEquals(GateState.STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK, digester.gateState(db, cache));
      assertFalse(digester.canAppendNext(db, cache));
      assertEquals(0, digester.extend(db, cache, 10));
      String why = digester.gateClosedReason(db, cache).orElseThrow();
      assertTrue(why.contains("backfill must include chunk 1"), why);
      // Seeding chunk F inclusive opens the gate.
      seed2(cache);
      assertEquals(GateState.READY, digester.gateState(db, cache));
      assertTrue(digester.gateClosedReason(db, cache).isEmpty());
    }
  }

  private static void seed2(FileImmutableDigestCache cache) throws IOException {
    cache.append(1, new ImmutableDigestCache.Trio(F, F, F));
  }
}
